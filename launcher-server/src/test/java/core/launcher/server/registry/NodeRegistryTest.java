package core.launcher.server.registry;

import core.launcher.common.model.NodeInfo;
import core.launcher.common.model.NodeStatus;
import core.launcher.common.protocol.HeartbeatMessage;
import core.launcher.common.protocol.RegisterMessage;
import core.launcher.common.util.LamportClock;
import core.launcher.server.ServerConfig;
import core.launcher.server.net.ClientSession;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ObjectOutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class NodeRegistryTest {

    @TempDir
    Path tempDir;

    private ServerConfig newConfig(String authToken) {
        return new ServerConfig(
                "127.0.0.1",
                54321,
                1000L,
                2,
                4,
                30_000L,
                65_536,
                tempDir.resolve("results"),
                tempDir.resolve("tasks-wal.jsonl"),
                authToken,
                "WARN",
                null,
                false,
                "ERROR"
        );
    }

    private static SocketPair createSession(ServerConfig config, NodeRegistry registry) throws Exception {
        ServerSocket ss = new ServerSocket(0, 5, InetAddress.getLoopbackAddress());
        Socket clientEnd = new Socket(InetAddress.getLoopbackAddress(), ss.getLocalPort());
        Socket serverEnd = ss.accept();
        ss.close();
        // Send ObjectOutputStream header from client side so TcpConnection's ObjectInputStream does not block
        ObjectOutputStream clientOut = new ObjectOutputStream(clientEnd.getOutputStream());
        clientOut.flush();
        ClientSession session = new ClientSession(serverEnd, config, registry, new LamportClock(), null, null);
        return new SocketPair(session, clientEnd);
    }

    @Test
    void registersNewNodeAndAssignsGeneratedIdAndEpoch() throws Exception {
        ServerConfig config = newConfig("");
        NodeRegistry registry = new NodeRegistry(config);

        try (SocketPair pair = createSession(config, registry)) {
            NodeInfo info = new NodeInfo("", "worker-1", "192.168.1.10", "Linux", 4, 2, "1.0.0");
            AtomicBoolean ackCallbackCalled = new AtomicBoolean(false);

            NodeRegistry.RegistrationOutcome outcome = registry.register(
                    RegisterMessage.create(info, "", 1L),
                    pair.session,
                    (id, epoch) -> ackCallbackCalled.set(true)
            );

            assertTrue(outcome.accepted());
            assertTrue(ackCallbackCalled.get());
            assertEquals("node-1", outcome.entry().nodeId());
            assertEquals(1L, outcome.assignedEpoch());
            assertEquals(NodeStatus.ACTIVE, outcome.entry().status());
            assertEquals(1, registry.listAll().size());
        }
    }

    @Test
    void rejectsRegistrationWithInvalidAuthToken() throws Exception {
        ServerConfig config = newConfig("top-secret");
        NodeRegistry registry = new NodeRegistry(config);

        try (SocketPair pair = createSession(config, registry)) {
            NodeInfo info = new NodeInfo("node-x", "worker-x", "192.168.1.11", "Linux", 4, 2, "1.0.0");
            NodeRegistry.RegistrationOutcome rejected = registry.register(
                    RegisterMessage.create(info, "wrong-token", 1L),
                    pair.session,
                    null
            );

            assertFalse(rejected.accepted());
            assertEquals("AUTH_FAILED", rejected.errorCode());
            assertTrue(registry.listAll().isEmpty());
        }
    }

    @Test
    void heartbeatTransitionsSuspectedRecoveryOfflineAndStaleEpochIgnored() throws Exception {
        ServerConfig config = newConfig("");
        NodeRegistry registry = new NodeRegistry(config);
        AtomicInteger suspectedEvents = new AtomicInteger();
        AtomicInteger recoveredEvents = new AtomicInteger();
        AtomicInteger offlineEvents = new AtomicInteger();

        registry.addListener(new NodeEventListener() {
            @Override
            public void onNodeSuspected(NodeEntry entry, long silenceDurationMs) {
                suspectedEvents.incrementAndGet();
            }

            @Override
            public void onNodeRecovered(NodeEntry entry) {
                recoveredEvents.incrementAndGet();
            }

            @Override
            public void onNodeOffline(NodeEntry entry, String reason) {
                offlineEvents.incrementAndGet();
            }
        });

        try (SocketPair pair1 = createSession(config, registry);
             SocketPair pair2 = createSession(config, registry)) {

            NodeInfo info = new NodeInfo("node-alpha", "alpha", "192.168.1.20", "Windows 11", 8, 4, "1.0.0");
            NodeRegistry.RegistrationOutcome reg1 = registry.register(
                    RegisterMessage.create(info, "", 1L), pair1.session, null);
            NodeEntry entry = reg1.entry();
            assertNotNull(entry);

            // Simulate > 2*H silence -> SUSPECTED
            long futureSuspected = entry.lastHeartbeatEpochMs() + config.suspectedTimeoutMs() + 50;
            registry.markNodeSuspected(entry, futureSuspected, config.suspectedTimeoutMs());
            assertEquals(NodeStatus.SUSPECTED, entry.status());
            assertEquals(1, suspectedEvents.get());

            // Late valid heartbeat -> recovers back to ACTIVE
            assertTrue(registry.recordHeartbeat(HeartbeatMessage.create(
                    "node-alpha", 1L, List.of("task-1"), 3, 25.0, 2048L, 2L)));
            assertEquals(NodeStatus.ACTIVE, entry.status());
            assertEquals(1, recoveredEvents.get());
            assertEquals(3, entry.freeSlots());

            // Simulate > 4*H silence -> OFFLINE
            long futureOffline = entry.lastHeartbeatEpochMs() + config.offlineTimeoutMs() + 50;
            registry.markNodeOfflineOnTimeout(entry, futureOffline, config.offlineTimeoutMs());
            assertEquals(NodeStatus.OFFLINE, entry.status());
            assertEquals(1, offlineEvents.get());

            // Re-register with new session -> epoch increments to 2, ACTIVE again
            NodeRegistry.RegistrationOutcome reg2 = registry.register(
                    RegisterMessage.create(info, "", 3L), pair2.session, null);
            assertTrue(reg2.accepted());
            assertEquals(2L, reg2.assignedEpoch());
            assertEquals(NodeStatus.ACTIVE, entry.status());

            // Heartbeat with stale epoch=1 must be ignored
            assertFalse(registry.recordHeartbeat(HeartbeatMessage.create(
                    "node-alpha", 1L, List.of(), 4, 10.0, 4096L, 4L)));
            assertEquals(2L, entry.sessionEpoch());
        }
    }

    @Test
    void gracefulSessionCloseMarksNodeDisconnected() throws Exception {
        ServerConfig config = newConfig("");
        NodeRegistry registry = new NodeRegistry(config);
        AtomicBoolean disconnectedEvent = new AtomicBoolean(false);
        registry.addListener(new NodeEventListener() {
            @Override
            public void onNodeDisconnected(NodeEntry entry, String reason) {
                disconnectedEvent.set(true);
            }
        });

        try (SocketPair pair = createSession(config, registry)) {
            NodeInfo info = new NodeInfo("node-graceful", "host-g", "192.168.1.30", "Linux", 4, 2, "1.0.0");
            NodeEntry entry = registry.register(RegisterMessage.create(info, "", 1L), pair.session, null).entry();

            registry.onSessionClosed(pair.session, true, "Agent shutting down");
            assertEquals(NodeStatus.DISCONNECTED, entry.status());
            assertTrue(disconnectedEvent.get());
        }
    }

    private record SocketPair(ClientSession session, Socket clientEnd) implements AutoCloseable {
        @Override
        public void close() throws Exception {
            session.closeQuietly();
            clientEnd.close();
        }
    }
}

package core.launcher.integration;

import core.launcher.agent.net.MulticastDiscoveryClient;
import core.launcher.common.model.OutputStreamType;
import core.launcher.common.model.TaskStatus;
import core.launcher.common.net.DiscoveryProtocol;
import core.launcher.common.protocol.TaskOutputChunkMessage;
import core.launcher.common.util.LamportClock;
import core.launcher.server.ServerConfig;
import core.launcher.server.console.OperatorConsole;
import core.launcher.server.net.MulticastBeacon;
import core.launcher.server.net.TcpAcceptor;
import core.launcher.server.registry.HeartbeatMonitor;
import core.launcher.server.registry.NodeRegistry;
import core.launcher.server.results.ResultStore;
import core.launcher.server.tasks.TaskEntry;
import core.launcher.server.tasks.TaskEventListener;
import core.launcher.server.tasks.TaskManager;
import core.launcher.server.tasks.TaskRepository;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;

import static core.launcher.integration.EndToEndClusterTest.await;
import static core.launcher.integration.EndToEndClusterTest.findFreePort;
import static core.launcher.integration.EndToEndClusterTest.isActive;
import static core.launcher.integration.EndToEndClusterTest.startAgent;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ExtensionsIntegrationTest {

    private static final boolean IS_WINDOWS =
            System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");

    @TempDir
    Path tempDir;

    @Test
    void streamsLiveStdoutAndStderrChunksToServerAndConsole() throws Exception {
        int port = findFreePort();
        ServerConfig serverConfig = new ServerConfig(
                "127.0.0.1", port, 500L, 2, 4, 30_000L, 65_536,
                tempDir.resolve("results-stream"), tempDir.resolve("wal-stream.jsonl"),
                "", "WARN", null, false, "ERROR"
        );

        LamportClock clock = new LamportClock();
        NodeRegistry registry = new NodeRegistry(serverConfig);
        TaskRepository repo = new TaskRepository();
        TaskManager taskManager = new TaskManager(serverConfig, registry, repo,
                new ResultStore(serverConfig.resultsDir()), clock);
        registry.addListener(taskManager);

        ByteArrayOutputStream consoleOut = new ByteArrayOutputStream();
        OperatorConsole console = new OperatorConsole(
                serverConfig, registry, repo, taskManager,
                new BufferedReader(new StringReader("")),
                new PrintStream(consoleOut, true, StandardCharsets.UTF_8),
                () -> {}
        );
        console.setStreamAllEnabled(true);
        taskManager.addListener(console);

        List<TaskOutputChunkMessage> receivedChunks = new CopyOnWriteArrayList<>();
        taskManager.addListener(new TaskEventListener() {
            @Override
            public void onTaskOutputChunk(TaskEntry entry, TaskOutputChunkMessage chunk) {
                receivedChunks.add(chunk);
            }
        });

        HeartbeatMonitor monitor = new HeartbeatMonitor(serverConfig, registry);
        TcpAcceptor acceptor = new TcpAcceptor(serverConfig, registry, clock, taskManager::handleAgentMessage);
        monitor.start();
        acceptor.start();

        EndToEndClusterTest.InProcessAgent agent = startAgent(port, "node-stream", 2, "", Set.of());
        try {
            await("node-stream ACTIVE", 10_000, () -> isActive(registry, "node-stream"));

            String cmd = IS_WINDOWS
                    ? "echo STREAM_OUT_1 & echo STREAM_ERR_1 1>&2"
                    : "echo STREAM_OUT_1; echo STREAM_ERR_1 1>&2";
            TaskEntry task = taskManager.submit(new TaskManager.SubmissionRequest(
                    "node-stream", cmd, List.of(), true, null, Map.of(), null)).tasks().get(0);

            await("stream task COMPLETED", 10_000, () -> task.status() == TaskStatus.COMPLETED);
            await("chunks received", 5_000, () ->
                    receivedChunks.stream().anyMatch(c -> c.streamType() == OutputStreamType.STDOUT
                            && c.chunk().contains("STREAM_OUT_1"))
                            && receivedChunks.stream().anyMatch(c -> c.streamType() == OutputStreamType.STDERR
                            && c.chunk().contains("STREAM_ERR_1")));

            String printed = consoleOut.toString(StandardCharsets.UTF_8);
            assertTrue(printed.contains("[OUT " + task.taskId() + "@node-stream] STREAM_OUT_1"),
                    "Console should display live stdout chunk, got:\n" + printed);
            assertTrue(printed.contains("[ERR " + task.taskId() + "@node-stream] STREAM_ERR_1"),
                    "Console should display live stderr chunk, got:\n" + printed);
        } finally {
            agent.close();
            monitor.close();
            acceptor.close();
        }
    }

    @Test
    void udpMulticastDiscoveryFindsRunningServerBeacon() throws Exception {
        int tcpPort = findFreePort();
        int udpPort = 54399;
        ServerConfig serverConfig = new ServerConfig(
                "127.0.0.1", tcpPort, 500L, 2, 4, 30_000L, 65_536,
                tempDir.resolve("results-udp"), tempDir.resolve("wal-udp.jsonl"),
                "secret-token", "WARN", null, false, "ERROR",
                true, DiscoveryProtocol.DEFAULT_MULTICAST_GROUP, udpPort
        );

        try (MulticastBeacon beacon = new MulticastBeacon(serverConfig)) {
            boolean started = beacon.start();
            assertTrue(started, "MulticastBeacon should start on loopback/LAN");

            Optional<DiscoveryProtocol.DiscoveredServer> discovered = MulticastDiscoveryClient.discover(
                    DiscoveryProtocol.DEFAULT_MULTICAST_GROUP,
                    udpPort,
                    5_000L
            );
            assertTrue(discovered.isPresent(), "Agent should discover server via UDP multicast");
            assertEquals(tcpPort, discovered.get().port());
            assertTrue(discovered.get().tokenRequired());
            assertFalse(discovered.get().host().isBlank());
        }
    }
}

package core.launcher.server.tasks;

import core.launcher.common.model.NodeInfo;
import core.launcher.common.model.TaskResult;
import core.launcher.common.model.TaskSpec;
import core.launcher.common.model.TaskStatus;
import core.launcher.common.protocol.RegisterMessage;
import core.launcher.common.util.LamportClock;
import core.launcher.server.ServerConfig;
import core.launcher.server.net.ClientSession;
import core.launcher.server.registry.NodeRegistry;
import core.launcher.server.results.ResultStore;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ObjectOutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class TaskStateMachineTest {

    @TempDir
    Path tempDir;

    private static TaskSpec sampleSpec(String taskId) {
        return new TaskSpec(taskId, null, "echo", List.of("hello"), true, null, Map.of(), 10_000L, 65_536);
    }

    @Test
    void followsValidLifecycleAndRejectsInvalidTransitions() {
        TaskEntry entry = new TaskEntry("task-1", null, "node-1", sampleSpec("task-1"), 1000L);
        assertEquals(TaskStatus.CREATED, entry.status());

        assertTrue(entry.markQueued());
        assertEquals(TaskStatus.QUEUED, entry.status());
        assertFalse(entry.markQueued(), "Cannot transition QUEUED -> QUEUED");

        assertTrue(entry.markDispatched(1010L));
        assertEquals(TaskStatus.DISPATCHED, entry.status());
        assertTrue(entry.isInFlight());

        assertTrue(entry.markStarted(4321L, 1020L));
        assertEquals(TaskStatus.RUNNING, entry.status());
        assertEquals(4321L, entry.pid());
        assertTrue(entry.isInFlight());

        TaskResult result = new TaskResult("task-1", "node-1", TaskStatus.COMPLETED, 0,
                "hello\n", "", false, 1020L, 1120L, null);
        assertTrue(entry.markFinished(result, 1125L));
        assertEquals(TaskStatus.COMPLETED, entry.status());
        assertFalse(entry.isInFlight());
        assertEquals(100L, entry.durationMs());

        // Terminal state must reject further transitions
        assertFalse(entry.markLost("late disconnect", 2000L));
        assertFalse(entry.markCancelledLocally("too late", 2000L));
        assertFalse(entry.markFinished(result, 2000L));
    }

    @Test
    void allowsLateBufferedResultRecoveryFromLostState() {
        TaskEntry entry = new TaskEntry("task-2", null, "node-1", sampleSpec("task-2"), 1000L);
        assertTrue(entry.markDispatched(1005L));
        assertTrue(entry.markStarted(999L, 1010L));
        assertTrue(entry.markLost("Node went OFFLINE", 1500L));
        assertEquals(TaskStatus.LOST, entry.status());

        TaskResult lateResult = new TaskResult("task-2", "node-1", TaskStatus.COMPLETED, 0,
                "recovered-out", "", false, 1010L, 1400L, null);
        assertTrue(entry.markFinished(lateResult, 2000L));
        assertEquals(TaskStatus.COMPLETED, entry.status());
        assertEquals("recovered-out", entry.result().stdout());
    }

    @Test
    void supportsLocalCancellationOfQueuedTask() {
        TaskEntry entry = new TaskEntry("task-3", null, "node-1", sampleSpec("task-3"), 1000L);
        assertTrue(entry.markQueued());
        assertTrue(entry.markCancelledLocally("Cancelled by operator", 1200L));
        assertEquals(TaskStatus.CANCELLED, entry.status());
        assertEquals("Cancelled by operator", entry.statusReason());
    }

    @Test
    void resultStoreWritesValidJsonAndLogFiles() throws Exception {
        ResultStore store = new ResultStore(tempDir.resolve("results"));
        TaskEntry entry = new TaskEntry("task-42", "job-1", "node-1", sampleSpec("task-42"), 1000L);
        entry.markDispatched(1010L);
        entry.markStarted(555L, 1020L);
        entry.markFinished(new TaskResult(
                "task-42", "node-1", TaskStatus.COMPLETED, 42,
                "line1\n\"quoted\"", "err-line", false, 1020L, 1220L, null
        ), 1225L);

        ResultStore.SavedFiles saved = store.save(entry);
        assertTrue(Files.exists(saved.jsonFile()));
        assertTrue(Files.exists(saved.logFile()));

        String json = Files.readString(saved.jsonFile());
        assertTrue(json.contains("\"taskId\": \"task-42\""));
        assertTrue(json.contains("\"exitCode\": 42"));
        assertTrue(json.contains("\\\"quoted\\\""));

        String log = Files.readString(saved.logFile());
        assertTrue(log.contains("Task ID:     task-42"));
        assertTrue(log.contains("Exit Code:   42"));
        assertTrue(log.contains("err-line"));
    }

    @Test
    void nodeSelectorHandlesSingleListAllAutoAndRejectsOffline() throws Exception {
        ServerConfig config = new ServerConfig(
                "127.0.0.1", 54321, 1000L, 2, 4, 30_000L, 65_536,
                tempDir.resolve("results"), tempDir.resolve("wal.jsonl"),
                "", "WARN", null, false, "ERROR"
        );
        NodeRegistry registry = new NodeRegistry(config);
        NodeSelector selector = new NodeSelector(registry);

        try (ServerSocket ss = new ServerSocket(0, 5, InetAddress.getLoopbackAddress());
             Socket c1 = new Socket(InetAddress.getLoopbackAddress(), ss.getLocalPort());
             Socket s1 = ss.accept();
             Socket c2 = new Socket(InetAddress.getLoopbackAddress(), ss.getLocalPort());
             Socket s2 = ss.accept()) {

            new ObjectOutputStream(c1.getOutputStream()).flush();
            new ObjectOutputStream(c2.getOutputStream()).flush();
            ClientSession sess1 = new ClientSession(s1, config, registry, new LamportClock(), null, null);
            ClientSession sess2 = new ClientSession(s2, config, registry, new LamportClock(), null, null);
            registry.register(RegisterMessage.create(
                    new NodeInfo("node-1", "pc-1", "10.0.0.1", "Linux", 4, 1, "1.0"), "", 1L), sess1, null);
            registry.register(RegisterMessage.create(
                    new NodeInfo("node-2", "pc-2", "10.0.0.2", "Linux", 8, 4, "1.0"), "", 2L), sess2, null);

            // auto should pick node-2 (4 free slots vs 1)
            NodeSelector.SelectionResult autoRes = selector.select("auto", id -> 0);
            assertTrue(autoRes.success());
            assertEquals("node-2", autoRes.nodes().get(0).nodeId());

            // all should select both as a group job
            NodeSelector.SelectionResult allRes = selector.select("all", id -> 0);
            assertTrue(allRes.success());
            assertTrue(allRes.groupJob());
            assertEquals(2, allRes.nodes().size());

            // list by hostname works
            NodeSelector.SelectionResult listRes = selector.select("pc-1,node-2", id -> 0);
            assertTrue(listRes.success());
            assertEquals(2, listRes.nodes().size());

            // offline node rejected
            registry.onSessionClosed(sess1, false, "dropped");
            NodeSelector.SelectionResult offlineRes = selector.select("node-1", id -> 0);
            assertFalse(offlineRes.success());
            assertTrue(offlineRes.errorMessage().contains("OFFLINE"));

            sess1.closeQuietly();
            sess2.closeQuietly();
        }
    }
}

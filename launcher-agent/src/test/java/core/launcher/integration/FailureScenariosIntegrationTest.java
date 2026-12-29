package core.launcher.integration;

import core.launcher.common.model.NodeStatus;
import core.launcher.common.model.TaskStatus;
import core.launcher.common.util.LamportClock;
import core.launcher.server.ServerConfig;
import core.launcher.server.net.TcpAcceptor;
import core.launcher.server.registry.HeartbeatMonitor;
import core.launcher.server.registry.NodeEntry;
import core.launcher.server.registry.NodeRegistry;
import core.launcher.server.results.ResultStore;
import core.launcher.server.tasks.TaskEntry;
import core.launcher.server.tasks.TaskManager;
import core.launcher.server.tasks.TaskRepository;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import static core.launcher.integration.EndToEndClusterTest.await;
import static core.launcher.integration.EndToEndClusterTest.findFreePort;
import static core.launcher.integration.EndToEndClusterTest.isActive;
import static core.launcher.integration.EndToEndClusterTest.startAgent;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class FailureScenariosIntegrationTest {

    private static final boolean IS_WINDOWS =
            System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");

    @TempDir
    Path tempDir;

    @Test
    void handlesTimeoutCancellationAndAbruptDisconnectWithLostTask() throws Exception {
        int port = findFreePort();
        ServerConfig serverConfig = new ServerConfig(
                "127.0.0.1", port, 500L, 2, 4, 30_000L, 65_536,
                tempDir.resolve("results-fail"), tempDir.resolve("wal-fail.jsonl"),
                "", "WARN", null, false, "ERROR"
        );

        LamportClock clock = new LamportClock();
        NodeRegistry registry = new NodeRegistry(serverConfig);
        TaskRepository repo = new TaskRepository();
        TaskManager taskManager = new TaskManager(serverConfig, registry, repo,
                new ResultStore(serverConfig.resultsDir()), clock);
        registry.addListener(taskManager);

        HeartbeatMonitor monitor = new HeartbeatMonitor(serverConfig, registry);
        TcpAcceptor acceptor = new TcpAcceptor(serverConfig, registry, clock, taskManager::handleAgentMessage);
        monitor.start();
        acceptor.start();

        EndToEndClusterTest.InProcessAgent agent = startAgent(port, "node-fail", 2, "", Set.of());
        String longSleep = IS_WINDOWS ? "ping -n 20 127.0.0.1" : "sleep 20";

        try {
            await("node-fail ACTIVE", 10_000, () -> isActive(registry, "node-fail"));

            // T-23: task exceeding timeout -> TIMEOUT
            TaskEntry timeoutTask = taskManager.submit(new TaskManager.SubmissionRequest(
                    "node-fail", longSleep, List.of(), true, null, Map.of(), 900L)).tasks().get(0);
            await("timeoutTask TIMEOUT", 10_000, () -> timeoutTask.status() == TaskStatus.TIMEOUT);

            // T-24: cancel running task -> CANCELLED
            TaskEntry cancelTask = taskManager.submit(new TaskManager.SubmissionRequest(
                    "node-fail", longSleep, List.of(), true, null, Map.of(), 20_000L)).tasks().get(0);
            await("cancelTask RUNNING", 10_000, () -> cancelTask.status() == TaskStatus.RUNNING);
            TaskManager.CancelOutcome cancelOut = taskManager.cancelTask(cancelTask.taskId(), "test cancel");
            assertTrue(cancelOut.success());
            await("cancelTask CANCELLED", 10_000, () -> cancelTask.status() == TaskStatus.CANCELLED);

            // T-32: agent vanishes mid-task -> node DISCONNECTED/OFFLINE and task LOST
            TaskEntry lostTask = taskManager.submit(new TaskManager.SubmissionRequest(
                    "node-fail", longSleep, List.of(), true, null, Map.of(), 20_000L)).tasks().get(0);
            await("lostTask RUNNING", 10_000, () -> lostTask.status() == TaskStatus.RUNNING);

            agent.close();
            await("node-fail not ACTIVE and lostTask LOST", 10_000, () ->
                    !isActive(registry, "node-fail")
                            && lostTask.status() == TaskStatus.LOST
                            && java.nio.file.Files.exists(serverConfig.resultsDir().resolve(lostTask.taskId() + ".log")));
        } finally {
            agent.close();
            monitor.close();
            acceptor.close();
        }
    }

    @Test
    void agentReconnectsWithIncrementedEpochAndDeliversBufferedResultAfterServerRestart() throws Exception {
        int port = findFreePort();
        ServerConfig serverConfig = new ServerConfig(
                "127.0.0.1", port, 500L, 2, 4, 30_000L, 65_536,
                tempDir.resolve("results-rec"), tempDir.resolve("wal-rec.jsonl"),
                "", "WARN", null, false, "ERROR"
        );

        LamportClock clock = new LamportClock();
        NodeRegistry registry = new NodeRegistry(serverConfig);
        TaskRepository repo = new TaskRepository();
        TaskManager taskManager = new TaskManager(serverConfig, registry, repo,
                new ResultStore(serverConfig.resultsDir()), clock);
        registry.addListener(taskManager);

        HeartbeatMonitor monitor = new HeartbeatMonitor(serverConfig, registry);
        TcpAcceptor acceptor1 = new TcpAcceptor(serverConfig, registry, clock, taskManager::handleAgentMessage);
        TcpAcceptor acceptor2 = null;

        monitor.start();
        acceptor1.start();

        EndToEndClusterTest.InProcessAgent agent = startAgent(port, "node-rec", 2, "", Set.of());
        String mediumSleep = IS_WINDOWS ? "ping -n 3 127.0.0.1" : "sleep 2";

        try {
            await("node-rec ACTIVE epoch 1", 10_000, () ->
                    isActive(registry, "node-rec")
                            && registry.findById("node-rec").map(NodeEntry::sessionEpoch).orElse(0L) == 1L);

            // Start a ~2s task, then drop server acceptor while task is running
            TaskEntry task = taskManager.submit(new TaskManager.SubmissionRequest(
                    "node-rec", mediumSleep, List.of(), true, null, Map.of(), 15_000L)).tasks().get(0);
            await("task RUNNING", 10_000, () -> task.status() == TaskStatus.RUNNING);

            // Close acceptor1 (simulating temporary network/server outage) -> task becomes LOST
            acceptor1.close();
            await("node-rec disconnected/offline and task LOST", 10_000, () ->
                    !isActive(registry, "node-rec") && task.status() == TaskStatus.LOST);

            // Start acceptor2 on the same port; agent should auto-reconnect with epoch=2
            // and flush its buffered TaskFinishedMessage, recovering LOST -> COMPLETED (T-05, T-73)
            acceptor2 = new TcpAcceptor(serverConfig, registry, clock, taskManager::handleAgentMessage);
            acceptor2.start();

            await("node-rec reconnected with epoch=2", 15_000, () ->
                    isActive(registry, "node-rec")
                            && registry.findById("node-rec").map(NodeEntry::sessionEpoch).orElse(0L) == 2L);
            assertEquals(NodeStatus.ACTIVE, registry.findById("node-rec").orElseThrow().status());

            await("buffered result recovered LOST -> COMPLETED", 15_000, () ->
                    task.status() == TaskStatus.COMPLETED);
            assertEquals(0, task.result().exitCode());
        } finally {
            agent.close();
            monitor.close();
            acceptor1.close();
            if (acceptor2 != null) {
                acceptor2.close();
            }
        }
    }
}

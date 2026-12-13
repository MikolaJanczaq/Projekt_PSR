package core.launcher.integration;

import core.launcher.agent.AgentConfig;
import core.launcher.agent.exec.AgentTaskExecutor;
import core.launcher.agent.net.HeartbeatSender;
import core.launcher.agent.net.ServerConnectionManager;
import core.launcher.agent.net.SystemInfoCollector;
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

import java.net.InetAddress;
import java.net.ServerSocket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class EndToEndClusterTest {

    private static final boolean IS_WINDOWS =
            System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");

    @TempDir
    Path tempDir;

    @Test
    void registersThreeAgentsAndExecutesSingleBroadcastAutoQueuedAndResultPersistence() throws Exception {
        int port = findFreePort();
        Path resultsDir = tempDir.resolve("results");
        ServerConfig serverConfig = new ServerConfig(
                "127.0.0.1", port, 500L, 2, 4, 30_000L, 65_536,
                resultsDir, tempDir.resolve("wal.jsonl"),
                "cluster-secret", "WARN", null, false, "ERROR"
        );

        LamportClock serverClock = new LamportClock();
        NodeRegistry registry = new NodeRegistry(serverConfig);
        TaskRepository repo = new TaskRepository();
        ResultStore resultStore = new ResultStore(resultsDir);
        TaskManager taskManager = new TaskManager(serverConfig, registry, repo, resultStore, serverClock);
        registry.addListener(taskManager);

        HeartbeatMonitor monitor = new HeartbeatMonitor(serverConfig, registry);
        TcpAcceptor acceptor = new TcpAcceptor(serverConfig, registry, serverClock, taskManager::handleAgentMessage);

        monitor.start();
        acceptor.start();

        InProcessAgent agent1 = startAgent(port, "node-1", 1, "cluster-secret", Set.of());
        InProcessAgent agent2 = startAgent(port, "node-2", 2, "cluster-secret", Set.of());
        InProcessAgent agent3 = startAgent(port, "node-3", 4, "cluster-secret", Set.of());
        InProcessAgent unauthorized = startAgent(port, "node-bad", 1, "wrong-secret", Set.of());

        try {
            // T-01, T-02: 3 authorized agents register and become ACTIVE
            await("3 agents ACTIVE", 10_000, () ->
                    isActive(registry, "node-1")
                            && isActive(registry, "node-2")
                            && isActive(registry, "node-3"));

            // T-60: unauthorized agent must NOT be registered
            Thread.sleep(300);
            assertTrue(registry.findById("node-bad").isEmpty(),
                    "Agent with invalid authToken must be rejected");

            // T-10, T-40, T-43: single-node execution capturing stdout, stderr, non-zero exitCode + ResultStore
            String outErrCmd = IS_WINDOWS
                    ? "echo E2E_OUT & echo E2E_ERR 1>&2 & exit /b 7"
                    : "echo E2E_OUT; echo E2E_ERR 1>&2; exit 7";
            TaskManager.SubmissionOutcome single = taskManager.submit(new TaskManager.SubmissionRequest(
                    "node-2", outErrCmd, List.of(), true, null, Map.of(), null));
            assertTrue(single.accepted());
            assertEquals(1, single.tasks().size());
            TaskEntry t1 = single.tasks().get(0);
            await("t1 COMPLETED and saved", 10_000, () ->
                    t1.status() == TaskStatus.COMPLETED
                            && Files.exists(resultsDir.resolve(t1.taskId() + ".json"))
                            && Files.exists(resultsDir.resolve(t1.taskId() + ".log")));
            assertEquals("node-2", t1.nodeId());
            assertEquals(7, t1.result().exitCode());
            assertTrue(t1.result().stdout().contains("E2E_OUT"));
            assertTrue(t1.result().stderr().contains("E2E_ERR"));

            // T-11: broadcast 'all' creates group job across all 3 nodes
            TaskManager.SubmissionOutcome allOut = taskManager.submit(new TaskManager.SubmissionRequest(
                    "all", "echo hello-all", List.of(), true, null, Map.of(), null));
            assertTrue(allOut.accepted());
            assertNotNull(allOut.jobId());
            assertEquals(3, allOut.tasks().size());
            for (TaskEntry te : allOut.tasks()) {
                await("all task " + te.taskId(), 10_000, () -> te.status() == TaskStatus.COMPLETED);
                assertTrue(te.result().stdout().contains("hello-all"));
            }

            // T-12: 'auto' picks node-3 (4 free slots vs 2 and 1)
            TaskManager.SubmissionOutcome autoOut = taskManager.submit(new TaskManager.SubmissionRequest(
                    "auto", "echo auto-target", List.of(), true, null, Map.of(), null));
            assertTrue(autoOut.accepted());
            TaskEntry tAuto = autoOut.tasks().get(0);
            assertEquals("node-3", tAuto.nodeId());
            await("tAuto COMPLETED", 10_000, () -> tAuto.status() == TaskStatus.COMPLETED);

            // T-26: slot-aware queueing on node-1 (maxTasks=1)
            String shortSleep = IS_WINDOWS ? "ping -n 2 127.0.0.1" : "sleep 1";
            TaskEntry q1 = taskManager.submit(new TaskManager.SubmissionRequest(
                    "node-1", shortSleep, List.of(), true, null, Map.of(), null)).tasks().get(0);
            TaskEntry q2 = taskManager.submit(new TaskManager.SubmissionRequest(
                    "node-1", "echo after-queue", List.of(), true, null, Map.of(), null)).tasks().get(0);
            assertEquals(TaskStatus.QUEUED, q2.status());
            await("q1 and q2 COMPLETED", 15_000, () ->
                    q1.status() == TaskStatus.COMPLETED && q2.status() == TaskStatus.COMPLETED);
            assertTrue(q2.result().stdout().contains("after-queue"));

            // T-06: graceful disconnect transitions node to DISCONNECTED
            agent3.close();
            await("node-3 DISCONNECTED", 5_000, () ->
                    registry.findById("node-3")
                            .map(NodeEntry::status)
                            .map(s -> s == NodeStatus.DISCONNECTED)
                            .orElse(false));
        } finally {
            unauthorized.close();
            agent1.close();
            agent2.close();
            agent3.close();
            monitor.close();
            acceptor.close();
        }
    }

    @Test
    void enforcesAgentCommandWhitelist() throws Exception {
        int port = findFreePort();
        ServerConfig serverConfig = new ServerConfig(
                "127.0.0.1", port, 500L, 2, 4, 30_000L, 65_536,
                tempDir.resolve("results-wl"), tempDir.resolve("wal-wl.jsonl"),
                "", "WARN", null, false, "ERROR"
        );

        LamportClock serverClock = new LamportClock();
        NodeRegistry registry = new NodeRegistry(serverConfig);
        TaskRepository repo = new TaskRepository();
        TaskManager taskManager = new TaskManager(serverConfig, registry, repo,
                new ResultStore(serverConfig.resultsDir()), serverClock);
        registry.addListener(taskManager);

        HeartbeatMonitor monitor = new HeartbeatMonitor(serverConfig, registry);
        TcpAcceptor acceptor = new TcpAcceptor(serverConfig, registry, serverClock, taskManager::handleAgentMessage);
        monitor.start();
        acceptor.start();

        InProcessAgent restrictedAgent = startAgent(port, "node-wl", 2, "", Set.of("java"));
        try {
            await("node-wl ACTIVE", 10_000, () -> isActive(registry, "node-wl"));

            // T-61: command not on whitelist -> REJECTED
            TaskEntry rejectedTask = taskManager.submit(new TaskManager.SubmissionRequest(
                    "node-wl", "echo blocked", List.of(), true, null, Map.of(), null)).tasks().get(0);
            await("rejectedTask REJECTED", 10_000, () -> rejectedTask.status() == TaskStatus.REJECTED);
            assertFalse(rejectedTask.statusReason().isBlank());
        } finally {
            restrictedAgent.close();
            monitor.close();
            acceptor.close();
        }
    }

    static InProcessAgent startAgent(int port, String nodeId, int maxTasks, String token, Set<String> whitelist) {
        AgentConfig config = new AgentConfig(
                "127.0.0.1", port, nodeId, nodeId, maxTasks,
                300L, 2_000L, "", token, whitelist, "WARN"
        );
        LamportClock clock = new LamportClock();
        SystemInfoCollector info = new SystemInfoCollector(config);
        ServerConnectionManager connMgr = new ServerConnectionManager(config, info, clock);
        AgentTaskExecutor executor = new AgentTaskExecutor(config, connMgr, clock);
        HeartbeatSender hb = new HeartbeatSender(config, connMgr, info, clock, executor::runningTaskIds);

        connMgr.setTaskMessageHandler(executor::handleMessage);
        connMgr.addSessionListener(executor);
        connMgr.addSessionListener(hb);
        connMgr.start();
        return new InProcessAgent(connMgr, executor, hb);
    }

    static int findFreePort() throws Exception {
        try (ServerSocket ss = new ServerSocket(0, 5, InetAddress.getLoopbackAddress())) {
            return ss.getLocalPort();
        }
    }

    static boolean isActive(NodeRegistry registry, String nodeId) {
        return registry.findById(nodeId)
                .map(NodeEntry::status)
                .map(s -> s == NodeStatus.ACTIVE)
                .orElse(false);
    }

    static void await(String label, long timeoutMs, BooleanSupplier condition) throws InterruptedException {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            if (condition.getAsBoolean()) {
                return;
            }
            Thread.sleep(40);
        }
        throw new AssertionError("Timed out waiting for: " + label);
    }

    record InProcessAgent(
            ServerConnectionManager connectionManager,
            AgentTaskExecutor taskExecutor,
            HeartbeatSender heartbeatSender
    ) implements AutoCloseable {
        @Override
        public void close() {
            heartbeatSender.close();
            taskExecutor.close();
            connectionManager.close();
        }
    }
}

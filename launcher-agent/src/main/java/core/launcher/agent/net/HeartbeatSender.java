package core.launcher.agent.net;

import core.launcher.agent.AgentConfig;
import core.launcher.common.protocol.HeartbeatMessage;
import core.launcher.common.util.AppLogger;
import core.launcher.common.util.LamportClock;

import java.io.Closeable;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Periodically sends {@link HeartbeatMessage} packets to the coordinator server
 * while the agent is registered (Heartbeat pattern).
 * Automatically starts/restarts scheduling on registration and pauses on disconnect.
 */
public final class HeartbeatSender implements AgentSessionListener, Closeable {

    private static final Logger LOG = AppLogger.getLogger(HeartbeatSender.class);

    private final AgentConfig config;
    private final ServerConnectionManager connectionManager;
    private final SystemInfoCollector systemInfoCollector;
    private final LamportClock logicalClock;
    private final Supplier<List<String>> runningTaskIdsSupplier;
    private final ScheduledExecutorService scheduler;

    private ScheduledFuture<?> activeTask;
    private boolean closed = false;

    public HeartbeatSender(
            AgentConfig config,
            ServerConnectionManager connectionManager,
            SystemInfoCollector systemInfoCollector,
            LamportClock logicalClock,
            Supplier<List<String>> runningTaskIdsSupplier
    ) {
        this.config = Objects.requireNonNull(config, "config must not be null");
        this.connectionManager = Objects.requireNonNull(connectionManager, "connectionManager must not be null");
        this.systemInfoCollector = Objects.requireNonNull(systemInfoCollector, "systemInfoCollector must not be null");
        this.logicalClock = Objects.requireNonNull(logicalClock, "logicalClock must not be null");
        this.runningTaskIdsSupplier = Objects.requireNonNull(runningTaskIdsSupplier, "runningTaskIdsSupplier must not be null");
        this.scheduler = Executors.newSingleThreadScheduledExecutor(runnable -> {
            Thread t = new Thread(runnable, "agent-heartbeat-sender");
            t.setDaemon(true);
            return t;
        });
    }

    @Override
    public synchronized void onRegistered(String nodeId, long sessionEpoch, long heartbeatIntervalMs) {
        if (closed) {
            return;
        }
        cancelActiveSchedule();
        long interval = Math.max(200L, heartbeatIntervalMs);
        this.activeTask = scheduler.scheduleAtFixedRate(
                () -> sendHeartbeatSafely(nodeId, sessionEpoch),
                interval,
                interval,
                TimeUnit.MILLISECONDS
        );
        LOG.info(() -> String.format(
                "HeartbeatSender scheduled every %d ms (nodeId=%s, epoch=%d)",
                interval,
                nodeId,
                sessionEpoch
        ));
    }

    @Override
    public synchronized void onDisconnected() {
        if (activeTask != null) {
            cancelActiveSchedule();
            LOG.fine("HeartbeatSender paused due to disconnect.");
        }
    }

    private void sendHeartbeatSafely(String expectedNodeId, long expectedEpoch) {
        try {
            if (!connectionManager.isRegistered()) {
                return;
            }
            if (connectionManager.sessionEpoch() != expectedEpoch) {
                return;
            }
            List<String> runningTasks = runningTaskIdsSupplier.get();
            if (runningTasks == null) {
                runningTasks = List.of();
            }
            int freeSlots = Math.max(0, config.maxConcurrentTasks() - runningTasks.size());
            double cpuLoad = systemInfoCollector.currentCpuLoad();
            long freeMemBytes = systemInfoCollector.freeMemoryBytes();

            HeartbeatMessage msg = HeartbeatMessage.create(
                    expectedNodeId,
                    expectedEpoch,
                    runningTasks,
                    freeSlots,
                    cpuLoad,
                    freeMemBytes,
                    logicalClock.tick()
            );

            boolean enqueued = connectionManager.send(msg);
            if (enqueued) {
                int runningCount = runningTasks.size();
                LOG.fine(() -> String.format(
                        "Sent Heartbeat (nodeId=%s, epoch=%d, runningTasks=%d, freeSlots=%d, cpu=%.1f%%)",
                        expectedNodeId,
                        expectedEpoch,
                        runningCount,
                        freeSlots,
                        cpuLoad
                ));
            }
        } catch (Exception ex) {
            LOG.log(Level.WARNING, "Failed to send HeartbeatMessage", ex);
        }
    }

    private void cancelActiveSchedule() {
        if (activeTask != null) {
            activeTask.cancel(false);
            activeTask = null;
        }
    }

    @Override
    public synchronized void close() {
        if (closed) {
            return;
        }
        closed = true;
        cancelActiveSchedule();
        scheduler.shutdownNow();
        LOG.info("HeartbeatSender stopped.");
    }
}

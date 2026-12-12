package core.launcher.server.registry;

import core.launcher.common.model.NodeStatus;
import core.launcher.common.util.AppLogger;
import core.launcher.server.ServerConfig;

import java.io.Closeable;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Periodic liveness monitor implementing the Heartbeat failure detection pattern on the server.
 * Transitions nodes from ACTIVE -> SUSPECTED after 2*H silence and from SUSPECTED/ACTIVE -> OFFLINE
 * after 4*H silence.
 */
public final class HeartbeatMonitor implements Closeable {

    private static final Logger LOG = AppLogger.getLogger(HeartbeatMonitor.class);

    private final ServerConfig config;
    private final NodeRegistry nodeRegistry;
    private final ScheduledExecutorService scheduler;
    private final AtomicBoolean started = new AtomicBoolean(false);
    private final long checkPeriodMs;

    public HeartbeatMonitor(ServerConfig config, NodeRegistry nodeRegistry) {
        this.config = config;
        this.nodeRegistry = nodeRegistry;
        this.checkPeriodMs = Math.min(1000L, Math.max(200L, config.heartbeatIntervalMs() / 2L));
        this.scheduler = Executors.newSingleThreadScheduledExecutor(runnable -> {
            Thread t = new Thread(runnable, "server-heartbeat-monitor");
            t.setDaemon(true);
            return t;
        });
    }

    public void start() {
        if (!started.compareAndSet(false, true)) {
            return;
        }
        scheduler.scheduleAtFixedRate(
                this::checkNodesSafely,
                checkPeriodMs,
                checkPeriodMs,
                TimeUnit.MILLISECONDS
        );
        LOG.info(() -> String.format(
                "HeartbeatMonitor started (checkPeriod=%dms, suspectedAfter=%dms, offlineAfter=%dms)",
                checkPeriodMs,
                config.suspectedTimeoutMs(),
                config.offlineTimeoutMs()
        ));
    }

    private void checkNodesSafely() {
        try {
            checkNodes();
        } catch (Exception ex) {
            LOG.log(Level.WARNING, "Unexpected error during HeartbeatMonitor sweep", ex);
        }
    }

    void checkNodes() {
        long now = System.currentTimeMillis();
        long suspectedTimeoutMs = config.suspectedTimeoutMs();
        long offlineTimeoutMs = config.offlineTimeoutMs();

        for (NodeEntry entry : nodeRegistry.listAll()) {
            NodeStatus status = entry.status();
            if (status != NodeStatus.ACTIVE && status != NodeStatus.SUSPECTED) {
                continue;
            }
            long elapsedMs = now - entry.lastHeartbeatEpochMs();
            if (elapsedMs > offlineTimeoutMs) {
                nodeRegistry.markNodeOfflineOnTimeout(entry, now, offlineTimeoutMs);
            } else if (elapsedMs > suspectedTimeoutMs && status == NodeStatus.ACTIVE) {
                nodeRegistry.markNodeSuspected(entry, now, suspectedTimeoutMs);
            }
        }
    }

    @Override
    public void close() {
        scheduler.shutdownNow();
        LOG.info("HeartbeatMonitor stopped.");
    }
}

package core.launcher.server.registry;

import core.launcher.common.model.NodeInfo;
import core.launcher.common.protocol.HeartbeatMessage;
import core.launcher.common.protocol.RegisterMessage;
import core.launcher.common.util.AppLogger;
import core.launcher.server.ServerConfig;
import core.launcher.server.net.ClientSession;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiConsumer;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Central registry of execution nodes connected to the coordinator server.
 * Handles node registration, authentication token verification, sessionEpoch assignment,
 * heartbeat updates, failure transitions, and node lookup.
 */
public final class NodeRegistry {

    private static final Logger LOG = AppLogger.getLogger(NodeRegistry.class);

    private final ServerConfig config;
    private final Map<String, NodeEntry> nodesById = new ConcurrentHashMap<>();
    private final List<NodeEventListener> listeners = new CopyOnWriteArrayList<>();
    private final AtomicInteger generatedIdCounter = new AtomicInteger(0);

    public NodeRegistry(ServerConfig config) {
        this.config = config;
    }

    public void addListener(NodeEventListener listener) {
        listeners.add(Objects.requireNonNull(listener, "listener must not be null"));
    }

    public void removeListener(NodeEventListener listener) {
        listeners.remove(listener);
    }

    public RegistrationOutcome register(
            RegisterMessage message,
            ClientSession session,
            BiConsumer<String, Long> onBeforePublishAck
    ) {
        String expectedToken = config.authToken();
        if (expectedToken != null && !expectedToken.isBlank()) {
            String providedToken = message.authToken() == null ? "" : message.authToken();
            if (!expectedToken.equals(providedToken)) {
                LOG.warning(() -> String.format(
                        "Rejected registration from %s (hostname=%s): invalid auth token",
                        session.remoteAddress(),
                        message.nodeInfo() != null ? message.nodeInfo().hostname() : "unknown"
                ));
                return RegistrationOutcome.rejected("AUTH_FAILED", "Invalid authentication token");
            }
        }

        NodeInfo rawInfo = message.nodeInfo();
        if (rawInfo == null) {
            return RegistrationOutcome.rejected("INVALID_PAYLOAD", "Missing NodeInfo in RegisterMessage");
        }

        String requestedId = (message.nodeId() != null && !message.nodeId().isBlank())
                ? message.nodeId().trim()
                : rawInfo.nodeId();

        String assignedId = (requestedId != null && !requestedId.isBlank())
                ? requestedId.trim()
                : nextGeneratedNodeId();

        String effectiveIp = resolveEffectiveIp(rawInfo.ipAddress(), session.remoteIp());
        NodeInfo normalizedInfo = new NodeInfo(
                assignedId,
                rawInfo.hostname(),
                effectiveIp,
                rawInfo.osName(),
                rawInfo.cpuCores(),
                rawInfo.maxConcurrentTasks(),
                rawInfo.agentVersion()
        );

        long now = System.currentTimeMillis();
        long[] assignedEpochHolder = new long[1];
        boolean[] isReconnectHolder = new boolean[1];
        ClientSession[] supersededSessionHolder = new ClientSession[1];

        NodeEntry entry = nodesById.compute(assignedId, (id, existing) -> {
            if (existing == null) {
                NodeEntry created = new NodeEntry(id, normalizedInfo, session, now);
                long epoch = created.sessionEpoch();
                assignedEpochHolder[0] = epoch;
                isReconnectHolder[0] = false;
                session.bindNode(id, epoch);
                if (onBeforePublishAck != null) {
                    onBeforePublishAck.accept(id, epoch);
                }
                return created;
            } else {
                supersededSessionHolder[0] = existing.onReRegistered(
                        normalizedInfo,
                        session,
                        now,
                        newEpoch -> {
                            session.bindNode(id, newEpoch);
                            if (onBeforePublishAck != null) {
                                onBeforePublishAck.accept(id, newEpoch);
                            }
                        }
                );
                assignedEpochHolder[0] = existing.sessionEpoch();
                isReconnectHolder[0] = true;
                return existing;
            }
        });

        if (supersededSessionHolder[0] != null) {
            supersededSessionHolder[0].closeQuietly();
        }

        long assignedEpoch = assignedEpochHolder[0];
        boolean isReconnect = isReconnectHolder[0];

        if (isReconnect) {
            LOG.info(() -> String.format(
                    "Node re-registered: id=%s, host=%s, ip=%s, os=%s, cpus=%d, maxTasks=%d, epoch=%d",
                    assignedId,
                    normalizedInfo.hostname(),
                    normalizedInfo.ipAddress(),
                    normalizedInfo.osName(),
                    normalizedInfo.cpuCores(),
                    normalizedInfo.maxConcurrentTasks(),
                    assignedEpoch
            ));
        } else {
            LOG.info(() -> String.format(
                    "New node registered: id=%s, host=%s, ip=%s, os=%s, cpus=%d, maxTasks=%d, epoch=%d",
                    assignedId,
                    normalizedInfo.hostname(),
                    normalizedInfo.ipAddress(),
                    normalizedInfo.osName(),
                    normalizedInfo.cpuCores(),
                    normalizedInfo.maxConcurrentTasks(),
                    assignedEpoch
            ));
        }

        notifyListeners(listener -> listener.onNodeRegistered(entry, isReconnect));
        return RegistrationOutcome.accepted(entry, assignedEpoch);
    }

    public boolean recordHeartbeat(HeartbeatMessage message) {
        if (message.nodeId() == null) {
            return false;
        }
        NodeEntry entry = nodesById.get(message.nodeId());
        if (entry == null) {
            LOG.warning(() -> "Received heartbeat from unknown nodeId=" + message.nodeId());
            return false;
        }
        NodeEntry.HeartbeatUpdateResult result = entry.onHeartbeat(
                message.sessionEpoch(),
                message.runningTaskIds(),
                message.freeSlots(),
                message.systemCpuLoad(),
                message.freeMemoryBytes(),
                System.currentTimeMillis()
        );
        if (result == NodeEntry.HeartbeatUpdateResult.STALE_EPOCH) {
            LOG.warning(() -> String.format(
                    "Ignored stale heartbeat from nodeId=%s (msgEpoch=%d, currentEpoch=%d)",
                    message.nodeId(),
                    message.sessionEpoch(),
                    entry.sessionEpoch()
            ));
            return false;
        }
        if (result == NodeEntry.HeartbeatUpdateResult.RECOVERED_TO_ACTIVE) {
            LOG.info(() -> "Node recovered from SUSPECTED to ACTIVE: nodeId=" + message.nodeId());
            notifyListeners(listener -> listener.onNodeRecovered(entry));
        } else {
            LOG.fine(() -> String.format(
                    "Heartbeat from nodeId=%s (epoch=%d, runningTasks=%d, freeSlots=%d, cpu=%.1f%%)",
                    message.nodeId(),
                    message.sessionEpoch(),
                    message.runningTaskIds().size(),
                    message.freeSlots(),
                    message.systemCpuLoad()
            ));
        }
        return true;
    }

    public void markNodeSuspected(NodeEntry entry, long nowMs, long suspectedTimeoutMs) {
        if (entry.markSuspectedIfActive(nowMs, suspectedTimeoutMs)) {
            long silenceMs = nowMs - entry.lastHeartbeatEpochMs();
            LOG.warning(() -> String.format(
                    "Node marked SUSPECTED (no heartbeat for %d ms): id=%s, epoch=%d",
                    silenceMs,
                    entry.nodeId(),
                    entry.sessionEpoch()
            ));
            notifyListeners(listener -> listener.onNodeSuspected(entry, silenceMs));
        }
    }

    public void markNodeOfflineOnTimeout(NodeEntry entry, long nowMs, long offlineTimeoutMs) {
        long silenceMs = nowMs - entry.lastHeartbeatEpochMs();
        NodeEntry.OfflineTransition transition = entry.markOfflineIfTimedOut(nowMs, offlineTimeoutMs);
        if (transition.transitioned()) {
            if (transition.detachedSession() != null) {
                transition.detachedSession().closeQuietly();
            }
            String reason = "Heartbeat timeout (" + silenceMs + " ms without heartbeat)";
            LOG.warning(() -> String.format(
                    "Node marked OFFLINE (%s): id=%s, epoch=%d",
                    reason,
                    entry.nodeId(),
                    entry.sessionEpoch()
            ));
            notifyListeners(listener -> listener.onNodeOffline(entry, reason));
        }
    }

    public void onSessionClosed(ClientSession session, boolean graceful, String details) {
        String nodeId = session.nodeId();
        if (nodeId == null) {
            return;
        }
        NodeEntry entry = nodesById.get(nodeId);
        if (entry == null) {
            return;
        }
        if (entry.onSessionClosed(session, graceful)) {
            if (graceful) {
                LOG.info(() -> String.format(
                        "Node disconnected gracefully: id=%s, epoch=%d, reason=%s",
                        nodeId,
                        session.sessionEpoch(),
                        details
                ));
                notifyListeners(listener -> listener.onNodeDisconnected(entry, details));
            } else {
                LOG.warning(() -> String.format(
                        "Node connection lost (marked OFFLINE): id=%s, epoch=%d, cause=%s",
                        nodeId,
                        session.sessionEpoch(),
                        details
                ));
                notifyListeners(listener -> listener.onNodeOffline(entry, details));
            }
        }
    }

    public Optional<NodeEntry> findById(String nodeId) {
        return Optional.ofNullable(nodesById.get(nodeId));
    }

    public List<NodeEntry> listAll() {
        List<NodeEntry> list = new ArrayList<>(nodesById.values());
        list.sort(Comparator.comparing(NodeEntry::nodeId));
        return list;
    }

    private void notifyListeners(java.util.function.Consumer<NodeEventListener> action) {
        for (NodeEventListener listener : listeners) {
            try {
                action.accept(listener);
            } catch (Exception ex) {
                LOG.log(Level.WARNING, "Unhandled exception in NodeEventListener", ex);
            }
        }
    }

    private String nextGeneratedNodeId() {
        while (true) {
            String candidate = "node-" + generatedIdCounter.incrementAndGet();
            if (!nodesById.containsKey(candidate)) {
                return candidate;
            }
        }
    }

    private static String resolveEffectiveIp(String reportedIp, String socketRemoteIp) {
        if (reportedIp == null || reportedIp.isBlank()
                || "0.0.0.0".equals(reportedIp)
                || "127.0.0.1".equals(reportedIp)) {
            if (socketRemoteIp != null && !socketRemoteIp.isBlank() && !"unknown".equals(socketRemoteIp)) {
                return socketRemoteIp;
            }
        }
        return reportedIp;
    }

    public record RegistrationOutcome(
            boolean accepted,
            NodeEntry entry,
            long assignedEpoch,
            String errorCode,
            String errorDetails
    ) {
        public static RegistrationOutcome accepted(NodeEntry entry, long assignedEpoch) {
            return new RegistrationOutcome(true, entry, assignedEpoch, null, null);
        }

        public static RegistrationOutcome rejected(String errorCode, String errorDetails) {
            return new RegistrationOutcome(false, null, 0L, errorCode, errorDetails);
        }
    }
}

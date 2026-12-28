package core.launcher.server.registry;

import core.launcher.common.model.NodeInfo;
import core.launcher.common.model.NodeStatus;
import core.launcher.common.protocol.Message;
import core.launcher.server.net.ClientSession;

import java.util.List;
import java.util.function.LongConsumer;

/**
 * Thread-safe server-side representation of a registered execution node (agent).
 * Tracks the node's Generation Clock (sessionEpoch), availability status, active TCP session,
 * and latest load metrics reported via heartbeats.
 */
public final class NodeEntry {

    public enum HeartbeatUpdateResult {
        UPDATED,
        RECOVERED_TO_ACTIVE,
        STALE_EPOCH
    }

    private final String nodeId;
    private NodeInfo nodeInfo;
    private long sessionEpoch;
    private NodeStatus status;
    private long registeredAtEpochMs;
    private long lastHeartbeatEpochMs;
    private int freeSlots;
    private List<String> runningTaskIds;
    private double systemCpuLoad;
    private long freeMemoryBytes;
    private ClientSession activeSession;

    public NodeEntry(String nodeId, NodeInfo nodeInfo, ClientSession session, long nowMs) {
        this.nodeId = nodeId;
        this.nodeInfo = nodeInfo.withNodeId(nodeId);
        this.sessionEpoch = 1L;
        this.status = NodeStatus.ACTIVE;
        this.registeredAtEpochMs = nowMs;
        this.lastHeartbeatEpochMs = nowMs;
        this.freeSlots = nodeInfo.maxConcurrentTasks();
        this.runningTaskIds = List.of();
        this.systemCpuLoad = -1.0;
        this.freeMemoryBytes = 0L;
        this.activeSession = session;
    }

    /**
     * Updates this node entry for a newly re-registered session, increments sessionEpoch,
     * invokes {@code onBeforeActivate} with the new epoch before exposing the session as ACTIVE
     * (so RegisterAckMessage is enqueued strictly ahead of any subsequent RunTaskMessage),
     * and returns the previous session (if any) so the caller can close it outside lock scope.
     */
    public synchronized ClientSession onReRegistered(
            NodeInfo updatedInfo,
            ClientSession newSession,
            long nowMs,
            LongConsumer onBeforeActivate
    ) {
        ClientSession previousSession = this.activeSession;
        this.sessionEpoch++;
        if (onBeforeActivate != null) {
            onBeforeActivate.accept(this.sessionEpoch);
        }
        this.activeSession = newSession;
        this.nodeInfo = updatedInfo.withNodeId(nodeId);
        this.status = NodeStatus.ACTIVE;
        this.registeredAtEpochMs = nowMs;
        this.lastHeartbeatEpochMs = nowMs;
        this.freeSlots = updatedInfo.maxConcurrentTasks();
        this.runningTaskIds = List.of();
        return (previousSession != newSession) ? previousSession : null;
    }

    public synchronized HeartbeatUpdateResult onHeartbeat(
            long messageEpoch,
            List<String> runningTasks,
            int reportedFreeSlots,
            double cpuLoad,
            long freeMemBytes,
            long nowMs
    ) {
        if (messageEpoch != this.sessionEpoch) {
            return HeartbeatUpdateResult.STALE_EPOCH;
        }
        this.lastHeartbeatEpochMs = nowMs;
        this.runningTaskIds = (runningTasks == null) ? List.of() : List.copyOf(runningTasks);
        this.freeSlots = Math.max(0, reportedFreeSlots);
        this.systemCpuLoad = cpuLoad;
        this.freeMemoryBytes = freeMemBytes;
        if (this.status == NodeStatus.SUSPECTED) {
            this.status = NodeStatus.ACTIVE;
            return HeartbeatUpdateResult.RECOVERED_TO_ACTIVE;
        }
        return HeartbeatUpdateResult.UPDATED;
    }

    public synchronized boolean onSessionClosed(ClientSession closedSession, boolean graceful) {
        if (this.activeSession != closedSession) {
            return false;
        }
        this.activeSession = null;
        this.runningTaskIds = List.of();
        this.freeSlots = 0;
        this.status = graceful ? NodeStatus.DISCONNECTED : NodeStatus.OFFLINE;
        return true;
    }

    public synchronized boolean markSuspectedIfActive(long nowMs, long suspectedTimeoutMs) {
        if (this.status == NodeStatus.ACTIVE && (nowMs - this.lastHeartbeatEpochMs) > suspectedTimeoutMs) {
            this.status = NodeStatus.SUSPECTED;
            return true;
        }
        return false;
    }

    /**
     * Marks an ACTIVE or SUSPECTED node as OFFLINE if heartbeat silence exceeds offlineTimeoutMs,
     * detaching and returning the hung ClientSession so the caller can close it outside lock scope.
     */
    public synchronized OfflineTransition markOfflineIfTimedOut(long nowMs, long offlineTimeoutMs) {
        if ((this.status == NodeStatus.ACTIVE || this.status == NodeStatus.SUSPECTED)
                && (nowMs - this.lastHeartbeatEpochMs) > offlineTimeoutMs) {
            this.status = NodeStatus.OFFLINE;
            ClientSession sessionToClose = this.activeSession;
            this.activeSession = null;
            this.runningTaskIds = List.of();
            this.freeSlots = 0;
            return new OfflineTransition(true, sessionToClose);
        }
        return new OfflineTransition(false, null);
    }

    public synchronized boolean send(Message message) {
        if (activeSession == null || !activeSession.isOpen()) {
            return false;
        }
        return activeSession.send(message);
    }

    public synchronized int pendingOutboundCount() {
        if (activeSession == null || !activeSession.isOpen()) {
            return 0;
        }
        return activeSession.pendingOutboundCount();
    }

    public String nodeId() {
        return nodeId;
    }

    public synchronized NodeInfo nodeInfo() {
        return nodeInfo;
    }

    public synchronized long sessionEpoch() {
        return sessionEpoch;
    }

    public synchronized NodeStatus status() {
        return status;
    }

    public synchronized long registeredAtEpochMs() {
        return registeredAtEpochMs;
    }

    public synchronized long lastHeartbeatEpochMs() {
        return lastHeartbeatEpochMs;
    }

    public synchronized int freeSlots() {
        return freeSlots;
    }

    public synchronized List<String> runningTaskIds() {
        return runningTaskIds;
    }

    public synchronized double systemCpuLoad() {
        return systemCpuLoad;
    }

    public synchronized long freeMemoryBytes() {
        return freeMemoryBytes;
    }

    public record OfflineTransition(boolean transitioned, ClientSession detachedSession) {
    }
}

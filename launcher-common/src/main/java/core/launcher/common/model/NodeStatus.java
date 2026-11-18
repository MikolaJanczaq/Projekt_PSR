package core.launcher.common.model;

/**
 * Lifecycle state of an execution node (agent) as tracked by the coordinator server.
 */
public enum NodeStatus {
    ACTIVE,
    SUSPECTED,
    OFFLINE,
    DISCONNECTED
}

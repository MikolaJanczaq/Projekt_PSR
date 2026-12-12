package core.launcher.server.registry;

/**
 * Listener interface for execution node availability and lifecycle transitions on the server.
 * Used by components such as TaskManager (to mark tasks LOST when a node goes OFFLINE)
 * and OperatorConsole (to display real-time cluster events).
 */
public interface NodeEventListener {

    default void onNodeRegistered(NodeEntry entry, boolean isReconnect) {
    }

    default void onNodeSuspected(NodeEntry entry, long silenceDurationMs) {
    }

    default void onNodeRecovered(NodeEntry entry) {
    }

    default void onNodeOffline(NodeEntry entry, String reason) {
    }

    default void onNodeDisconnected(NodeEntry entry, String reason) {
    }
}

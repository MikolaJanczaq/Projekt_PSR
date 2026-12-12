package core.launcher.agent.net;

/**
 * Listener notified about agent registration and disconnection lifecycle events
 * managed by {@link ServerConnectionManager}.
 */
public interface AgentSessionListener {

    default void onRegistered(String nodeId, long sessionEpoch, long heartbeatIntervalMs) {
    }

    default void onDisconnected() {
    }
}

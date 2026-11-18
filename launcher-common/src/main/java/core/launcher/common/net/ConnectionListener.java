package core.launcher.common.net;

import core.launcher.common.protocol.Message;

/**
 * Callback interface for receiving incoming protocol messages and connection lifecycle events
 * from a {@link TcpConnection}.
 */
public interface ConnectionListener {

    void onMessage(TcpConnection connection, Message message);

    void onDisconnected(TcpConnection connection, Throwable cause);
}

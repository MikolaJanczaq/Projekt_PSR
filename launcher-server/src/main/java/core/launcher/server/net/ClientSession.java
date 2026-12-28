package core.launcher.server.net;

import core.launcher.common.net.ConnectionListener;
import core.launcher.common.net.TcpConnection;
import core.launcher.common.protocol.DisconnectMessage;
import core.launcher.common.protocol.ErrorMessage;
import core.launcher.common.protocol.HeartbeatAckMessage;
import core.launcher.common.protocol.HeartbeatMessage;
import core.launcher.common.protocol.Message;
import core.launcher.common.protocol.RegisterAckMessage;
import core.launcher.common.protocol.RegisterMessage;
import core.launcher.common.util.AppLogger;
import core.launcher.common.util.LamportClock;
import core.launcher.server.ServerConfig;
import core.launcher.server.registry.NodeRegistry;

import java.io.Closeable;
import java.io.IOException;
import java.net.Socket;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.logging.Logger;

/**
 * Server-side session handler for a single connected execution node (agent).
 * Processes incoming registration, heartbeat, disconnect, and task lifecycle messages.
 */
public final class ClientSession implements ConnectionListener, Closeable {

    private static final Logger LOG = AppLogger.getLogger(ClientSession.class);

    private final TcpConnection connection;
    private final ServerConfig config;
    private final NodeRegistry nodeRegistry;
    private final LamportClock logicalClock;
    private final BiConsumer<ClientSession, Message> taskMessageHandler;
    private final Consumer<ClientSession> onClosedCallback;
    private final AtomicBoolean gracefulDisconnect = new AtomicBoolean(false);

    private volatile String nodeId;
    private volatile long sessionEpoch;
    private volatile String disconnectReason = "Connection closed";

    public ClientSession(
            Socket socket,
            ServerConfig config,
            NodeRegistry nodeRegistry,
            LamportClock logicalClock,
            BiConsumer<ClientSession, Message> taskMessageHandler,
            Consumer<ClientSession> onClosedCallback
    ) throws IOException {
        this.config = config;
        this.nodeRegistry = nodeRegistry;
        this.logicalClock = logicalClock;
        this.taskMessageHandler = taskMessageHandler;
        this.onClosedCallback = onClosedCallback;
        this.connection = new TcpConnection(socket, this);
    }

    public void start() {
        connection.start("server-session");
    }

    public void bindNode(String assignedNodeId, long assignedEpoch) {
        this.nodeId = assignedNodeId;
        this.sessionEpoch = assignedEpoch;
    }

    public boolean send(Message message) {
        return connection.send(message);
    }

    public int pendingOutboundCount() {
        return connection.pendingOutboundCount();
    }

    public void sendDisconnectAndClose(String reason) {
        gracefulDisconnect.set(true);
        this.disconnectReason = reason;
        if (connection.isOpen()) {
            try {
                DisconnectMessage msg = DisconnectMessage.create(
                        nodeId,
                        sessionEpoch,
                        reason,
                        logicalClock.tick()
                );
                connection.sendNow(msg);
            } catch (IOException ignored) {
            }
        }
        closeQuietly();
    }

    public boolean isOpen() {
        return connection.isOpen();
    }

    public String remoteIp() {
        return connection.remoteIp();
    }

    public String remoteAddress() {
        return connection.remoteAddressString();
    }

    public String nodeId() {
        return nodeId;
    }

    public long sessionEpoch() {
        return sessionEpoch;
    }

    @Override
    public void onMessage(TcpConnection conn, Message message) {
        logicalClock.onReceive(message.logicalClock());

        switch (message) {
            case RegisterMessage registerMsg -> handleRegister(registerMsg);
            case HeartbeatMessage heartbeatMsg -> handleHeartbeat(heartbeatMsg);
            case DisconnectMessage disconnectMsg -> handleDisconnect(disconnectMsg);
            case ErrorMessage errorMsg -> LOG.warning(() -> String.format(
                    "Received ErrorMessage from node=%s (%s): [%s] %s",
                    nodeId != null ? nodeId : remoteAddress(),
                    remoteAddress(),
                    errorMsg.errorCode(),
                    errorMsg.details()
            ));
            default -> {
                if (nodeId == null) {
                    LOG.warning(() -> "Rejected message " + message.getClass().getSimpleName()
                            + " from unregistered session " + remoteAddress());
                    sendErrorAndClose("NOT_REGISTERED", "Session must register before sending other messages", message);
                    return;
                }
                if (message.sessionEpoch() != this.sessionEpoch) {
                    LOG.warning(() -> String.format(
                            "Ignored message %s with stale epoch=%d (active epoch=%d) from node=%s",
                            message.getClass().getSimpleName(),
                            message.sessionEpoch(),
                            this.sessionEpoch,
                            nodeId
                    ));
                    return;
                }
                if (taskMessageHandler != null) {
                    taskMessageHandler.accept(this, message);
                } else {
                    LOG.fine(() -> "Received task protocol message without handler: "
                            + message.getClass().getSimpleName() + " from node=" + nodeId);
                }
            }
        }
    }

    private void handleRegister(RegisterMessage registerMsg) {
        NodeRegistry.RegistrationOutcome outcome = nodeRegistry.register(
                registerMsg,
                this,
                (assignedNodeId, assignedEpoch) -> {
                    RegisterAckMessage ack = RegisterAckMessage.create(
                            assignedNodeId,
                            assignedEpoch,
                            config.heartbeatIntervalMs(),
                            logicalClock.tick()
                    );
                    connection.send(ack);
                }
        );
        if (!outcome.accepted()) {
            sendErrorAndClose(outcome.errorCode(), outcome.errorDetails(), registerMsg);
        }
    }

    private void handleHeartbeat(HeartbeatMessage heartbeatMsg) {
        if (nodeId == null) {
            sendErrorAndClose("NOT_REGISTERED", "Heartbeat received before registration", heartbeatMsg);
            return;
        }
        if (nodeRegistry.recordHeartbeat(heartbeatMsg)) {
            HeartbeatAckMessage ack = HeartbeatAckMessage.create(
                    nodeId,
                    sessionEpoch,
                    logicalClock.tick()
            );
            connection.send(ack);
        }
    }

    private void handleDisconnect(DisconnectMessage disconnectMsg) {
        gracefulDisconnect.set(true);
        this.disconnectReason = disconnectMsg.reason() != null ? disconnectMsg.reason() : "Agent requested disconnect";
        closeQuietly();
    }

    private void sendErrorAndClose(String errorCode, String details, Message relatedMessage) {
        try {
            ErrorMessage err = ErrorMessage.create(
                    nodeId,
                    sessionEpoch,
                    errorCode,
                    details,
                    relatedMessage != null ? relatedMessage.messageId() : null,
                    logicalClock.tick()
            );
            connection.sendNow(err);
        } catch (IOException ignored) {
        } finally {
            closeQuietly();
        }
    }

    @Override
    public void onDisconnected(TcpConnection conn, Throwable cause) {
        try {
            boolean graceful = gracefulDisconnect.get();
            String details = graceful
                    ? disconnectReason
                    : (cause != null ? cause.getClass().getSimpleName() + ": " + cause.getMessage() : "EOF");
            nodeRegistry.onSessionClosed(this, graceful, details);
        } finally {
            if (onClosedCallback != null) {
                onClosedCallback.accept(this);
            }
        }
    }

    public void closeQuietly() {
        connection.close();
    }

    @Override
    public void close() {
        closeQuietly();
    }
}

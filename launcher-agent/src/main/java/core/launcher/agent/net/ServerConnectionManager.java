package core.launcher.agent.net;

import core.launcher.agent.AgentConfig;
import core.launcher.common.model.NodeInfo;
import core.launcher.common.net.ConnectionListener;
import core.launcher.common.net.TcpConnection;
import core.launcher.common.protocol.CancelTaskMessage;
import core.launcher.common.protocol.DisconnectMessage;
import core.launcher.common.protocol.ErrorMessage;
import core.launcher.common.protocol.FileCheckMessage;
import core.launcher.common.protocol.FileTransferChunkMessage;
import core.launcher.common.protocol.FileTransferCompleteMessage;
import core.launcher.common.protocol.FileTransferStartMessage;
import core.launcher.common.protocol.HeartbeatAckMessage;
import core.launcher.common.protocol.Message;
import core.launcher.common.protocol.RegisterAckMessage;
import core.launcher.common.protocol.RegisterMessage;
import core.launcher.common.protocol.RunTaskMessage;
import core.launcher.common.protocol.TaskResultAckMessage;
import core.launcher.common.util.AppLogger;
import core.launcher.common.util.LamportClock;

import java.io.Closeable;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Manages the persistent TCP connection from an agent to the coordinator server.
 * Handles initial registration, session epoch tracking, session lifecycle notifications,
 * task command dispatching, and automatic reconnection with exponential backoff.
 */
public final class ServerConnectionManager implements ConnectionListener, Closeable {

    private static final Logger LOG = AppLogger.getLogger(ServerConnectionManager.class);
    private static final int CONNECT_TIMEOUT_MS = 5000;

    private final AgentConfig config;
    private final SystemInfoCollector systemInfoCollector;
    private final LamportClock logicalClock;
    private final List<AgentSessionListener> sessionListeners = new CopyOnWriteArrayList<>();
    private final AtomicBoolean running = new AtomicBoolean(false);
    private final AtomicBoolean registered = new AtomicBoolean(false);

    private volatile Consumer<Message> taskMessageHandler;
    private volatile Consumer<Message> fileMessageHandler;
    private volatile TcpConnection activeConnection;
    private volatile CountDownLatch disconnectLatch;
    private volatile String assignedNodeId = "";
    private volatile long sessionEpoch = 0L;
    private volatile long heartbeatIntervalMs = 3000L;
    private Thread supervisorThread;

    public ServerConnectionManager(
            AgentConfig config,
            SystemInfoCollector systemInfoCollector,
            LamportClock logicalClock
    ) {
        this.config = config;
        this.systemInfoCollector = systemInfoCollector;
        this.logicalClock = logicalClock;
        this.assignedNodeId = systemInfoCollector.currentNodeId();
    }

    public void setTaskMessageHandler(Consumer<Message> handler) {
        this.taskMessageHandler = handler;
    }

    public void setFileMessageHandler(Consumer<Message> handler) {
        this.fileMessageHandler = handler;
    }

    public void addSessionListener(AgentSessionListener listener) {
        sessionListeners.add(Objects.requireNonNull(listener, "listener must not be null"));
    }

    public void removeSessionListener(AgentSessionListener listener) {
        sessionListeners.remove(listener);
    }

    public void start() {
        if (!running.compareAndSet(false, true)) {
            return;
        }
        this.supervisorThread = new Thread(this::runConnectionSupervisorLoop, "agent-conn-supervisor");
        this.supervisorThread.setDaemon(false);
        this.supervisorThread.start();
    }

    public boolean send(Message message) {
        TcpConnection conn = this.activeConnection;
        if (conn == null || !conn.isOpen()) {
            return false;
        }
        return conn.send(message);
    }

    public boolean isRegistered() {
        TcpConnection conn = this.activeConnection;
        return registered.get() && conn != null && conn.isOpen();
    }

    public String assignedNodeId() {
        return assignedNodeId;
    }

    public long sessionEpoch() {
        return sessionEpoch;
    }

    public long heartbeatIntervalMs() {
        return heartbeatIntervalMs;
    }

    private void runConnectionSupervisorLoop() {
        long currentBackoffMs = config.reconnectInitialDelayMs();

        while (running.get()) {
            CountDownLatch sessionLatch = new CountDownLatch(1);
            this.disconnectLatch = sessionLatch;
            this.registered.set(false);

            try {
                LOG.info(() -> String.format(
                        "Connecting to server %s:%d...",
                        config.serverHost(),
                        config.serverPort()
                ));

                Socket socket = new Socket();
                socket.connect(new InetSocketAddress(config.serverHost(), config.serverPort()), CONNECT_TIMEOUT_MS);

                TcpConnection conn = new TcpConnection(socket, this);
                this.activeConnection = conn;
                conn.start("agent");

                NodeInfo nodeInfo = systemInfoCollector.collectNodeInfo();
                RegisterMessage registerMsg = RegisterMessage.create(
                        nodeInfo,
                        config.authToken(),
                        logicalClock.tick()
                );
                conn.send(registerMsg);

                // Reset backoff once TCP connection succeeds
                currentBackoffMs = config.reconnectInitialDelayMs();

                // Block supervisor thread until this TCP connection disconnects
                sessionLatch.await();

            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                break;
            } catch (Exception connectEx) {
                if (running.get()) {
                    LOG.warning(() -> String.format(
                            "Could not connect to server %s:%d (%s)",
                            config.serverHost(),
                            config.serverPort(),
                            connectEx.getMessage()
                    ));
                }
            } finally {
                this.registered.set(false);
                TcpConnection conn = this.activeConnection;
                this.activeConnection = null;
                if (conn != null) {
                    conn.close();
                }
            }

            if (!running.get()) {
                break;
            }

            long sleepMs = currentBackoffMs;
            LOG.info(() -> String.format("Reconnecting to server in %d ms...", sleepMs));
            try {
                TimeUnit.MILLISECONDS.sleep(sleepMs);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                break;
            }
            currentBackoffMs = Math.min(config.reconnectMaxDelayMs(), currentBackoffMs * 2L);
        }
    }

    @Override
    public void onMessage(TcpConnection connection, Message message) {
        logicalClock.onReceive(message.logicalClock());

        switch (message) {
            case RegisterAckMessage ack -> handleRegisterAck(ack);
            case HeartbeatAckMessage hbAck -> LOG.fine(() -> "Received HeartbeatAck (epoch=" + hbAck.sessionEpoch() + ")");
            case RunTaskMessage runTask -> dispatchTaskMessage(runTask);
            case CancelTaskMessage cancelTask -> dispatchTaskMessage(cancelTask);
            case TaskResultAckMessage resultAck -> dispatchTaskMessage(resultAck);
            case FileCheckMessage fileCheck -> dispatchFileMessage(fileCheck);
            case FileTransferStartMessage fileStart -> dispatchFileMessage(fileStart);
            case FileTransferChunkMessage fileChunk -> dispatchFileMessage(fileChunk);
            case FileTransferCompleteMessage fileComplete -> dispatchFileMessage(fileComplete);
            case DisconnectMessage disc -> {
                LOG.info(() -> "Server requested disconnect: " + disc.reason());
                connection.close();
            }
            case ErrorMessage err -> {
                LOG.severe(() -> String.format("Server reported protocol error [%s]: %s", err.errorCode(), err.details()));
                if ("AUTH_FAILED".equals(err.errorCode())) {
                    LOG.severe("Authentication failed - stopping agent reconnection attempts.");
                    running.set(false);
                }
                connection.close();
            }
            default -> LOG.fine(() -> "Received unhandled server message: " + message.getClass().getSimpleName());
        }
    }

    private void dispatchTaskMessage(Message message) {
        if (!registered.get()) {
            LOG.warning(() -> "Ignored " + message.getClass().getSimpleName() + " before registration completed");
            return;
        }
        if (message.sessionEpoch() != this.sessionEpoch) {
            LOG.warning(() -> String.format(
                    "Ignored %s with stale epoch=%d (active epoch=%d)",
                    message.getClass().getSimpleName(),
                    message.sessionEpoch(),
                    this.sessionEpoch
            ));
            return;
        }
        Consumer<Message> handler = this.taskMessageHandler;
        if (handler != null) {
            handler.accept(message);
        } else {
            LOG.warning(() -> "No taskMessageHandler configured for " + message.getClass().getSimpleName());
        }
    }

    private void dispatchFileMessage(Message message) {
        if (!registered.get()) {
            LOG.warning(() -> "Ignored " + message.getClass().getSimpleName() + " before registration completed");
            return;
        }
        if (message.sessionEpoch() != this.sessionEpoch) {
            LOG.warning(() -> String.format(
                    "Ignored %s with stale epoch=%d (active epoch=%d)",
                    message.getClass().getSimpleName(),
                    message.sessionEpoch(),
                    this.sessionEpoch
            ));
            return;
        }
        Consumer<Message> handler = this.fileMessageHandler;
        if (handler != null) {
            handler.accept(message);
        } else {
            LOG.warning(() -> "No fileMessageHandler configured for " + message.getClass().getSimpleName());
        }
    }

    private void handleRegisterAck(RegisterAckMessage ack) {
        this.assignedNodeId = ack.nodeId();
        this.sessionEpoch = ack.sessionEpoch();
        this.heartbeatIntervalMs = ack.heartbeatIntervalMs();
        this.registered.set(true);
        systemInfoCollector.updateAndPersistNodeId(ack.nodeId());

        LOG.info(() -> String.format(
                "Registered with server: nodeId=%s, sessionEpoch=%d, heartbeatInterval=%dms",
                assignedNodeId,
                sessionEpoch,
                heartbeatIntervalMs
        ));

        notifySessionListeners(listener ->
                listener.onRegistered(assignedNodeId, sessionEpoch, heartbeatIntervalMs));
    }

    @Override
    public void onDisconnected(TcpConnection connection, Throwable cause) {
        this.registered.set(false);
        if (running.get()) {
            if (cause != null) {
                LOG.log(Level.WARNING, "Lost connection to server: " + cause.getMessage());
            } else {
                LOG.info("Disconnected from server.");
            }
        }
        notifySessionListeners(AgentSessionListener::onDisconnected);
        CountDownLatch latch = this.disconnectLatch;
        if (latch != null) {
            latch.countDown();
        }
    }

    private void notifySessionListeners(Consumer<AgentSessionListener> action) {
        for (AgentSessionListener listener : sessionListeners) {
            try {
                action.accept(listener);
            } catch (Exception ex) {
                LOG.log(Level.WARNING, "Unhandled exception in AgentSessionListener", ex);
            }
        }
    }

    @Override
    public void close() {
        if (!running.compareAndSet(true, false)) {
            return;
        }
        TcpConnection conn = this.activeConnection;
        if (conn != null && conn.isOpen()) {
            try {
                DisconnectMessage disc = DisconnectMessage.create(
                        assignedNodeId,
                        sessionEpoch,
                        "Agent shutting down",
                        logicalClock.tick()
                );
                conn.sendNow(disc);
            } catch (IOException ignored) {
            }
            conn.close();
        }
        CountDownLatch latch = this.disconnectLatch;
        if (latch != null) {
            latch.countDown();
        }
        if (supervisorThread != null && Thread.currentThread() != supervisorThread) {
            supervisorThread.interrupt();
        }
    }
}

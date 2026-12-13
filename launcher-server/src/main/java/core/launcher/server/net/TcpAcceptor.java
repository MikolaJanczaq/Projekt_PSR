package core.launcher.server.net;

import core.launcher.common.protocol.Message;
import core.launcher.common.util.AppLogger;
import core.launcher.common.util.LamportClock;
import core.launcher.server.ServerConfig;
import core.launcher.server.registry.NodeRegistry;

import java.io.Closeable;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketException;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BiConsumer;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * TCP ServerSocket acceptor that listens for incoming agent connections and spawns
 * a {@link ClientSession} for each connected node.
 */
public final class TcpAcceptor implements Closeable {

    private static final Logger LOG = AppLogger.getLogger(TcpAcceptor.class);

    private final ServerConfig config;
    private final NodeRegistry nodeRegistry;
    private final LamportClock logicalClock;
    private final BiConsumer<ClientSession, Message> taskMessageHandler;
    private final Set<ClientSession> activeSessions = ConcurrentHashMap.newKeySet();
    private final AtomicBoolean running = new AtomicBoolean(false);

    private ServerSocket serverSocket;
    private Thread acceptorThread;

    public TcpAcceptor(
            ServerConfig config,
            NodeRegistry nodeRegistry,
            LamportClock logicalClock,
            BiConsumer<ClientSession, Message> taskMessageHandler
    ) {
        this.config = config;
        this.nodeRegistry = nodeRegistry;
        this.logicalClock = logicalClock;
        this.taskMessageHandler = taskMessageHandler;
    }

    public void start() throws IOException {
        if (!running.compareAndSet(false, true)) {
            return;
        }
        this.serverSocket = new ServerSocket();
        this.serverSocket.setReuseAddress(true);
        this.serverSocket.bind(new InetSocketAddress(config.bindHost(), config.port()));

        this.acceptorThread = new Thread(this::runAcceptLoop, "tcp-acceptor-" + config.port());
        this.acceptorThread.setDaemon(false);
        this.acceptorThread.start();

        LOG.info(() -> String.format("TCP Acceptor listening on %s:%d", config.bindHost(), config.port()));
    }

    private void runAcceptLoop() {
        while (running.get()) {
            try {
                Socket clientSocket = serverSocket.accept();
                LOG.fine(() -> "Accepted incoming TCP connection from " + clientSocket.getRemoteSocketAddress());
                try {
                    ClientSession session = new ClientSession(
                            clientSocket,
                            config,
                            nodeRegistry,
                            logicalClock,
                            taskMessageHandler,
                            activeSessions::remove
                    );
                    activeSessions.add(session);
                    session.start();
                } catch (IOException sessionEx) {
                    LOG.log(Level.WARNING, "Failed to initialize ClientSession for "
                            + clientSocket.getRemoteSocketAddress(), sessionEx);
                    try {
                        clientSocket.close();
                    } catch (IOException ignored) {
                    }
                }
            } catch (SocketException sockEx) {
                if (running.get()) {
                    LOG.log(Level.WARNING, "SocketException in TCP Acceptor loop", sockEx);
                }
            } catch (IOException ioEx) {
                if (running.get()) {
                    LOG.log(Level.SEVERE, "I/O error while accepting TCP connection", ioEx);
                }
            }
        }
    }

    public int activeSessionCount() {
        return activeSessions.size();
    }

    @Override
    public void close() {
        if (!running.compareAndSet(true, false)) {
            return;
        }
        LOG.info("Shutting down TCP Acceptor and closing active client sessions...");
        for (ClientSession session : activeSessions) {
            session.sendDisconnectAndClose("Server shutting down");
        }
        activeSessions.clear();
        if (serverSocket != null) {
            try {
                serverSocket.close();
            } catch (IOException ignored) {
            }
        }
    }
}

package core.launcher.common.net;

import core.launcher.common.protocol.Message;
import core.launcher.common.util.AppLogger;

import java.io.Closeable;
import java.io.EOFException;
import java.io.IOException;
import java.io.ObjectInputStream;
import java.io.ObjectOutputStream;
import java.net.Socket;
import java.net.SocketAddress;
import java.net.SocketException;
import java.util.Objects;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Full-duplex TCP transport channel wrapping a {@link Socket}.
 * Implements the Single Socket Channel and Request Pipeline patterns:
 * - ObjectOutputStream is created and flushed before ObjectInputStream to prevent header deadlocks.
 * - A dedicated reader thread continuously reads incoming {@link Message} objects.
 * - A dedicated writer thread serializes outbound messages from a {@link BlockingQueue}
 *   and periodically resets the ObjectOutputStream reference cache to prevent memory leaks.
 */
public final class TcpConnection implements Closeable {

    private static final Logger LOG = AppLogger.getLogger(TcpConnection.class);
    private static final int STREAM_RESET_INTERVAL = 100;

    private final Socket socket;
    private final ObjectOutputStream output;
    private final ObjectInputStream input;
    private final ConnectionListener listener;
    private final BlockingQueue<Message> outboundQueue = new LinkedBlockingQueue<>();
    private final Object writeLock = new Object();
    private final AtomicBoolean started = new AtomicBoolean(false);
    private final AtomicBoolean closed = new AtomicBoolean(false);

    private Thread readerThread;
    private Thread writerThread;
    private int messagesWrittenSinceReset = 0;

    public TcpConnection(Socket socket, ConnectionListener listener) throws IOException {
        this.socket = Objects.requireNonNull(socket, "socket must not be null");
        this.listener = Objects.requireNonNull(listener, "listener must not be null");
        this.socket.setTcpNoDelay(true);
        this.socket.setKeepAlive(true);

        // Always initialize and flush ObjectOutputStream BEFORE ObjectInputStream
        this.output = new ObjectOutputStream(socket.getOutputStream());
        this.output.flush();
        this.input = new ObjectInputStream(socket.getInputStream());
    }

    public void start(String namePrefix) {
        if (!started.compareAndSet(false, true)) {
            return;
        }
        String endpoint = remoteAddressString();
        this.writerThread = new Thread(this::runWriterLoop, namePrefix + "-writer-" + endpoint);
        this.writerThread.setDaemon(true);
        this.readerThread = new Thread(this::runReaderLoop, namePrefix + "-reader-" + endpoint);
        this.readerThread.setDaemon(true);

        this.writerThread.start();
        this.readerThread.start();
    }

    /**
     * Enqueues a message for asynchronous transmission by the writer thread.
     */
    public boolean send(Message message) {
        Objects.requireNonNull(message, "message must not be null");
        if (closed.get()) {
            return false;
        }
        return outboundQueue.offer(message);
    }

    /**
     * Synchronously writes and flushes a message onto the stream (used e.g. right before graceful close).
     */
    public void sendNow(Message message) throws IOException {
        Objects.requireNonNull(message, "message must not be null");
        if (closed.get()) {
            throw new SocketException("Connection is already closed");
        }
        writeToStream(message);
    }

    public boolean isOpen() {
        return !closed.get() && !socket.isClosed() && socket.isConnected();
    }

    public String remoteIp() {
        if (socket.getInetAddress() != null) {
            return socket.getInetAddress().getHostAddress();
        }
        return "unknown";
    }

    public SocketAddress remoteSocketAddress() {
        return socket.getRemoteSocketAddress();
    }

    public String remoteAddressString() {
        SocketAddress addr = socket.getRemoteSocketAddress();
        return addr != null ? addr.toString() : "unknown";
    }

    private void runReaderLoop() {
        Throwable failureCause = null;
        try {
            while (!closed.get()) {
                Object raw = input.readObject();
                if (raw instanceof Message msg) {
                    try {
                        listener.onMessage(this, msg);
                    } catch (Exception callbackEx) {
                        LOG.log(Level.WARNING, "Unhandled exception in message listener for " + msg.getClass().getSimpleName(), callbackEx);
                    }
                } else {
                    LOG.warning("Ignored unexpected non-Message object on TCP stream: "
                            + (raw == null ? "null" : raw.getClass().getName()));
                }
            }
        } catch (EOFException eof) {
            // Peer closed the stream cleanly
            failureCause = null;
        } catch (SocketException sockEx) {
            if (!closed.get()) {
                failureCause = sockEx;
            }
        } catch (Exception ex) {
            if (!closed.get()) {
                failureCause = ex;
            }
        } finally {
            closeInternal(failureCause);
        }
    }

    private void runWriterLoop() {
        try {
            while (!closed.get()) {
                Message msg = outboundQueue.take();
                writeToStream(msg);
            }
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
        } catch (Exception ex) {
            if (!closed.get()) {
                closeInternal(ex);
            }
        }
    }

    private void writeToStream(Message msg) throws IOException {
        synchronized (writeLock) {
            output.writeObject(msg);
            output.flush();
            messagesWrittenSinceReset++;
            if (messagesWrittenSinceReset >= STREAM_RESET_INTERVAL) {
                output.reset();
                messagesWrittenSinceReset = 0;
            }
        }
    }

    @Override
    public void close() {
        closeInternal(null);
    }

    private void closeInternal(Throwable cause) {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        outboundQueue.clear();
        try {
            socket.close();
        } catch (IOException ignored) {
        }
        if (writerThread != null && Thread.currentThread() != writerThread) {
            writerThread.interrupt();
        }
        if (readerThread != null && Thread.currentThread() != readerThread) {
            readerThread.interrupt();
        }
        try {
            listener.onDisconnected(this, cause);
        } catch (Exception callbackEx) {
            LOG.log(Level.WARNING, "Unhandled exception in onDisconnected callback", callbackEx);
        }
    }
}

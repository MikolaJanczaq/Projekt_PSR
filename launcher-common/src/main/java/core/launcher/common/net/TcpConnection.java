package core.launcher.common.net;

import core.launcher.common.protocol.CancelTaskMessage;
import core.launcher.common.protocol.DisconnectMessage;
import core.launcher.common.protocol.ErrorMessage;
import core.launcher.common.protocol.FileCheckMessage;
import core.launcher.common.protocol.FileCheckResponseMessage;
import core.launcher.common.protocol.FileTransferAckMessage;
import core.launcher.common.protocol.FileTransferChunkMessage;
import core.launcher.common.protocol.FileTransferCompleteMessage;
import core.launcher.common.protocol.FileTransferStartMessage;
import core.launcher.common.protocol.HeartbeatAckMessage;
import core.launcher.common.protocol.HeartbeatMessage;
import core.launcher.common.protocol.Message;
import core.launcher.common.protocol.RegisterAckMessage;
import core.launcher.common.protocol.RegisterMessage;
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
import java.util.concurrent.PriorityBlockingQueue;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Full-duplex TCP transport channel wrapping a {@link Socket}.
 * Implements the Single Socket Channel and Request Pipeline patterns:
 * - ObjectOutputStream is created and flushed before ObjectInputStream to prevent header deadlocks.
 * - A dedicated reader thread continuously reads incoming {@link Message} objects.
 * - A dedicated writer thread serializes outbound messages from a priority-aware FIFO queue
 *   so control frames (heartbeats, cancellations, acks) never starve behind bulk file chunks,
 *   and periodically resets the ObjectOutputStream reference cache to prevent memory leaks.
 */
public final class TcpConnection implements Closeable {

    private static final Logger LOG = AppLogger.getLogger(TcpConnection.class);
    private static final int STREAM_RESET_INTERVAL = 100;
    private static final int CHUNK_RESET_INTERVAL = 16;

    private record QueuedMessage(int priority, long sequence, Message message)
            implements Comparable<QueuedMessage> {
        @Override
        public int compareTo(QueuedMessage other) {
            int p = Integer.compare(this.priority, other.priority);
            return p != 0 ? p : Long.compare(this.sequence, other.sequence);
        }
    }

    private final Socket socket;
    private final ObjectOutputStream output;
    private final ObjectInputStream input;
    private final ConnectionListener listener;
    private final BlockingQueue<QueuedMessage> outboundQueue = new PriorityBlockingQueue<>();
    private final AtomicLong outboundSequence = new AtomicLong(0);
    private final Object writeLock = new Object();
    private final AtomicBoolean started = new AtomicBoolean(false);
    private final AtomicBoolean closed = new AtomicBoolean(false);

    private Thread readerThread;
    private Thread writerThread;
    private int messagesWrittenSinceReset = 0;
    private int chunksWrittenSinceReset = 0;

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
        int priority = priorityOf(message);
        long seq = outboundSequence.incrementAndGet();
        return outboundQueue.offer(new QueuedMessage(priority, seq, message));
    }

    /**
     * Returns the current number of messages waiting in the outbound queue (useful for upload backpressure).
     */
    public int pendingOutboundCount() {
        return outboundQueue.size();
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
                QueuedMessage queued = outboundQueue.take();
                writeToStream(queued.message());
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
            if (msg instanceof FileTransferChunkMessage) {
                chunksWrittenSinceReset++;
            }
            if (messagesWrittenSinceReset >= STREAM_RESET_INTERVAL
                    || chunksWrittenSinceReset >= CHUNK_RESET_INTERVAL) {
                output.reset();
                messagesWrittenSinceReset = 0;
                chunksWrittenSinceReset = 0;
            }
        }
    }

    private static int priorityOf(Message msg) {
        if (msg instanceof RegisterMessage
                || msg instanceof RegisterAckMessage
                || msg instanceof HeartbeatMessage
                || msg instanceof HeartbeatAckMessage
                || msg instanceof CancelTaskMessage
                || msg instanceof DisconnectMessage
                || msg instanceof ErrorMessage
                || msg instanceof FileCheckMessage
                || msg instanceof FileCheckResponseMessage
                || msg instanceof FileTransferAckMessage) {
            return 0;
        }
        if (msg instanceof FileTransferStartMessage
                || msg instanceof FileTransferChunkMessage
                || msg instanceof FileTransferCompleteMessage) {
            return 2;
        }
        return 1;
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

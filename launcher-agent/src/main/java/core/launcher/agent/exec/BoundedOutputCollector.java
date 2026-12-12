package core.launcher.agent.exec;

import core.launcher.common.model.OutputStreamType;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.Charset;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Concurrently drains stdout and stderr of a child OS process using two dedicated threads
 * to prevent OS pipe buffer deadlocks. Enforces a strict total byte limit while continuing
 * to drain excess output so the child process never blocks on write.
 */
public final class BoundedOutputCollector {

    private static final int READ_BUFFER_SIZE = 4096;
    private static final long STREAM_JOIN_TIMEOUT_MS = 2000L;

    private final Charset charset;
    private final AtomicInteger remainingBytes;
    private final AtomicBoolean truncated = new AtomicBoolean(false);
    private final ByteArrayOutputStream stdoutBuffer = new ByteArrayOutputStream();
    private final ByteArrayOutputStream stderrBuffer = new ByteArrayOutputStream();
    private final OutputChunkListener chunkListener;

    private Thread stdoutThread;
    private Thread stderrThread;

    @FunctionalInterface
    public interface OutputChunkListener {
        void onChunk(OutputStreamType streamType, String chunk);
    }

    public BoundedOutputCollector(int maxTotalBytes, Charset charset) {
        this(maxTotalBytes, charset, null);
    }

    public BoundedOutputCollector(int maxTotalBytes, Charset charset, OutputChunkListener chunkListener) {
        this.remainingBytes = new AtomicInteger(Math.max(1024, maxTotalBytes));
        this.charset = charset != null ? charset : Charset.defaultCharset();
        this.chunkListener = chunkListener;
    }

    public void start(String taskId, InputStream stdoutStream, InputStream stderrStream) {
        this.stdoutThread = new Thread(
                () -> drainStream(stdoutStream, stdoutBuffer, OutputStreamType.STDOUT),
                "task-stdout-" + taskId
        );
        this.stdoutThread.setDaemon(true);

        this.stderrThread = new Thread(
                () -> drainStream(stderrStream, stderrBuffer, OutputStreamType.STDERR),
                "task-stderr-" + taskId
        );
        this.stderrThread.setDaemon(true);

        this.stdoutThread.start();
        this.stderrThread.start();
    }

    public void awaitCompletion() {
        joinQuietly(stdoutThread);
        joinQuietly(stderrThread);
    }

    public String stdout() {
        synchronized (stdoutBuffer) {
            return stdoutBuffer.toString(charset);
        }
    }

    public String stderr() {
        synchronized (stderrBuffer) {
            return stderrBuffer.toString(charset);
        }
    }

    public boolean isTruncated() {
        return truncated.get();
    }

    private void drainStream(InputStream input, ByteArrayOutputStream target, OutputStreamType streamType) {
        byte[] buffer = new byte[READ_BUFFER_SIZE];
        try (InputStream in = input) {
            int bytesRead;
            while ((bytesRead = in.read(buffer)) != -1) {
                int toStore = reserveBytes(bytesRead);
                if (toStore > 0) {
                    synchronized (target) {
                        target.write(buffer, 0, toStore);
                    }
                    if (chunkListener != null) {
                        String textChunk = new String(buffer, 0, toStore, charset);
                        try {
                            chunkListener.onChunk(streamType, textChunk);
                        } catch (Exception ignored) {
                        }
                    }
                }
                if (toStore < bytesRead) {
                    truncated.set(true);
                }
            }
        } catch (IOException ignored) {
            // Stream closed (e.g. process terminated forcibly)
        }
    }

    private int reserveBytes(int requested) {
        while (true) {
            int available = remainingBytes.get();
            if (available <= 0) {
                return 0;
            }
            int granted = Math.min(available, requested);
            if (remainingBytes.compareAndSet(available, available - granted)) {
                return granted;
            }
        }
    }

    private static void joinQuietly(Thread thread) {
        if (thread == null) {
            return;
        }
        try {
            thread.join(STREAM_JOIN_TIMEOUT_MS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}

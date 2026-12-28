package core.launcher.server.files;

import core.launcher.common.model.FileReference;
import core.launcher.common.model.NodeStatus;
import core.launcher.common.protocol.FileCheckMessage;
import core.launcher.common.protocol.FileCheckResponseMessage;
import core.launcher.common.protocol.FileTransferAckMessage;
import core.launcher.common.protocol.FileTransferChunkMessage;
import core.launcher.common.protocol.FileTransferCompleteMessage;
import core.launcher.common.protocol.FileTransferStartMessage;
import core.launcher.common.protocol.Message;
import core.launcher.common.util.AppLogger;
import core.launcher.common.util.FileHashing;
import core.launcher.common.util.LamportClock;
import core.launcher.server.ServerConfig;
import core.launcher.server.net.ClientSession;
import core.launcher.server.registry.NodeEntry;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicLong;
import java.util.logging.Logger;

/**
 * Coordinates content-addressed SHA-256 cache checks and streaming chunked file uploads
 * from the server to agent nodes, deduplicating concurrent uploads of the same blob to the same node.
 */
public final class FileTransferService {

    private static final Logger LOG = AppLogger.getLogger(FileTransferService.class);
    private static final int MAX_PENDING_OUTBOUND_FOR_BACKPRESSURE = 32;

    private final ServerConfig config;
    private final LamportClock logicalClock;

    private final Map<String, PendingCheck> pendingChecks = new ConcurrentHashMap<>();
    private final Map<String, PendingAck> pendingAcks = new ConcurrentHashMap<>();
    private final Map<UploadKey, CompletableFuture<Long>> inFlightUploads = new ConcurrentHashMap<>();

    private final AtomicLong totalCacheHits = new AtomicLong(0);
    private final AtomicLong totalFilesUploaded = new AtomicLong(0);
    private final AtomicLong totalChunksSent = new AtomicLong(0);
    private final AtomicLong totalBytesUploaded = new AtomicLong(0);

    public record PreparedFile(Path localPath, FileReference reference) {
    }

    public record TransferSummary(
            int totalFiles,
            int cacheHits,
            int uploadedFiles,
            long bytesUploaded,
            long durationMs
    ) {
    }

    private record PendingCheck(String nodeId, CompletableFuture<Set<String>> future) {
    }

    private record PendingAck(String nodeId, CompletableFuture<FileTransferAckMessage> future) {
    }

    private record UploadKey(String nodeId, long sessionEpoch, String sha256) {
    }

    public FileTransferService(ServerConfig config, LamportClock logicalClock) {
        this.config = Objects.requireNonNull(config, "config must not be null");
        this.logicalClock = Objects.requireNonNull(logicalClock, "logicalClock must not be null");
    }

    /**
     * Validates local files on disk and computes their streaming SHA-256 digests.
     */
    public List<PreparedFile> prepareFiles(List<Path> localPaths) throws IOException {
        if (localPaths == null || localPaths.isEmpty()) {
            return List.of();
        }
        List<PreparedFile> prepared = new ArrayList<>(localPaths.size());
        Set<String> seenFileNames = new HashSet<>();

        for (Path rawPath : localPaths) {
            if (rawPath == null) {
                throw new IllegalArgumentException("File path must not be null");
            }
            Path normalized = rawPath.toAbsolutePath().normalize();
            if (!Files.exists(normalized)) {
                throw new IOException("File does not exist: " + normalized);
            }
            if (!Files.isRegularFile(normalized)) {
                throw new IOException("Path is not a regular file: " + normalized);
            }
            if (!Files.isReadable(normalized)) {
                throw new IOException("File is not readable: " + normalized);
            }

            long sizeBytes = Files.size(normalized);
            if (sizeBytes > config.maxFileSizeBytes()) {
                throw new IOException("File '" + normalized.getFileName() + "' (" + sizeBytes
                        + " bytes) exceeds server maxFileSizeBytes (" + config.maxFileSizeBytes() + ")");
            }

            Path fileNamePath = normalized.getFileName();
            String fileName = FileHashing.sanitizeFileName(fileNamePath != null ? fileNamePath.toString() : "");
            if (!seenFileNames.add(fileName.toLowerCase(Locale.ROOT))) {
                throw new IllegalArgumentException(
                        "Duplicate attached file name '" + fileName + "' in the same task");
            }

            String sha256 = FileHashing.sha256Hex(normalized);
            boolean executable = isExecutableHint(normalized, fileName);
            FileReference ref = new FileReference(sha256, fileName, sizeBytes, executable);
            prepared.add(new PreparedFile(normalized, ref));
        }

        return List.copyOf(prepared);
    }

    /**
     * Ensures all prepared files exist in the target agent's SHA-256 cache, uploading only missing blobs
     * in sequential chunks while deduplicating concurrent uploads for the same (node, epoch, sha256).
     */
    public TransferSummary ensureFilesOnNode(NodeEntry node, List<PreparedFile> files) throws IOException {
        if (files == null || files.isEmpty()) {
            return new TransferSummary(0, 0, 0, 0L, 0L);
        }

        long startMs = System.currentTimeMillis();
        String nodeId = node.nodeId();
        long epoch = node.sessionEpoch();

        if (node.status() != NodeStatus.ACTIVE) {
            throw new IOException("Node " + nodeId + " is not ACTIVE");
        }

        // Deduplicate identical blobs within the same task
        Map<String, PreparedFile> uniqueBySha = new LinkedHashMap<>();
        for (PreparedFile pf : files) {
            uniqueBySha.putIfAbsent(pf.reference().sha256(), pf);
        }

        Set<String> presentOnAgent = queryAgentCache(node, epoch, new ArrayList<>(uniqueBySha.keySet()));

        int cacheHits = 0;
        int uploaded = 0;
        long bytesUploaded = 0L;

        for (PreparedFile pf : uniqueBySha.values()) {
            String sha = pf.reference().sha256();
            if (presentOnAgent.contains(sha)) {
                cacheHits++;
                totalCacheHits.incrementAndGet();
                LOG.fine(() -> String.format(
                        "File cache HIT on node=%s for %s (sha256=%s)",
                        nodeId, pf.reference().fileName(), pf.reference().shortHash()
                ));
                continue;
            }

            UploadKey key = new UploadKey(nodeId, epoch, sha);
            CompletableFuture<Long> newFuture = new CompletableFuture<>();
            CompletableFuture<Long> existing = inFlightUploads.putIfAbsent(key, newFuture);

            if (existing != null) {
                // Another task is already uploading this exact blob to this node session; wait for it.
                awaitUploadFuture(existing, pf.reference().fileName(), nodeId);
                cacheHits++;
                totalCacheHits.incrementAndGet();
            } else {
                try {
                    long transferred = streamFileInChunks(node, epoch, pf);
                    uploaded++;
                    bytesUploaded += transferred;
                    newFuture.complete(transferred);
                } catch (Throwable ex) {
                    newFuture.completeExceptionally(ex);
                    if (ex instanceof IOException ioEx) {
                        throw ioEx;
                    }
                    throw new IOException("File upload failed for " + pf.reference().fileName()
                            + " to " + nodeId + ": " + ex.getMessage(), ex);
                } finally {
                    inFlightUploads.remove(key, newFuture);
                }
            }
        }

        long durationMs = Math.max(0L, System.currentTimeMillis() - startMs);
        return new TransferSummary(uniqueBySha.size(), cacheHits, uploaded, bytesUploaded, durationMs);
    }

    public void handleFileMessage(ClientSession session, Message message) {
        switch (message) {
            case FileCheckResponseMessage resp -> {
                PendingCheck pending = pendingChecks.remove(resp.requestId());
                if (pending != null) {
                    pending.future().complete(resp.presentSha256());
                }
            }
            case FileTransferAckMessage ack -> {
                PendingAck pending = pendingAcks.remove(ack.transferId());
                if (pending != null) {
                    pending.future().complete(ack);
                }
            }
            default -> LOG.fine(() -> "Ignored non-file-response message in FileTransferService: "
                    + message.getClass().getSimpleName());
        }
    }

    public void onNodeUnavailable(String nodeId, String reason) {
        IOException failure = new IOException("Node " + nodeId + " became unavailable: " + reason);
        pendingChecks.forEach((reqId, pending) -> {
            if (nodeId.equals(pending.nodeId()) && pendingChecks.remove(reqId, pending)) {
                pending.future().completeExceptionally(failure);
            }
        });
        pendingAcks.forEach((transferId, pending) -> {
            if (nodeId.equals(pending.nodeId()) && pendingAcks.remove(transferId, pending)) {
                pending.future().completeExceptionally(failure);
            }
        });
    }

    public long totalCacheHits() {
        return totalCacheHits.get();
    }

    public long totalFilesUploaded() {
        return totalFilesUploaded.get();
    }

    public long totalChunksSent() {
        return totalChunksSent.get();
    }

    public long totalBytesUploaded() {
        return totalBytesUploaded.get();
    }

    private Set<String> queryAgentCache(NodeEntry node, long epoch, List<String> sha256List) throws IOException {
        String requestId = UUID.randomUUID().toString();
        CompletableFuture<Set<String>> future = new CompletableFuture<>();
        pendingChecks.put(requestId, new PendingCheck(node.nodeId(), future));

        boolean sent = node.send(FileCheckMessage.create(
                node.nodeId(),
                epoch,
                requestId,
                sha256List,
                logicalClock.tick()
        ));
        if (!sent) {
            pendingChecks.remove(requestId);
            throw new IOException("Failed to send FileCheckMessage to node " + node.nodeId());
        }

        long checkTimeoutMs = Math.min(15_000L, config.fileTransferTimeoutMs());
        try {
            return future.get(checkTimeoutMs, TimeUnit.MILLISECONDS);
        } catch (TimeoutException te) {
            pendingChecks.remove(requestId);
            throw new IOException("Timed out waiting for FileCheckResponse from node " + node.nodeId(), te);
        } catch (InterruptedException ie) {
            pendingChecks.remove(requestId);
            Thread.currentThread().interrupt();
            throw new IOException("Interrupted waiting for FileCheckResponse from node " + node.nodeId(), ie);
        } catch (ExecutionException ee) {
            pendingChecks.remove(requestId);
            throw new IOException("Cache check failed on node " + node.nodeId() + ": " + ee.getCause().getMessage(), ee.getCause());
        }
    }

    private long streamFileInChunks(NodeEntry node, long epoch, PreparedFile pf) throws IOException {
        FileReference ref = pf.reference();
        int chunkSize = config.fileChunkSizeBytes();
        long totalSize = ref.sizeBytes();
        int totalChunks = (totalSize == 0L) ? 0 : (int) ((totalSize + chunkSize - 1L) / chunkSize);

        String transferId = UUID.randomUUID().toString();
        CompletableFuture<FileTransferAckMessage> ackFuture = new CompletableFuture<>();
        pendingAcks.put(transferId, new PendingAck(node.nodeId(), ackFuture));

        long deadlineMs = System.currentTimeMillis() + config.fileTransferTimeoutMs();

        try {
            boolean startSent = node.send(FileTransferStartMessage.create(
                    node.nodeId(),
                    epoch,
                    transferId,
                    ref.sha256(),
                    ref.fileName(),
                    totalSize,
                    totalChunks,
                    ref.executable(),
                    logicalClock.tick()
            ));
            if (!startSent) {
                throw new IOException("Failed to send FileTransferStartMessage to node " + node.nodeId());
            }

            long sentBytes = 0L;
            int chunkIndex = 0;

            if (totalSize > 0L) {
                byte[] buffer = new byte[chunkSize];
                try (InputStream in = Files.newInputStream(pf.localPath())) {
                    int read;
                    while ((read = in.read(buffer)) != -1) {
                        if (Thread.currentThread().isInterrupted()) {
                            throw new IOException("File transfer interrupted for " + ref.fileName());
                        }
                        if (ackFuture.isDone()) {
                            // Agent already sent an early failure ACK (e.g., file exceeds limit)
                            break;
                        }
                        applyOutboundBackpressure(node, deadlineMs);

                        byte[] chunkPayload = (read == buffer.length)
                                ? buffer.clone()
                                : Arrays.copyOf(buffer, read);

                        boolean chunkSent = node.send(FileTransferChunkMessage.create(
                                node.nodeId(),
                                epoch,
                                transferId,
                                chunkIndex,
                                chunkPayload,
                                logicalClock.tick()
                        ));
                        if (!chunkSent) {
                            throw new IOException("Connection closed while sending chunk " + chunkIndex
                                    + " of " + ref.fileName() + " to " + node.nodeId());
                        }
                        chunkIndex++;
                        sentBytes += read;
                        totalChunksSent.incrementAndGet();
                    }
                }
            }

            if (!ackFuture.isDone()) {
                boolean completeSent = node.send(FileTransferCompleteMessage.create(
                        node.nodeId(),
                        epoch,
                        transferId,
                        logicalClock.tick()
                ));
                if (!completeSent) {
                    throw new IOException("Failed to send FileTransferCompleteMessage to node " + node.nodeId());
                }
            }

            long remainingMs = Math.max(1_000L, deadlineMs - System.currentTimeMillis());
            FileTransferAckMessage ack = ackFuture.get(remainingMs, TimeUnit.MILLISECONDS);
            if (!ack.success()) {
                throw new IOException("Agent " + node.nodeId() + " rejected file '" + ref.fileName()
                        + "': " + ack.errorMessage());
            }

            totalFilesUploaded.incrementAndGet();
            totalBytesUploaded.addAndGet(sentBytes);
            LOG.info(() -> String.format(
                    "Uploaded %s (%d bytes in %d chunk(s), sha256=%s) to node=%s",
                    ref.fileName(), totalSize, totalChunks, ref.shortHash(), node.nodeId()
            ));
            return sentBytes;
        } catch (TimeoutException te) {
            throw new IOException("Timed out waiting for FileTransferAck for '" + ref.fileName()
                    + "' on node " + node.nodeId(), te);
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            throw new IOException("Interrupted during file transfer of '" + ref.fileName()
                    + "' to node " + node.nodeId(), ie);
        } catch (ExecutionException ee) {
            Throwable cause = ee.getCause();
            throw new IOException("File transfer failed on node " + node.nodeId() + ": "
                    + (cause != null ? cause.getMessage() : ee.getMessage()), cause);
        } finally {
            pendingAcks.remove(transferId);
        }
    }

    private void applyOutboundBackpressure(NodeEntry node, long deadlineMs) throws IOException {
        while (node.pendingOutboundCount() >= MAX_PENDING_OUTBOUND_FOR_BACKPRESSURE) {
            if (System.currentTimeMillis() > deadlineMs) {
                throw new IOException("Timed out waiting for outbound TCP queue to drain for node " + node.nodeId());
            }
            if (node.status() != NodeStatus.ACTIVE) {
                throw new IOException("Node " + node.nodeId() + " is no longer ACTIVE during file upload");
            }
            try {
                Thread.sleep(5);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                throw new IOException("Interrupted during outbound backpressure wait", ie);
            }
        }
    }

    private void awaitUploadFuture(CompletableFuture<Long> future, String fileName, String nodeId) throws IOException {
        try {
            future.get(config.fileTransferTimeoutMs(), TimeUnit.MILLISECONDS);
        } catch (TimeoutException te) {
            throw new IOException("Timed out waiting for concurrent upload of '" + fileName + "' to " + nodeId, te);
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            throw new IOException("Interrupted waiting for concurrent upload of '" + fileName + "' to " + nodeId, ie);
        } catch (ExecutionException ee) {
            Throwable cause = ee.getCause();
            throw new IOException("Concurrent upload of '" + fileName + "' to " + nodeId + " failed: "
                    + (cause != null ? cause.getMessage() : ee.getMessage()), cause);
        }
    }

    private static boolean isExecutableHint(Path path, String fileName) {
        String lower = fileName.toLowerCase(Locale.ROOT);
        if (lower.endsWith(".sh") || lower.endsWith(".bat") || lower.endsWith(".cmd")
                || lower.endsWith(".exe") || lower.endsWith(".bin") || lower.endsWith(".run")) {
            return true;
        }
        try {
            return Files.isExecutable(path);
        } catch (SecurityException ignored) {
            return false;
        }
    }
}

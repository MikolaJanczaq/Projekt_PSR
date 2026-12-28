package core.launcher.agent.files;

import core.launcher.agent.AgentConfig;
import core.launcher.agent.net.AgentSessionListener;
import core.launcher.agent.net.ServerConnectionManager;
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

import java.io.BufferedOutputStream;
import java.io.Closeable;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HashSet;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Handles server-initiated cache queries and chunked file transfers on an agent node.
 * Streams incoming chunks directly to temporary files on disk while computing SHA-256,
 * then verifies integrity and commits the file atomically into {@link AgentFileCache}.
 */
public final class AgentFileReceiver implements AgentSessionListener, Closeable {

    private static final Logger LOG = AppLogger.getLogger(AgentFileReceiver.class);

    private final AgentConfig config;
    private final AgentFileCache fileCache;
    private final ServerConnectionManager connectionManager;
    private final LamportClock logicalClock;
    private final Map<String, IncomingTransfer> activeTransfers = new ConcurrentHashMap<>();

    private static final class IncomingTransfer {
        final String transferId;
        final String expectedSha256;
        final String fileName;
        final long expectedSizeBytes;
        final int expectedChunks;
        final Path partFile;
        final OutputStream outputStream;
        final MessageDigest digest;
        int nextChunkIndex = 0;
        long bytesReceived = 0L;
        boolean failed = false;

        IncomingTransfer(
                String transferId,
                String expectedSha256,
                String fileName,
                long expectedSizeBytes,
                int expectedChunks,
                Path partFile,
                OutputStream outputStream
        ) {
            this.transferId = transferId;
            this.expectedSha256 = expectedSha256;
            this.fileName = fileName;
            this.expectedSizeBytes = expectedSizeBytes;
            this.expectedChunks = expectedChunks;
            this.partFile = partFile;
            this.outputStream = outputStream;
            this.digest = FileHashing.newSha256();
        }

        void abortQuietly() {
            failed = true;
            try {
                outputStream.close();
            } catch (IOException ignored) {
            }
            try {
                Files.deleteIfExists(partFile);
            } catch (IOException ignored) {
            }
        }
    }

    public AgentFileReceiver(
            AgentConfig config,
            AgentFileCache fileCache,
            ServerConnectionManager connectionManager,
            LamportClock logicalClock
    ) {
        this.config = Objects.requireNonNull(config, "config must not be null");
        this.fileCache = Objects.requireNonNull(fileCache, "fileCache must not be null");
        this.connectionManager = Objects.requireNonNull(connectionManager, "connectionManager must not be null");
        this.logicalClock = Objects.requireNonNull(logicalClock, "logicalClock must not be null");
    }

    public void handleMessage(Message message) {
        switch (message) {
            case FileCheckMessage check -> handleFileCheck(check);
            case FileTransferStartMessage start -> handleTransferStart(start);
            case FileTransferChunkMessage chunk -> handleTransferChunk(chunk);
            case FileTransferCompleteMessage complete -> handleTransferComplete(complete);
            default -> LOG.fine(() -> "Ignored non-file message in AgentFileReceiver: "
                    + message.getClass().getSimpleName());
        }
    }

    private void handleFileCheck(FileCheckMessage check) {
        Set<String> present = new HashSet<>();
        for (String sha : check.sha256List()) {
            if (fileCache.hasValidBlob(sha)) {
                present.add(sha.trim().toLowerCase());
            }
        }
        connectionManager.send(FileCheckResponseMessage.create(
                connectionManager.assignedNodeId(),
                connectionManager.sessionEpoch(),
                check.requestId(),
                present,
                logicalClock.tick()
        ));
    }

    private void handleTransferStart(FileTransferStartMessage start) {
        String transferId = start.transferId();
        String normalizedSha;
        try {
            normalizedSha = FileHashing.normalizeSha256(start.sha256());
            FileHashing.sanitizeFileName(start.fileName());
        } catch (IllegalArgumentException ex) {
            sendFailureAck(transferId, start.sha256(), ex.getMessage());
            return;
        }

        if (start.totalSizeBytes() < 0 || start.totalChunks() < 0) {
            sendFailureAck(transferId, normalizedSha, "Invalid negative size or chunk count");
            return;
        }
        if (start.totalSizeBytes() > config.maxFileSizeBytes()) {
            sendFailureAck(transferId, normalizedSha,
                    "File size " + start.totalSizeBytes() + " exceeds agent limit " + config.maxFileSizeBytes());
            return;
        }

        IncomingTransfer previous = activeTransfers.remove(transferId);
        if (previous != null) {
            previous.abortQuietly();
        }

        try {
            Path incomingDir = fileCache.incomingDir();
            String safeTransferId = transferId.replaceAll("[^a-zA-Z0-9._-]", "_");
            Path partFile = incomingDir.resolve(safeTransferId + ".part");
            OutputStream out = new BufferedOutputStream(Files.newOutputStream(partFile), 65_536);

            IncomingTransfer transfer = new IncomingTransfer(
                    transferId,
                    normalizedSha,
                    start.fileName(),
                    start.totalSizeBytes(),
                    start.totalChunks(),
                    partFile,
                    out
            );
            activeTransfers.put(transferId, transfer);
            LOG.fine(() -> String.format(
                    "Started receiving file transfer=%s (%s, %d bytes, %d chunks, sha256=%s)",
                    transferId, start.fileName(), start.totalSizeBytes(), start.totalChunks(),
                    normalizedSha.substring(0, 12)
            ));
        } catch (IOException ex) {
            LOG.log(Level.WARNING, "Failed to initialize incoming transfer " + transferId, ex);
            sendFailureAck(transferId, normalizedSha, "Failed to open incoming temp file: " + ex.getMessage());
        }
    }

    private void handleTransferChunk(FileTransferChunkMessage chunk) {
        IncomingTransfer transfer = activeTransfers.get(chunk.transferId());
        if (transfer == null) {
            LOG.fine(() -> "Ignoring chunk for unknown/aborted transferId=" + chunk.transferId());
            return;
        }
        synchronized (transfer) {
            if (transfer.failed) {
                return;
            }
            byte[] data = chunk.data();
            if (data == null) {
                abortAndFail(transfer, "Chunk data must not be null");
                return;
            }
            if (chunk.chunkIndex() != transfer.nextChunkIndex) {
                abortAndFail(transfer, "Out-of-order chunk: expected index "
                        + transfer.nextChunkIndex + ", got " + chunk.chunkIndex());
                return;
            }
            long newTotal = transfer.bytesReceived + data.length;
            if (newTotal > transfer.expectedSizeBytes || newTotal > config.maxFileSizeBytes()) {
                abortAndFail(transfer, "Received bytes (" + newTotal
                        + ") exceeded declared/allowed size (" + transfer.expectedSizeBytes + ")");
                return;
            }
            try {
                transfer.outputStream.write(data);
                transfer.digest.update(data);
                transfer.bytesReceived = newTotal;
                transfer.nextChunkIndex++;
            } catch (IOException ex) {
                LOG.log(Level.WARNING, "I/O error writing chunk for transfer=" + transfer.transferId, ex);
                abortAndFail(transfer, "Disk write error: " + ex.getMessage());
            }
        }
    }

    private void handleTransferComplete(FileTransferCompleteMessage complete) {
        IncomingTransfer transfer = activeTransfers.remove(complete.transferId());
        if (transfer == null) {
            LOG.fine(() -> "Received FileTransferCompleteMessage for unknown/aborted transferId=" + complete.transferId());
            return;
        }
        synchronized (transfer) {
            if (transfer.failed) {
                return;
            }
            try {
                transfer.outputStream.flush();
                transfer.outputStream.close();
            } catch (IOException ex) {
                transfer.abortQuietly();
                sendFailureAck(transfer.transferId, transfer.expectedSha256,
                        "Failed to flush/close file: " + ex.getMessage());
                return;
            }

            if (transfer.nextChunkIndex != transfer.expectedChunks) {
                transfer.abortQuietly();
                sendFailureAck(transfer.transferId, transfer.expectedSha256,
                        "Chunk count mismatch: expected " + transfer.expectedChunks
                                + ", received " + transfer.nextChunkIndex);
                return;
            }
            if (transfer.bytesReceived != transfer.expectedSizeBytes) {
                transfer.abortQuietly();
                sendFailureAck(transfer.transferId, transfer.expectedSha256,
                        "Byte length mismatch: expected " + transfer.expectedSizeBytes
                                + ", received " + transfer.bytesReceived);
                return;
            }

            String actualSha256 = FileHashing.toHex(transfer.digest.digest());
            if (!actualSha256.equals(transfer.expectedSha256)) {
                transfer.abortQuietly();
                sendFailureAck(transfer.transferId, transfer.expectedSha256,
                        "SHA-256 verification failed: expected " + transfer.expectedSha256
                                + ", got " + actualSha256);
                return;
            }

            try {
                fileCache.commitBlob(transfer.expectedSha256, transfer.partFile);
                LOG.info(() -> String.format(
                        "Cached file %s (%d bytes, sha256=%s, transfer=%s)",
                        transfer.fileName, transfer.bytesReceived,
                        transfer.expectedSha256.substring(0, 12), transfer.transferId
                ));
                connectionManager.send(FileTransferAckMessage.ok(
                        connectionManager.assignedNodeId(),
                        connectionManager.sessionEpoch(),
                        transfer.transferId,
                        transfer.expectedSha256,
                        logicalClock.tick()
                ));
            } catch (IOException ex) {
                LOG.log(Level.WARNING, "Failed to commit cached blob for transfer=" + transfer.transferId, ex);
                transfer.abortQuietly();
                sendFailureAck(transfer.transferId, transfer.expectedSha256,
                        "Failed to commit file into cache: " + ex.getMessage());
            }
        }
    }

    private void abortAndFail(IncomingTransfer transfer, String reason) {
        activeTransfers.remove(transfer.transferId);
        transfer.abortQuietly();
        sendFailureAck(transfer.transferId, transfer.expectedSha256, reason);
    }

    private void sendFailureAck(String transferId, String sha256, String reason) {
        LOG.warning(() -> "File transfer failed (transferId=" + transferId + "): " + reason);
        connectionManager.send(FileTransferAckMessage.failure(
                connectionManager.assignedNodeId(),
                connectionManager.sessionEpoch(),
                transferId,
                sha256,
                reason,
                logicalClock.tick()
        ));
    }

    private void abortAllActiveTransfers() {
        for (Map.Entry<String, IncomingTransfer> entry : activeTransfers.entrySet()) {
            IncomingTransfer transfer = activeTransfers.remove(entry.getKey());
            if (transfer != null) {
                synchronized (transfer) {
                    transfer.abortQuietly();
                }
            }
        }
    }

    @Override
    public void onDisconnected() {
        abortAllActiveTransfers();
    }

    @Override
    public void close() {
        abortAllActiveTransfers();
    }
}

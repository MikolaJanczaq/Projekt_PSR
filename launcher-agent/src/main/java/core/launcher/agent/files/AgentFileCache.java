package core.launcher.agent.files;

import core.launcher.common.model.FileReference;
import core.launcher.common.util.AppLogger;
import core.launcher.common.util.FileHashing;

import java.io.IOException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.FileTime;
import java.nio.file.attribute.PosixFilePermission;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.stream.Stream;

/**
 * Thread-safe, content-addressed SHA-256 file cache on the agent node.
 * Layout under {@code cacheDir}:
 * <ul>
 *   <li>{@code blobs/<sha256>.blob} – immutable cached file contents with LRU eviction</li>
 *   <li>{@code incoming/} – temporary partial files for in-flight chunked transfers</li>
 *   <li>{@code work/<taskId>/} – isolated per-task staged copies cleaned up after execution</li>
 * </ul>
 */
public final class AgentFileCache {

    private static final Logger LOG = AppLogger.getLogger(AgentFileCache.class);
    private static final boolean POSIX_SUPPORTED =
            FileSystems.getDefault().supportedFileAttributeViews().contains("posix");

    private final Path cacheDir;
    private final Path blobsDir;
    private final Path incomingDir;
    private final Path workDir;
    private final long maxCacheBytes;
    private final Object cacheLock = new Object();
    private final Map<String, AtomicInteger> pinnedBlobs = new ConcurrentHashMap<>();

    public record StagedWorkspace(
            Path workDir,
            Map<String, Path> filesByName,
            Path primaryFile,
            List<String> pinnedHashes
    ) {
    }

    public AgentFileCache(Path cacheDir, long maxCacheBytes) {
        this.cacheDir = Objects.requireNonNull(cacheDir, "cacheDir must not be null").toAbsolutePath().normalize();
        this.blobsDir = this.cacheDir.resolve("blobs");
        this.incomingDir = this.cacheDir.resolve("incoming");
        this.workDir = this.cacheDir.resolve("work");
        this.maxCacheBytes = Math.max(1L, maxCacheBytes);
    }

    public Path cacheDir() {
        return cacheDir;
    }

    public Path blobsDir() {
        return blobsDir;
    }

    public Path incomingDir() throws IOException {
        Files.createDirectories(incomingDir);
        return incomingDir;
    }

    public boolean hasValidBlob(String sha256) {
        String normalized;
        try {
            normalized = FileHashing.normalizeSha256(sha256);
        } catch (IllegalArgumentException ex) {
            return false;
        }
        synchronized (cacheLock) {
            Path blobPath = blobPath(normalized);
            if (!Files.isRegularFile(blobPath)) {
                return false;
            }
            touchQuietly(blobPath);
            return true;
        }
    }

    public Path commitBlob(String sha256, Path tempPartFile) throws IOException {
        String normalized = FileHashing.normalizeSha256(sha256);
        synchronized (cacheLock) {
            Files.createDirectories(blobsDir);
            Path target = blobPath(normalized);
            try {
                Files.move(tempPartFile, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException ex) {
                Files.move(tempPartFile, target, StandardCopyOption.REPLACE_EXISTING);
            }
            touchQuietly(target);
            evictIfNeededLocked(normalized);
            return target;
        }
    }

    /**
     * Stages all files referenced by a task into a fresh isolated workspace directory,
     * pinning the underlying blobs until {@link #cleanupWorkspace(StagedWorkspace)} is called.
     */
    public StagedWorkspace stageFilesForTask(String taskId, List<FileReference> files) throws IOException {
        if (files == null || files.isEmpty()) {
            throw new IllegalArgumentException("files must not be empty");
        }
        String safeTaskId = taskId.replaceAll("[^a-zA-Z0-9._-]", "_");
        Path taskWorkDir = workDir.resolve(safeTaskId);

        List<String> pinned = new ArrayList<>(files.size());
        Map<String, Path> stagedFiles = new LinkedHashMap<>();
        Path primaryFile = null;

        try {
            synchronized (cacheLock) {
                for (FileReference ref : files) {
                    pin(ref.sha256());
                    pinned.add(ref.sha256());
                    Path blob = blobPath(ref.sha256());
                    if (!Files.isRegularFile(blob)) {
                        throw new IOException("Cached file missing on agent for " + ref.fileName()
                                + " (sha256=" + ref.shortHash() + ")");
                    }
                    touchQuietly(blob);
                }
            }

            if (Files.exists(taskWorkDir)) {
                deleteRecursivelyQuietly(taskWorkDir);
            }
            Files.createDirectories(taskWorkDir);

            for (FileReference ref : files) {
                Path blob = blobPath(ref.sha256());
                Path dest = taskWorkDir.resolve(ref.fileName()).normalize();
                if (!dest.startsWith(taskWorkDir)) {
                    throw new IOException("Refusing to stage file outside task workspace: " + ref.fileName());
                }
                Files.copy(blob, dest, StandardCopyOption.REPLACE_EXISTING);
                long stagedSize = Files.size(dest);
                if (stagedSize != ref.sizeBytes()) {
                    throw new IOException("Staged file size mismatch for " + ref.fileName()
                            + ": expected " + ref.sizeBytes() + " bytes, got " + stagedSize);
                }
                if (ref.executable() || ref.fileName().toLowerCase(Locale.ROOT).endsWith(".sh")) {
                    makeExecutableIfSupported(dest);
                }
                stagedFiles.put(ref.fileName(), dest);
                if (primaryFile == null) {
                    primaryFile = dest;
                }
            }

            return new StagedWorkspace(taskWorkDir, Map.copyOf(stagedFiles), primaryFile, List.copyOf(pinned));
        } catch (IOException | RuntimeException ex) {
            deleteRecursivelyQuietly(taskWorkDir);
            for (String hash : pinned) {
                unpin(hash);
            }
            throw ex;
        }
    }

    public void cleanupWorkspace(StagedWorkspace workspace) {
        if (workspace == null) {
            return;
        }
        try {
            deleteRecursivelyQuietly(workspace.workDir());
        } finally {
            for (String hash : workspace.pinnedHashes()) {
                unpin(hash);
            }
        }
    }

    public long totalCachedBytes() throws IOException {
        synchronized (cacheLock) {
            if (!Files.isDirectory(blobsDir)) {
                return 0L;
            }
            long total = 0L;
            try (Stream<Path> stream = Files.list(blobsDir)) {
                for (Path p : stream.toList()) {
                    if (Files.isRegularFile(p) && p.getFileName().toString().endsWith(".blob")) {
                        total += Files.size(p);
                    }
                }
            }
            return total;
        }
    }

    public int cachedBlobCount() throws IOException {
        synchronized (cacheLock) {
            if (!Files.isDirectory(blobsDir)) {
                return 0;
            }
            try (Stream<Path> stream = Files.list(blobsDir)) {
                return (int) stream
                        .filter(Files::isRegularFile)
                        .filter(p -> p.getFileName().toString().endsWith(".blob"))
                        .count();
            }
        }
    }

    private void evictIfNeededLocked(String protectedSha256) {
        if (!Files.isDirectory(blobsDir)) {
            return;
        }
        record BlobEntry(String sha256, Path path, long size, long lastModifiedMs) {
        }
        List<BlobEntry> entries = new ArrayList<>();
        long totalBytes = 0L;

        try (Stream<Path> stream = Files.list(blobsDir)) {
            for (Path p : stream.toList()) {
                String name = p.getFileName().toString();
                if (!Files.isRegularFile(p) || !name.endsWith(".blob")) {
                    continue;
                }
                String hash = name.substring(0, name.length() - ".blob".length());
                long size = Files.size(p);
                long modified = Files.getLastModifiedTime(p).toMillis();
                totalBytes += size;
                entries.add(new BlobEntry(hash, p, size, modified));
            }
        } catch (IOException ex) {
            LOG.log(Level.WARNING, "Failed to scan cache directory for LRU eviction", ex);
            return;
        }

        if (totalBytes <= maxCacheBytes) {
            return;
        }

        entries.sort(Comparator.comparingLong(BlobEntry::lastModifiedMs));
        for (BlobEntry entry : entries) {
            if (totalBytes <= maxCacheBytes) {
                break;
            }
            if (entry.sha256().equals(protectedSha256) || isPinned(entry.sha256())) {
                continue;
            }
            try {
                if (Files.deleteIfExists(entry.path())) {
                    totalBytes -= entry.size();
                    LOG.info(() -> "Evicted cached blob " + entry.sha256().substring(0, Math.min(12, entry.sha256().length()))
                            + " (" + entry.size() + " bytes) to stay within maxCacheBytes=" + maxCacheBytes);
                }
            } catch (IOException ex) {
                LOG.log(Level.WARNING, "Failed to evict cached blob " + entry.path(), ex);
            }
        }
    }

    private Path blobPath(String normalizedSha256) {
        return blobsDir.resolve(normalizedSha256 + ".blob");
    }

    private void pin(String sha256) {
        pinnedBlobs.computeIfAbsent(sha256, k -> new AtomicInteger(0)).incrementAndGet();
    }

    private void unpin(String sha256) {
        pinnedBlobs.computeIfPresent(sha256, (k, count) -> count.decrementAndGet() <= 0 ? null : count);
    }

    private boolean isPinned(String sha256) {
        AtomicInteger count = pinnedBlobs.get(sha256);
        return count != null && count.get() > 0;
    }

    private static void touchQuietly(Path path) {
        try {
            Files.setLastModifiedTime(path, FileTime.from(Instant.now()));
        } catch (IOException ignored) {
        }
    }

    private static void makeExecutableIfSupported(Path file) {
        if (POSIX_SUPPORTED) {
            try {
                Set<PosixFilePermission> perms = EnumSet.copyOf(Files.getPosixFilePermissions(file));
                perms.add(PosixFilePermission.OWNER_EXECUTE);
                Files.setPosixFilePermissions(file, perms);
                return;
            } catch (IOException | UnsupportedOperationException ignored) {
            }
        }
        try {
            file.toFile().setExecutable(true, true);
        } catch (SecurityException ignored) {
        }
    }

    private static void deleteRecursivelyQuietly(Path root) {
        if (root == null || !Files.exists(root)) {
            return;
        }
        try (Stream<Path> walk = Files.walk(root)) {
            List<Path> paths = walk.sorted(Comparator.reverseOrder()).toList();
            for (Path p : paths) {
                try {
                    Files.deleteIfExists(p);
                } catch (IOException ignored) {
                }
            }
        } catch (IOException ignored) {
        }
    }
}

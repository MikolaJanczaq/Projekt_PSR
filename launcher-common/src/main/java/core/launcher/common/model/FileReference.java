package core.launcher.common.model;

import core.launcher.common.util.FileHashing;

import java.io.Serial;
import java.io.Serializable;

/**
 * Content-addressed reference to a file required by a remote task.
 * The actual file bytes are transferred separately in chunks and cached on the agent by SHA-256.
 */
public record FileReference(
        String sha256,
        String fileName,
        long sizeBytes,
        boolean executable
) implements Serializable {

    @Serial
    private static final long serialVersionUID = 1L;

    public FileReference {
        sha256 = FileHashing.normalizeSha256(sha256);
        fileName = FileHashing.sanitizeFileName(fileName);
        if (sizeBytes < 0) {
            throw new IllegalArgumentException("sizeBytes must be >= 0, got: " + sizeBytes);
        }
    }

    public String shortHash() {
        return sha256.substring(0, 12);
    }
}

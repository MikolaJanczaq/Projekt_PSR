package core.launcher.common.util;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Locale;

/**
 * Streaming SHA-256 hashing and safe file-name sanitization utilities for file transfers.
 */
public final class FileHashing {

    private static final int BUFFER_SIZE = 65_536;
    private static final HexFormat HEX = HexFormat.of();

    private FileHashing() {
    }

    public static String sha256Hex(Path path) throws IOException {
        MessageDigest digest = newSha256();
        byte[] buffer = new byte[BUFFER_SIZE];
        try (InputStream in = Files.newInputStream(path)) {
            int read;
            while ((read = in.read(buffer)) != -1) {
                digest.update(buffer, 0, read);
            }
        }
        return HEX.formatHex(digest.digest());
    }

    public static String sha256Hex(byte[] data) {
        MessageDigest digest = newSha256();
        return HEX.formatHex(digest.digest(data));
    }

    public static MessageDigest newSha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 MessageDigest not available", e);
        }
    }

    public static String toHex(byte[] hashBytes) {
        return HEX.formatHex(hashBytes);
    }

    public static String normalizeSha256(String sha256) {
        if (sha256 == null) {
            throw new IllegalArgumentException("sha256 must not be null");
        }
        String normalized = sha256.trim().toLowerCase(Locale.ROOT);
        if (normalized.length() != 64 || !normalized.chars().allMatch(FileHashing::isHexDigit)) {
            throw new IllegalArgumentException("Invalid SHA-256 hex digest: " + sha256);
        }
        return normalized;
    }

    /**
     * Validates that a file name is a single safe basename with no path separators or traversal segments.
     */
    public static String sanitizeFileName(String rawName) {
        if (rawName == null || rawName.isBlank()) {
            throw new IllegalArgumentException("fileName must not be blank");
        }
        String trimmed = rawName.trim();
        if (trimmed.equals(".") || trimmed.equals("..")
                || trimmed.contains("/") || trimmed.contains("\\")
                || trimmed.contains("\0") || trimmed.contains("..")) {
            throw new IllegalArgumentException("Unsafe fileName: " + rawName);
        }
        return trimmed;
    }

    private static boolean isHexDigit(int c) {
        return (c >= '0' && c <= '9') || (c >= 'a' && c <= 'f');
    }
}

package core.launcher.server.results;

import core.launcher.common.model.TaskResult;
import core.launcher.common.model.TaskSpec;
import core.launcher.common.util.AppLogger;
import core.launcher.server.tasks.TaskEntry;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Collection;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Persists task execution metadata, exit codes, stdout, and stderr to disk
 * as structured JSON (<taskId>.json) and human-readable log (<taskId>.log) files.
 */
public final class ResultStore {

    private static final Logger LOG = AppLogger.getLogger(ResultStore.class);

    private final Path resultsDir;

    public record SavedFiles(Path jsonFile, Path logFile) {
    }

    public ResultStore(Path resultsDir) {
        this.resultsDir = resultsDir;
    }

    public Path resultsDir() {
        return resultsDir;
    }

    public SavedFiles save(TaskEntry entry) throws IOException {
        Files.createDirectories(resultsDir);
        String safeId = entry.taskId().replaceAll("[^a-zA-Z0-9._-]", "_");
        Path jsonPath = resultsDir.resolve(safeId + ".json");
        Path logPath = resultsDir.resolve(safeId + ".log");

        Files.writeString(jsonPath, formatAsJson(entry), StandardCharsets.UTF_8);
        Files.writeString(logPath, formatAsLog(entry), StandardCharsets.UTF_8);

        LOG.fine(() -> "Saved task result for " + entry.taskId() + " to " + resultsDir);
        return new SavedFiles(jsonPath, logPath);
    }

    public int saveAll(Collection<TaskEntry> entries) {
        int savedCount = 0;
        for (TaskEntry entry : entries) {
            try {
                save(entry);
                savedCount++;
            } catch (IOException ex) {
                LOG.log(Level.WARNING, "Failed to save result for taskId=" + entry.taskId(), ex);
            }
        }
        return savedCount;
    }

    private static String formatAsJson(TaskEntry entry) {
        TaskSpec spec = entry.spec();
        TaskResult result = entry.result();
        StringBuilder sb = new StringBuilder(512);
        sb.append("{\n");
        appendJsonString(sb, "taskId", entry.taskId(), true);
        appendJsonString(sb, "jobId", entry.jobId(), true);
        appendJsonString(sb, "nodeId", entry.nodeId(), true);
        appendJsonString(sb, "command", spec.command(), true);
        appendJsonString(sb, "args", String.join(" ", spec.args()), true);
        sb.append("  \"useShell\": ").append(spec.useShell()).append(",\n");
        sb.append("  \"fileCount\": ").append(spec.files().size()).append(",\n");
        appendJsonString(sb, "status", entry.status().name(), true);
        sb.append("  \"exitCode\": ").append(result != null && result.exitCode() != null ? result.exitCode() : "null").append(",\n");
        sb.append("  \"pid\": ").append(entry.pid() != null ? entry.pid() : "null").append(",\n");
        sb.append("  \"durationMs\": ").append(entry.durationMs()).append(",\n");
        sb.append("  \"createdAt\": ").append(quoteJson(formatInstant(entry.createdAtEpochMs()))).append(",\n");
        sb.append("  \"startedAt\": ").append(quoteJson(formatInstant(entry.startedAtEpochMs()))).append(",\n");
        sb.append("  \"finishedAt\": ").append(quoteJson(formatInstant(entry.finishedAtEpochMs()))).append(",\n");
        sb.append("  \"outputTruncated\": ").append(result != null && result.outputTruncated()).append(",\n");
        appendJsonString(sb, "errorMessage", entry.statusReason(), true);
        appendJsonString(sb, "stdout", result != null ? result.stdout() : "", true);
        appendJsonString(sb, "stderr", result != null ? result.stderr() : "", false);
        sb.append("}\n");
        return sb.toString();
    }

    private static String formatAsLog(TaskEntry entry) {
        TaskSpec spec = entry.spec();
        TaskResult result = entry.result();
        StringBuilder sb = new StringBuilder(512);
        sb.append("=== TASK RESULT ===\n");
        sb.append("Task ID:     ").append(entry.taskId()).append('\n');
        if (entry.jobId() != null) {
            sb.append("Job ID:      ").append(entry.jobId()).append('\n');
        }
        sb.append("Node ID:     ").append(entry.nodeId()).append('\n');
        sb.append("Command:     ").append(spec.command());
        if (!spec.args().isEmpty()) {
            sb.append(' ').append(String.join(" ", spec.args()));
        }
        sb.append(" (shell=").append(spec.useShell()).append(")\n");
        if (!spec.files().isEmpty()) {
            sb.append("Files:       ");
            for (int i = 0; i < spec.files().size(); i++) {
                var f = spec.files().get(i);
                if (i > 0) {
                    sb.append(", ");
                }
                sb.append(f.fileName()).append(" (").append(f.sizeBytes()).append(" B, sha256=")
                  .append(f.shortHash()).append(')');
            }
            sb.append('\n');
        }
        sb.append("Status:      ").append(entry.status()).append('\n');
        sb.append("Exit Code:   ").append(result != null && result.exitCode() != null ? result.exitCode() : "N/A").append('\n');
        sb.append("PID:         ").append(entry.pid() != null ? entry.pid() : "N/A").append('\n');
        sb.append("Duration:    ").append(entry.durationMs()).append(" ms\n");
        sb.append("Created At:  ").append(formatInstant(entry.createdAtEpochMs())).append('\n');
        sb.append("Started At:  ").append(formatInstant(entry.startedAtEpochMs())).append('\n');
        sb.append("Finished At: ").append(formatInstant(entry.finishedAtEpochMs())).append('\n');
        if (entry.statusReason() != null && !entry.statusReason().isBlank()) {
            sb.append("Note/Error:  ").append(entry.statusReason()).append('\n');
        }
        if (result != null && result.outputTruncated()) {
            sb.append("Truncated:   true (output exceeded maxOutputBytes)\n");
        }
        sb.append("\n--- STDOUT ---\n");
        sb.append(result != null ? result.stdout() : "");
        if (result == null || !result.stdout().endsWith("\n")) {
            sb.append('\n');
        }
        sb.append("\n--- STDERR ---\n");
        sb.append(result != null ? result.stderr() : "");
        if (result == null || !result.stderr().endsWith("\n")) {
            sb.append('\n');
        }
        return sb.toString();
    }

    private static String formatInstant(long epochMs) {
        return epochMs > 0 ? Instant.ofEpochMilli(epochMs).toString() : "";
    }

    private static void appendJsonString(StringBuilder sb, String key, String value, boolean trailingComma) {
        sb.append("  \"").append(key).append("\": ").append(quoteJson(value));
        if (trailingComma) {
            sb.append(',');
        }
        sb.append('\n');
    }

    private static String quoteJson(String value) {
        if (value == null) {
            return "null";
        }
        StringBuilder out = new StringBuilder(value.length() + 2);
        out.append('"');
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            switch (c) {
                case '"' -> out.append("\\\"");
                case '\\' -> out.append("\\\\");
                case '\b' -> out.append("\\b");
                case '\f' -> out.append("\\f");
                case '\n' -> out.append("\\n");
                case '\r' -> out.append("\\r");
                case '\t' -> out.append("\\t");
                default -> {
                    if (c < 0x20) {
                        out.append(String.format("\\u%04x", (int) c));
                    } else {
                        out.append(c);
                    }
                }
            }
        }
        out.append('"');
        return out.toString();
    }
}

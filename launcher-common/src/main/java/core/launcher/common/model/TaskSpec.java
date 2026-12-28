package core.launcher.common.model;

import java.io.Serial;
import java.io.Serializable;
import java.util.List;
import java.util.Map;

/**
 * Specification of a remote application execution task sent from the server to an agent.
 */
public record TaskSpec(
        String taskId,
        String jobId,
        String command,
        List<String> args,
        boolean useShell,
        String workingDir,
        Map<String, String> env,
        long timeoutMs,
        int maxOutputBytes,
        List<FileReference> files
) implements Serializable {

    @Serial
    private static final long serialVersionUID = 1L;

    public TaskSpec(
            String taskId,
            String jobId,
            String command,
            List<String> args,
            boolean useShell,
            String workingDir,
            Map<String, String> env,
            long timeoutMs,
            int maxOutputBytes
    ) {
        this(taskId, jobId, command, args, useShell, workingDir, env, timeoutMs, maxOutputBytes, List.of());
    }

    public TaskSpec {
        if (taskId == null || taskId.isBlank()) {
            throw new IllegalArgumentException("taskId must not be blank");
        }
        if (command == null || command.isBlank()) {
            throw new IllegalArgumentException("command must not be blank");
        }
        args = (args == null) ? List.of() : List.copyOf(args);
        env = (env == null) ? Map.of() : Map.copyOf(env);
        files = (files == null) ? List.of() : List.copyOf(files);
        if (maxOutputBytes <= 0) {
            maxOutputBytes = 1_048_576;
        }
    }
}

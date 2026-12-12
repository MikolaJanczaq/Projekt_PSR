package core.launcher.agent.exec;

import core.launcher.common.model.TaskResult;
import core.launcher.common.model.TaskSpec;
import core.launcher.common.model.TaskStatus;
import core.launcher.common.util.AppLogger;

import java.io.Console;
import java.io.File;
import java.io.IOException;
import java.nio.charset.Charset;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.logging.Logger;

/**
 * Executes a single OS process via {@link ProcessBuilder}, supporting direct and shell modes
 * (Windows cmd /c and Unix /bin/sh -c), working directory, environment variables, OS console
 * charset detection, bounded stdout/stderr collection, timeouts, and process-tree cancellation.
 */
public final class ProcessRunner {

    private static final Logger LOG = AppLogger.getLogger(ProcessRunner.class);
    private static final boolean IS_WINDOWS =
            System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");

    private final Charset outputCharset;

    @FunctionalInterface
    public interface ProcessStartCallback {
        void onProcessStarted(long pid, long startedAtEpochMs);
    }

    /**
     * Handle allowing an external thread (e.g. CancelTaskMessage handler) to cancel a running process.
     */
    public static final class ExecutionHandle {
        private final AtomicBoolean cancelled = new AtomicBoolean(false);
        private volatile Process process;

        void attach(Process proc) {
            this.process = proc;
            if (cancelled.get()) {
                killProcessTree(proc);
            }
        }

        public boolean cancel() {
            if (!cancelled.compareAndSet(false, true)) {
                return false;
            }
            Process proc = this.process;
            if (proc != null) {
                killProcessTree(proc);
            }
            return true;
        }

        public boolean isCancelled() {
            return cancelled.get();
        }
    }

    public ProcessRunner(String configuredCharset) {
        this.outputCharset = resolveOutputCharset(configuredCharset);
        LOG.fine(() -> "ProcessRunner initialized (os=" + System.getProperty("os.name")
                + ", isWindows=" + IS_WINDOWS + ", outputCharset=" + outputCharset.name() + ")");
    }

    public Charset outputCharset() {
        return outputCharset;
    }

    public TaskResult run(
            String nodeId,
            TaskSpec spec,
            ExecutionHandle handle,
            ProcessStartCallback startCallback,
            BoundedOutputCollector.OutputChunkListener chunkListener
    ) {
        long startedAt = System.currentTimeMillis();

        if (handle.isCancelled()) {
            return new TaskResult(
                    spec.taskId(),
                    nodeId,
                    TaskStatus.CANCELLED,
                    null,
                    "",
                    "",
                    false,
                    startedAt,
                    System.currentTimeMillis(),
                    "Task cancelled before process start"
            );
        }

        List<String> commandLine = buildCommandLine(spec);
        ProcessBuilder pb = new ProcessBuilder(commandLine);

        if (spec.workingDir() != null && !spec.workingDir().isBlank()) {
            File dir = new File(spec.workingDir());
            if (!dir.exists() || !dir.isDirectory()) {
                return new TaskResult(
                        spec.taskId(),
                        nodeId,
                        TaskStatus.FAILED,
                        null,
                        "",
                        "",
                        false,
                        startedAt,
                        System.currentTimeMillis(),
                        "Working directory does not exist or is not a directory: " + spec.workingDir()
                );
            }
            pb.directory(dir);
        }

        if (spec.env() != null && !spec.env().isEmpty()) {
            pb.environment().putAll(spec.env());
        }

        Process process;
        try {
            process = pb.start();
        } catch (IOException | SecurityException startEx) {
            long failedAt = System.currentTimeMillis();
            LOG.warning(() -> String.format(
                    "Failed to start process for task=%s (cmd=%s): %s",
                    spec.taskId(),
                    spec.command(),
                    startEx.getMessage()
            ));
            return new TaskResult(
                    spec.taskId(),
                    nodeId,
                    TaskStatus.FAILED,
                    null,
                    "",
                    "",
                    false,
                    startedAt,
                    failedAt,
                    startEx.getMessage()
            );
        }

        startedAt = System.currentTimeMillis();
        handle.attach(process);
        long pid = process.pid();

        if (startCallback != null) {
            try {
                startCallback.onProcessStarted(pid, startedAt);
            } catch (Exception ignored) {
            }
        }

        BoundedOutputCollector collector = new BoundedOutputCollector(
                spec.maxOutputBytes(),
                outputCharset,
                chunkListener
        );
        collector.start(spec.taskId(), process.getInputStream(), process.getErrorStream());

        boolean exitedBeforeTimeout;
        try {
            if (spec.timeoutMs() > 0) {
                exitedBeforeTimeout = process.waitFor(spec.timeoutMs(), TimeUnit.MILLISECONDS);
            } else {
                process.waitFor();
                exitedBeforeTimeout = true;
            }
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            handle.cancel();
            exitedBeforeTimeout = false;
        }

        if (!exitedBeforeTimeout && !handle.isCancelled()) {
            killProcessTree(process);
            waitBrieflyAfterKill(process);
        } else if (handle.isCancelled()) {
            killProcessTree(process);
            waitBrieflyAfterKill(process);
        }

        collector.awaitCompletion();
        long finishedAt = System.currentTimeMillis();

        Integer exitCode = safeExitCode(process);
        TaskStatus finalStatus;
        String errorMessage = null;

        if (handle.isCancelled()) {
            finalStatus = TaskStatus.CANCELLED;
            errorMessage = "Task was cancelled";
        } else if (!exitedBeforeTimeout) {
            finalStatus = TaskStatus.TIMEOUT;
            errorMessage = "Task exceeded timeout of " + spec.timeoutMs() + " ms";
        } else {
            // Per ADR-005: a process that started and exited normally is COMPLETED regardless of exitCode
            finalStatus = TaskStatus.COMPLETED;
        }

        return new TaskResult(
                spec.taskId(),
                nodeId,
                finalStatus,
                exitCode,
                collector.stdout(),
                collector.stderr(),
                collector.isTruncated(),
                startedAt,
                finishedAt,
                errorMessage
        );
    }

    public static List<String> buildCommandLine(TaskSpec spec) {
        if (spec.useShell()) {
            StringBuilder fullCommand = new StringBuilder(spec.command());
            if (spec.args() != null) {
                for (String arg : spec.args()) {
                    if (arg != null && !arg.isEmpty()) {
                        fullCommand.append(' ').append(arg);
                    }
                }
            }
            if (IS_WINDOWS) {
                return List.of("cmd.exe", "/c", fullCommand.toString());
            } else {
                return List.of("/bin/sh", "-c", fullCommand.toString());
            }
        }

        List<String> cmd = new ArrayList<>();
        cmd.add(spec.command());
        if (spec.args() != null) {
            cmd.addAll(spec.args());
        }
        return cmd;
    }

    public static void killProcessTree(Process process) {
        if (process == null) {
            return;
        }
        try {
            process.toHandle().descendants().forEach(desc -> {
                try {
                    desc.destroyForcibly();
                } catch (Exception ignored) {
                }
            });
        } catch (Exception ignored) {
        }
        try {
            process.destroyForcibly();
        } catch (Exception ignored) {
        }
    }

    private static void waitBrieflyAfterKill(Process process) {
        try {
            process.waitFor(2, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static Integer safeExitCode(Process process) {
        try {
            return process.isAlive() ? null : process.exitValue();
        } catch (IllegalThreadStateException e) {
            return null;
        }
    }

    public static Charset resolveOutputCharset(String configuredCharset) {
        if (configuredCharset != null && !configuredCharset.isBlank()) {
            try {
                return Charset.forName(configuredCharset.trim());
            } catch (Exception e) {
                LOG.warning("Invalid configured charset '" + configuredCharset + "', falling back to OS console charset");
            }
        }

        Console console = System.console();
        if (console != null) {
            return console.charset();
        }

        String[] candidateProps = {"stdout.encoding", "sun.stdout.encoding", "native.encoding"};
        for (String prop : candidateProps) {
            String value = System.getProperty(prop);
            if (value != null && !value.isBlank()) {
                try {
                    return Charset.forName(value.trim());
                } catch (Exception ignored) {
                }
            }
        }
        return Charset.defaultCharset();
    }
}

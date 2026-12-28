package core.launcher.server.console;

import core.launcher.common.model.FileReference;
import core.launcher.common.model.NodeInfo;
import core.launcher.common.model.OutputStreamType;
import core.launcher.common.model.TaskResult;
import core.launcher.common.model.TaskSpec;
import core.launcher.common.protocol.TaskOutputChunkMessage;
import core.launcher.server.ServerConfig;
import core.launcher.server.files.FileTransferService;
import core.launcher.server.registry.NodeEntry;
import core.launcher.server.registry.NodeEventListener;
import core.launcher.server.registry.NodeRegistry;
import core.launcher.server.results.ResultStore;
import core.launcher.server.tasks.TaskEntry;
import core.launcher.server.tasks.TaskEventListener;
import core.launcher.server.tasks.TaskManager;
import core.launcher.server.tasks.TaskRepository;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Interactive operator CLI console for the coordinator server.
 * Supports cluster inspection, task submission/cancellation, output inspection,
 * result export, and asynchronous real-time cluster/task event notifications.
 */
public final class OperatorConsole implements NodeEventListener, TaskEventListener {

    private static final String PROMPT = "launcher> ";
    private static final int PREVIEW_MAX_LINES = 8;
    private static final int PREVIEW_MAX_CHARS = 400;

    private final ServerConfig config;
    private final NodeRegistry nodeRegistry;
    private final TaskRepository taskRepository;
    private final TaskManager taskManager;
    private final BufferedReader in;
    private final PrintStream out;
    private final Runnable onExitRequested;

    private final Object outputLock = new Object();
    private final AtomicBoolean eventsEnabled = new AtomicBoolean(true);
    private final AtomicBoolean streamAllEnabled = new AtomicBoolean(false);
    private final Set<String> streamedTaskIds = ConcurrentHashMap.newKeySet();
    private final AtomicBoolean running = new AtomicBoolean(false);
    private volatile boolean waitingForInput = false;

    public OperatorConsole(
            ServerConfig config,
            NodeRegistry nodeRegistry,
            TaskRepository taskRepository,
            TaskManager taskManager,
            Runnable onExitRequested
    ) {
        this(
                config,
                nodeRegistry,
                taskRepository,
                taskManager,
                new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8)),
                System.out,
                onExitRequested
        );
    }

    public OperatorConsole(
            ServerConfig config,
            NodeRegistry nodeRegistry,
            TaskRepository taskRepository,
            TaskManager taskManager,
            BufferedReader in,
            PrintStream out,
            Runnable onExitRequested
    ) {
        this.config = Objects.requireNonNull(config, "config must not be null");
        this.nodeRegistry = Objects.requireNonNull(nodeRegistry, "nodeRegistry must not be null");
        this.taskRepository = Objects.requireNonNull(taskRepository, "taskRepository must not be null");
        this.taskManager = Objects.requireNonNull(taskManager, "taskManager must not be null");
        this.in = Objects.requireNonNull(in, "in must not be null");
        this.out = Objects.requireNonNull(out, "out must not be null");
        this.onExitRequested = onExitRequested;
    }

    /**
     * Runs the interactive read-eval-print loop on the calling thread until {@code exit},
     * {@link #stop()}, or EOF on input.
     */
    public void run() {
        if (!running.compareAndSet(false, true)) {
            return;
        }
        printBanner();
        try {
            while (running.get()) {
                synchronized (outputLock) {
                    out.print(PROMPT);
                    out.flush();
                    waitingForInput = true;
                }

                String line = in.readLine();
                waitingForInput = false;

                if (line == null) {
                    // Input stream closed (EOF)
                    break;
                }
                if (!executeLine(line)) {
                    break;
                }
            }
        } catch (IOException ex) {
            if (running.get()) {
                println("Console I/O error: " + ex.getMessage());
            }
        } finally {
            waitingForInput = false;
            running.set(false);
            if (onExitRequested != null) {
                onExitRequested.run();
            }
        }
    }

    public void stop() {
        running.set(false);
    }

    public boolean isEventsEnabled() {
        return eventsEnabled.get();
    }

    public void setEventsEnabled(boolean enabled) {
        eventsEnabled.set(enabled);
    }

    public boolean isStreamAllEnabled() {
        return streamAllEnabled.get();
    }

    public void setStreamAllEnabled(boolean enabled) {
        streamAllEnabled.set(enabled);
    }

    /**
     * Parses and executes a single CLI command line.
     *
     * @return {@code true} to keep running the console loop, {@code false} if {@code exit}/{@code quit} was requested.
     */
    public boolean executeLine(String rawLine) {
        if (rawLine == null || rawLine.isBlank()) {
            return true;
        }
        try {
            List<String> tokens = CommandParser.tokenize(rawLine);
            if (tokens.isEmpty()) {
                return true;
            }
            String cmd = tokens.get(0).toLowerCase(Locale.ROOT);
            List<String> args = tokens.size() > 1 ? tokens.subList(1, tokens.size()) : List.of();

            return switch (cmd) {
                case "help", "?" -> {
                    handleHelp();
                    yield true;
                }
                case "nodes" -> {
                    handleNodes();
                    yield true;
                }
                case "run" -> {
                    handleRun(args);
                    yield true;
                }
                case "tasks" -> {
                    handleTasks(args);
                    yield true;
                }
                case "task" -> {
                    handleTaskDetail(args);
                    yield true;
                }
                case "output" -> {
                    handleOutput(args);
                    yield true;
                }
                case "cancel" -> {
                    handleCancel(args);
                    yield true;
                }
                case "save" -> {
                    handleSave(args);
                    yield true;
                }
                case "events" -> {
                    handleEvents(args);
                    yield true;
                }
                case "stream" -> {
                    handleStream(args);
                    yield true;
                }
                case "exit", "quit" -> {
                    println("Shutting down server...");
                    yield false;
                }
                default -> {
                    println("Unknown command: '" + cmd + "'. Type 'help' to see available commands.");
                    yield true;
                }
            };
        } catch (IllegalArgumentException ex) {
            println("Error: " + ex.getMessage());
            return true;
        } catch (Exception ex) {
            println("Unexpected error while executing command: " + ex.getMessage());
            return true;
        }
    }

    private void printBanner() {
        synchronized (outputLock) {
            out.println("=========================================================================");
            out.println("  PSR Distributed Application Launcher - Server Operator Console");
            out.printf("  Listening on %s:%d | Results: %s | Events: %s%n",
                    config.bindHost(),
                    config.port(),
                    config.resultsDir(),
                    eventsEnabled.get() ? "ON" : "OFF");
            if (config.logFile() != null) {
                out.printf("  Server log file: %s%n", config.logFile());
            }
            out.println("  Type 'help' for a list of commands, or 'exit' to stop the server.");
            out.println("=========================================================================");
            out.flush();
        }
    }

    private void handleHelp() {
        println("""
                Available commands:
                  help
                      Show this command reference.
                  nodes
                      List all registered execution nodes with status, slots, CPU, and heartbeat age.
                  run <node|n1,n2|all|auto> [--timeout 30s] [--shell] [--stream] [--file <path>]... [--cwd <dir>] [--env K=V] <cmd> [args...]
                      Submit a task to a specific node, comma-separated list, all ACTIVE nodes, or least-loaded ('auto').
                      Use --file <path> (repeatable) to upload local files in chunks with SHA-256 caching on agents.
                      Placeholders {{file}}, {{file:<name>}}, and {{workdir}} are resolved on the remote node.
                      Examples:
                        run node-1 java -version
                        run all --shell --timeout 10s "echo hello && hostname"
                        run auto --shell --stream "ping -n 3 127.0.0.1"
                        run all --file scripts/PrimeWorker.java java PrimeWorker.java 1 1000000
                  tasks [--node <nodeId>] [--status <STATUS>]
                      List tasks, optionally filtered by node ID and/or status.
                  task <taskId>
                      Show full metadata, timings, exit code, and stdout/stderr preview for a task.
                  output <taskId> [--err]
                      Print complete stdout (default) or stderr (--err) collected for a task.
                  cancel <taskId> [reason...]
                      Cancel a queued or currently running task.
                  save [taskId|all]
                      Save a single task result or all task results to the results directory.
                  events [on|off]
                      Show or toggle asynchronous real-time [EVENT] notifications.
                  stream [on|off|<taskId>]
                      Show or toggle live stdout/stderr streaming for running tasks.
                  exit | quit
                      Gracefully disconnect all agents and shut down the server.""");
    }

    private void handleNodes() {
        List<NodeEntry> nodes = nodeRegistry.listAll();
        if (nodes.isEmpty()) {
            println("No execution nodes registered yet.");
            return;
        }

        long now = System.currentTimeMillis();
        List<String> headers = List.of("ID", "HOST", "IP", "OS", "STATUS", "SLOTS", "CPU", "LAST HEARTBEAT");
        List<List<String>> rows = new ArrayList<>(nodes.size());

        for (NodeEntry node : nodes) {
            NodeInfo info = node.nodeInfo();
            int maxSlots = info.maxConcurrentTasks();
            int busySlots = Math.max(0, Math.min(maxSlots, maxSlots - node.freeSlots()));
            String slots = busySlots + "/" + maxSlots;
            String cpu = node.systemCpuLoad() >= 0
                    ? String.format(Locale.ROOT, "%.1f%%", node.systemCpuLoad())
                    : "N/A";
            String hbAge = TableFormatter.formatAge(node.lastHeartbeatEpochMs(), now);

            rows.add(List.of(
                    node.nodeId(),
                    TableFormatter.truncate(info.hostname(), 20),
                    info.ipAddress(),
                    TableFormatter.truncate(info.osName(), 22),
                    node.status().name(),
                    slots,
                    cpu,
                    hbAge
            ));
        }
        printBlock(TableFormatter.format(headers, rows));
    }

    private void handleRun(List<String> args) {
        CommandParser.ParsedRunCommand parsed = CommandParser.parseRunArguments(args);
        TaskManager.SubmissionOutcome outcome = taskManager.submit(new TaskManager.SubmissionRequest(
                parsed.targetExpression(),
                parsed.command(),
                parsed.commandArgs(),
                parsed.useShell(),
                parsed.workingDir(),
                parsed.env(),
                parsed.timeoutMsOverride(),
                parsed.files()
        ));

        if (!outcome.accepted()) {
            println("Submission rejected: " + outcome.errorMessage());
            return;
        }

        StringBuilder sb = new StringBuilder();
        if (outcome.jobId() != null) {
            sb.append("Submitted group job ").append(outcome.jobId())
              .append(" (").append(outcome.tasks().size()).append(" tasks):").append(System.lineSeparator());
        }
        for (TaskEntry task : outcome.tasks()) {
            if (parsed.streamOutput()) {
                streamedTaskIds.add(task.taskId());
            }
            sb.append(String.format("  %s -> %s [%s]%s%n",
                    task.taskId(),
                    task.nodeId(),
                    task.status(),
                    parsed.streamOutput() ? " (streaming)" : ""));
        }
        printBlock(sb.toString());
    }

    private void handleTasks(List<String> args) {
        CommandParser.ParsedTasksFilter filter = CommandParser.parseTasksFilter(args);
        List<TaskEntry> tasks = taskRepository.listFiltered(filter.nodeId(), filter.status());
        if (tasks.isEmpty()) {
            println("No tasks found matching the given criteria.");
            return;
        }

        List<String> headers = List.of("TASK_ID", "JOB_ID", "NODE", "STATUS", "EXIT", "DURATION", "COMMAND");
        List<List<String>> rows = new ArrayList<>(tasks.size());

        for (TaskEntry task : tasks) {
            TaskResult result = task.result();
            String exitStr = "-";
            if (result != null && result.exitCode() != null) {
                int code = result.exitCode();
                exitStr = (code == 0) ? "0" : code + " (!)";
            }
            String durationStr = task.startedAtEpochMs() > 0
                    ? TableFormatter.formatDuration(task.durationMs())
                    : "-";
            String fullCmd = formatFullCommand(task.spec());

            rows.add(List.of(
                    task.taskId(),
                    task.jobId() != null ? task.jobId() : "-",
                    task.nodeId(),
                    task.status().name(),
                    exitStr,
                    durationStr,
                    TableFormatter.truncate(fullCmd, 44)
            ));
        }
        printBlock(TableFormatter.format(headers, rows));
    }

    private void handleTaskDetail(List<String> args) {
        if (args.size() != 1) {
            throw new IllegalArgumentException("Usage: task <taskId>");
        }
        TaskEntry entry = requireTask(args.get(0));
        TaskSpec spec = entry.spec();
        TaskResult result = entry.result();

        StringBuilder sb = new StringBuilder();
        sb.append("=== Task Details: ").append(entry.taskId()).append(" ===").append(System.lineSeparator());
        if (entry.jobId() != null) {
            sb.append("  Job ID:      ").append(entry.jobId()).append(System.lineSeparator());
        }
        sb.append("  Node ID:     ").append(entry.nodeId()).append(System.lineSeparator());
        sb.append("  Status:      ").append(entry.status()).append(System.lineSeparator());
        if (result != null && result.exitCode() != null) {
            int code = result.exitCode();
            sb.append("  Exit Code:   ").append(code == 0 ? "0" : code + " (non-zero)").append(System.lineSeparator());
        } else {
            sb.append("  Exit Code:   N/A").append(System.lineSeparator());
        }
        sb.append("  PID:         ").append(entry.pid() != null ? entry.pid() : "N/A").append(System.lineSeparator());
        sb.append("  Duration:    ").append(TableFormatter.formatDuration(entry.durationMs())).append(System.lineSeparator());
        sb.append("  Command:     ").append(formatFullCommand(spec))
          .append(" (shell=").append(spec.useShell()).append(")").append(System.lineSeparator());
        if (spec.workingDir() != null && !spec.workingDir().isBlank()) {
            sb.append("  Working Dir: ").append(spec.workingDir()).append(System.lineSeparator());
        }
        if (!spec.files().isEmpty()) {
            sb.append("  Files:       ");
            for (int i = 0; i < spec.files().size(); i++) {
                FileReference f = spec.files().get(i);
                if (i > 0) {
                    sb.append(", ");
                }
                sb.append(f.fileName()).append(" (").append(f.sizeBytes()).append(" B, sha256=")
                  .append(f.shortHash()).append(")");
            }
            sb.append(System.lineSeparator());
        }
        sb.append("  Timeout:     ").append(TableFormatter.formatDuration(spec.timeoutMs())).append(System.lineSeparator());
        sb.append("  Created At:  ").append(formatTimestamp(entry.createdAtEpochMs())).append(System.lineSeparator());
        sb.append("  Started At:  ").append(formatTimestamp(entry.startedAtEpochMs())).append(System.lineSeparator());
        sb.append("  Finished At: ").append(formatTimestamp(entry.finishedAtEpochMs())).append(System.lineSeparator());
        if (entry.statusReason() != null && !entry.statusReason().isBlank()) {
            sb.append("  Note/Error:  ").append(entry.statusReason()).append(System.lineSeparator());
        }
        if (result != null && result.outputTruncated()) {
            sb.append("  Truncated:   YES (exceeded ").append(spec.maxOutputBytes()).append(" bytes)").append(System.lineSeparator());
        }

        if (result != null) {
            appendPreview(sb, "STDOUT", result.stdout(), entry.taskId(), false);
            appendPreview(sb, "STDERR", result.stderr(), entry.taskId(), true);
        } else {
            sb.append("  Output:      (not available yet)").append(System.lineSeparator());
        }

        printBlock(sb.toString());
    }

    private void handleOutput(List<String> args) {
        if (args.isEmpty() || args.size() > 2) {
            throw new IllegalArgumentException("Usage: output <taskId> [--err]");
        }
        String taskId = null;
        boolean showErr = false;
        for (String arg : args) {
            if ("--err".equalsIgnoreCase(arg) || "--stderr".equalsIgnoreCase(arg)) {
                showErr = true;
            } else if (taskId == null) {
                taskId = arg;
            } else {
                throw new IllegalArgumentException("Unexpected argument for 'output': " + arg);
            }
        }
        if (taskId == null) {
            throw new IllegalArgumentException("Usage: output <taskId> [--err]");
        }

        TaskEntry entry = requireTask(taskId);
        TaskResult result = entry.result();
        if (result == null) {
            println("Task " + entry.taskId() + " has no collected output yet (status: " + entry.status() + ").");
            return;
        }

        String label = showErr ? "STDERR" : "STDOUT";
        String content = showErr ? result.stderr() : result.stdout();

        StringBuilder sb = new StringBuilder();
        sb.append("=== ").append(label).append(" for ").append(entry.taskId())
          .append(" (node=").append(entry.nodeId())
          .append(", status=").append(entry.status())
          .append(", exitCode=").append(result.exitCode() != null ? result.exitCode() : "N/A")
          .append(") ===").append(System.lineSeparator());
        if (result.outputTruncated()) {
            sb.append("[WARNING] Output was truncated at ")
              .append(entry.spec().maxOutputBytes()).append(" bytes.").append(System.lineSeparator());
        }
        if (content.isEmpty()) {
            sb.append("(empty)").append(System.lineSeparator());
        } else {
            sb.append(content);
            if (!content.endsWith("\n")) {
                sb.append(System.lineSeparator());
            }
        }
        printBlock(sb.toString());
    }

    private void handleCancel(List<String> args) {
        if (args.isEmpty()) {
            throw new IllegalArgumentException("Usage: cancel <taskId> [reason...]");
        }
        String taskId = args.get(0);
        String reason = args.size() > 1 ? String.join(" ", args.subList(1, args.size())) : null;
        TaskManager.CancelOutcome outcome = taskManager.cancelTask(taskId, reason);
        println(outcome.message());
    }

    private void handleSave(List<String> args) {
        if (args.size() > 1) {
            throw new IllegalArgumentException("Usage: save [taskId|all]");
        }
        if (args.isEmpty() || "all".equalsIgnoreCase(args.get(0))) {
            int count = taskManager.saveAllResults();
            println("Saved " + count + " task result(s) to " + taskManager.resultStore().resultsDir().toAbsolutePath());
            return;
        }
        String taskId = args.get(0);
        try {
            ResultStore.SavedFiles saved = taskManager.saveTaskResult(taskId);
            println("Saved result for " + taskId + ":");
            println("  JSON: " + saved.jsonFile().toAbsolutePath());
            println("  LOG:  " + saved.logFile().toAbsolutePath());
        } catch (IOException ex) {
            println("Failed to save result for " + taskId + ": " + ex.getMessage());
        }
    }

    private void handleEvents(List<String> args) {
        if (args.isEmpty()) {
            println("Real-time event notifications are currently " + (eventsEnabled.get() ? "ON" : "OFF") + ".");
            return;
        }
        if (args.size() != 1) {
            throw new IllegalArgumentException("Usage: events [on|off]");
        }
        String mode = args.get(0).toLowerCase(Locale.ROOT);
        switch (mode) {
            case "on" -> {
                eventsEnabled.set(true);
                println("Real-time event notifications enabled.");
            }
            case "off" -> {
                eventsEnabled.set(false);
                println("Real-time event notifications disabled.");
            }
            default -> throw new IllegalArgumentException("Usage: events [on|off]");
        }
    }

    private void handleStream(List<String> args) {
        if (args.isEmpty()) {
            if (streamAllEnabled.get()) {
                println("Live output streaming is currently ON (all tasks).");
            } else if (!streamedTaskIds.isEmpty()) {
                println("Live output streaming is ON for task(s): " + String.join(", ", streamedTaskIds));
            } else {
                println("Live output streaming is currently OFF.");
            }
            return;
        }
        if (args.size() != 1) {
            throw new IllegalArgumentException("Usage: stream [on|off|<taskId>]");
        }
        String arg = args.get(0);
        if ("on".equalsIgnoreCase(arg)) {
            streamAllEnabled.set(true);
            println("Live output streaming enabled for all tasks.");
        } else if ("off".equalsIgnoreCase(arg)) {
            streamAllEnabled.set(false);
            streamedTaskIds.clear();
            println("Live output streaming disabled.");
        } else {
            TaskEntry task = requireTask(arg);
            streamedTaskIds.add(task.taskId());
            println("Live output streaming enabled for task " + task.taskId() + ".");
        }
    }

    // --- NodeEventListener callbacks ---

    @Override
    public void onNodeRegistered(NodeEntry entry, boolean isReconnect) {
        NodeInfo info = entry.nodeInfo();
        emitEvent(String.format("Node %s %s (%s, ip=%s, os=%s, slots=%d, epoch=%d)",
                entry.nodeId(),
                isReconnect ? "reconnected" : "registered",
                info.hostname(),
                info.ipAddress(),
                info.osName(),
                info.maxConcurrentTasks(),
                entry.sessionEpoch()));
    }

    @Override
    public void onNodeSuspected(NodeEntry entry, long silenceDurationMs) {
        emitEvent(String.format("Node %s marked SUSPECTED (no heartbeat for %s)",
                entry.nodeId(),
                TableFormatter.formatDuration(silenceDurationMs)));
    }

    @Override
    public void onNodeRecovered(NodeEntry entry) {
        emitEvent(String.format("Node %s recovered to ACTIVE", entry.nodeId()));
    }

    @Override
    public void onNodeOffline(NodeEntry entry, String reason) {
        emitEvent(String.format("Node %s went OFFLINE (%s)", entry.nodeId(), reason));
    }

    @Override
    public void onNodeDisconnected(NodeEntry entry, String reason) {
        emitEvent(String.format("Node %s disconnected gracefully (%s)", entry.nodeId(), reason));
    }

    // --- TaskEventListener callbacks ---

    @Override
    public void onFileTransferCompleted(TaskEntry entry, FileTransferService.TransferSummary summary) {
        emitEvent(String.format("Files ready for %s on %s (uploaded=%d [%d B], cacheHits=%d, %s)",
                entry.taskId(),
                entry.nodeId(),
                summary.uploadedFiles(),
                summary.bytesUploaded(),
                summary.cacheHits(),
                TableFormatter.formatDuration(summary.durationMs())));
    }

    @Override
    public void onTaskStarted(TaskEntry entry) {
        emitEvent(String.format("Task %s started on %s (pid=%s)",
                entry.taskId(),
                entry.nodeId(),
                entry.pid() != null ? entry.pid() : "N/A"));
    }

    @Override
    public void onTaskFinished(TaskEntry entry) {
        streamedTaskIds.remove(entry.taskId());
        TaskResult result = entry.result();
        String exitInfo = (result != null && result.exitCode() != null)
                ? ", exitCode=" + result.exitCode()
                : "";
        emitEvent(String.format("Task %s on %s finished (%s%s, %s)",
                entry.taskId(),
                entry.nodeId(),
                entry.status(),
                exitInfo,
                TableFormatter.formatDuration(entry.durationMs())));
    }

    @Override
    public void onTaskOutputChunk(TaskEntry entry, TaskOutputChunkMessage chunk) {
        if (!streamAllEnabled.get() && !streamedTaskIds.contains(entry.taskId())) {
            return;
        }
        String text = chunk.chunk();
        if (text == null || text.isEmpty()) {
            return;
        }
        String tag = (chunk.streamType() == OutputStreamType.STDERR ? "ERR" : "OUT");
        String prefix = String.format("[%s %s@%s] ", tag, entry.taskId(), entry.nodeId());
        String normalized = text.replace("\r\n", "\n").replace('\r', '\n');
        String[] lines = normalized.split("\n", -1);

        synchronized (outputLock) {
            if (waitingForInput) {
                out.println();
            }
            for (int i = 0; i < lines.length; i++) {
                // Skip trailing empty element created by split when chunk ends with '\n'
                if (i == lines.length - 1 && lines[i].isEmpty()) {
                    continue;
                }
                out.print(prefix);
                out.println(lines[i]);
            }
            if (waitingForInput) {
                out.print(PROMPT);
            }
            out.flush();
        }
    }

    @Override
    public void onTaskRejected(TaskEntry entry) {
        emitEvent(String.format("Task %s rejected by %s (%s)",
                entry.taskId(),
                entry.nodeId(),
                entry.statusReason() != null ? entry.statusReason() : "unknown reason"));
    }

    @Override
    public void onTaskLost(TaskEntry entry) {
        emitEvent(String.format("Task %s on %s marked LOST (%s)",
                entry.taskId(),
                entry.nodeId(),
                entry.statusReason() != null ? entry.statusReason() : "node unavailable"));
    }

    // --- Output helpers ---

    private void emitEvent(String message) {
        if (!eventsEnabled.get()) {
            return;
        }
        synchronized (outputLock) {
            if (waitingForInput) {
                out.println();
                out.println("[EVENT] " + message);
                out.print(PROMPT);
            } else {
                out.println("[EVENT] " + message);
            }
            out.flush();
        }
    }

    private void println(String text) {
        synchronized (outputLock) {
            out.println(text);
            out.flush();
        }
    }

    private void printBlock(String block) {
        synchronized (outputLock) {
            out.print(block);
            out.flush();
        }
    }

    private TaskEntry requireTask(String taskId) {
        Optional<TaskEntry> maybe = taskRepository.findById(taskId);
        if (maybe.isEmpty()) {
            throw new IllegalArgumentException("Task not found: " + taskId);
        }
        return maybe.get();
    }

    private static String formatFullCommand(TaskSpec spec) {
        if (spec.args().isEmpty()) {
            return spec.command();
        }
        return spec.command() + " " + String.join(" ", spec.args());
    }

    private static String formatTimestamp(long epochMs) {
        return epochMs > 0 ? Instant.ofEpochMilli(epochMs).toString() : "-";
    }

    private static void appendPreview(StringBuilder sb, String label, String content, String taskId, boolean isErr) {
        if (content == null || content.isEmpty()) {
            sb.append("  ").append(label).append(":      (empty)").append(System.lineSeparator());
            return;
        }
        String normalized = content.replace("\r\n", "\n").replace('\r', '\n');
        String[] lines = normalized.split("\n", -1);
        int limitLines = Math.min(lines.length, PREVIEW_MAX_LINES);
        StringBuilder preview = new StringBuilder();
        boolean clipped = lines.length > PREVIEW_MAX_LINES;
        for (int i = 0; i < limitLines; i++) {
            if (preview.length() + lines[i].length() > PREVIEW_MAX_CHARS) {
                int remaining = Math.max(0, PREVIEW_MAX_CHARS - preview.length());
                preview.append("    ").append(lines[i], 0, remaining).append("...").append(System.lineSeparator());
                clipped = true;
                break;
            }
            preview.append("    ").append(lines[i]).append(System.lineSeparator());
        }
        sb.append("  ").append(label).append(" preview:").append(System.lineSeparator());
        sb.append(preview);
        if (clipped) {
            sb.append("    ... (use 'output ").append(taskId).append(isErr ? " --err" : "")
              .append("' to view full ").append(label.toLowerCase(Locale.ROOT)).append(")")
              .append(System.lineSeparator());
        }
    }
}

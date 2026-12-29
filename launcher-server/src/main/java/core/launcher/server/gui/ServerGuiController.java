package core.launcher.server.gui;

import core.launcher.common.model.NodeInfo;
import core.launcher.common.model.NodeStatus;
import core.launcher.common.model.OutputStreamType;
import core.launcher.common.model.TaskResult;
import core.launcher.common.protocol.TaskOutputChunkMessage;
import core.launcher.server.ServerConfig;
import core.launcher.server.console.CommandParser;
import core.launcher.server.console.TableFormatter;
import core.launcher.server.files.FileTransferService;
import core.launcher.server.registry.NodeEntry;
import core.launcher.server.registry.NodeEventListener;
import core.launcher.server.registry.NodeRegistry;
import core.launcher.server.results.ResultStore;
import core.launcher.server.tasks.TaskEntry;
import core.launcher.server.tasks.TaskEventListener;
import core.launcher.server.tasks.TaskManager;
import core.launcher.server.tasks.TaskRepository;

import javax.swing.SwingUtilities;
import java.io.IOException;
import java.nio.file.Path;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Thread-safe bridge between server domain services ({@link NodeRegistry}, {@link TaskManager})
 * and the Swing EDT. Buffers live stdout/stderr chunks and file-transfer summaries per task
 * so the GUI can display real-time progress without polling the network.
 */
public final class ServerGuiController implements NodeEventListener, TaskEventListener {

    private static final DateTimeFormatter TIME_FMT = DateTimeFormatter.ofPattern("HH:mm:ss");
    private static final int MAX_LIVE_BUFFER_CHARS = 512_000;

    public interface GuiViewListener {
        default void onNodesChanged() {
        }

        default void onTasksChanged(String focusTaskId) {
        }

        default void onTaskOutputAppended(String taskId, OutputStreamType streamType, String chunk) {
        }

        default void onEventLogged(String formattedLine) {
        }
    }

    private final ServerConfig config;
    private final NodeRegistry nodeRegistry;
    private final TaskRepository taskRepository;
    private final TaskManager taskManager;
    private final Runnable onShutdownRequested;

    private final List<GuiViewListener> viewListeners = new CopyOnWriteArrayList<>();
    private final Map<String, StringBuilder> liveStdout = new ConcurrentHashMap<>();
    private final Map<String, StringBuilder> liveStderr = new ConcurrentHashMap<>();
    private final Map<String, FileTransferService.TransferSummary> transferSummaries = new ConcurrentHashMap<>();

    public ServerGuiController(
            ServerConfig config,
            NodeRegistry nodeRegistry,
            TaskRepository taskRepository,
            TaskManager taskManager,
            Runnable onShutdownRequested
    ) {
        this.config = Objects.requireNonNull(config, "config must not be null");
        this.nodeRegistry = Objects.requireNonNull(nodeRegistry, "nodeRegistry must not be null");
        this.taskRepository = Objects.requireNonNull(taskRepository, "taskRepository must not be null");
        this.taskManager = Objects.requireNonNull(taskManager, "taskManager must not be null");
        this.onShutdownRequested = onShutdownRequested;
    }

    public void addViewListener(GuiViewListener listener) {
        viewListeners.add(Objects.requireNonNull(listener, "listener must not be null"));
    }

    public ServerConfig config() {
        return config;
    }

    public List<NodeEntry> listNodes() {
        return nodeRegistry.listAll();
    }

    public List<TaskEntry> listTasks() {
        return taskRepository.listAll();
    }

    public Optional<TaskEntry> findTask(String taskId) {
        return taskRepository.findById(taskId);
    }

    public long activeNodeCount() {
        return nodeRegistry.listAll().stream().filter(n -> n.status() == NodeStatus.ACTIVE).count();
    }

    public long runningTaskCount() {
        return taskRepository.listAll().stream().filter(TaskEntry::isInFlight).count();
    }

    public TaskManager.SubmissionOutcome submitTask(
            String targetExpression,
            String rawCommandLine,
            boolean useShell,
            String timeoutText,
            String workingDir,
            String envText,
            List<Path> files
    ) {
        if (targetExpression == null || targetExpression.isBlank()) {
            return TaskManager.SubmissionOutcome.rejected("Select a target node (auto, all, or node ID).");
        }
        if (rawCommandLine == null || rawCommandLine.isBlank()) {
            return TaskManager.SubmissionOutcome.rejected("Enter a command to run.");
        }

        String command;
        List<String> commandArgs;
        if (useShell) {
            command = rawCommandLine.trim();
            commandArgs = List.of();
        } else {
            try {
                List<String> tokens = CommandParser.tokenize(rawCommandLine);
                if (tokens.isEmpty()) {
                    return TaskManager.SubmissionOutcome.rejected("Enter a command to run.");
                }
                command = tokens.get(0);
                commandArgs = tokens.size() > 1 ? List.copyOf(tokens.subList(1, tokens.size())) : List.of();
            } catch (IllegalArgumentException ex) {
                return TaskManager.SubmissionOutcome.rejected(ex.getMessage());
            }
        }

        Long timeoutMs = null;
        if (timeoutText != null && !timeoutText.isBlank()) {
            try {
                long parsed = core.launcher.common.config.CliArgs.parseDurationMs(timeoutText.trim());
                if (parsed <= 0) {
                    return TaskManager.SubmissionOutcome.rejected("Timeout must be positive (e.g. 30s, 500ms).");
                }
                timeoutMs = parsed;
            } catch (IllegalArgumentException ex) {
                return TaskManager.SubmissionOutcome.rejected(ex.getMessage());
            }
        }

        Map<String, String> env;
        try {
            env = parseEnvPairs(envText);
        } catch (IllegalArgumentException ex) {
            return TaskManager.SubmissionOutcome.rejected(ex.getMessage());
        }

        String effectiveWorkingDir = (workingDir == null || workingDir.isBlank()) ? null : workingDir.trim();
        return taskManager.submit(new TaskManager.SubmissionRequest(
                targetExpression.trim(),
                command,
                commandArgs,
                useShell,
                effectiveWorkingDir,
                env,
                timeoutMs,
                files != null ? files : List.of()
        ));
    }

    public TaskManager.CancelOutcome cancelTask(String taskId) {
        TaskManager.CancelOutcome outcome = taskManager.cancelTask(taskId, "Cancelled from GUI");
        emitLog("Cancel " + taskId + ": " + outcome.message());
        return outcome;
    }

    public ResultStore.SavedFiles saveTaskResult(String taskId) throws IOException {
        ResultStore.SavedFiles saved = taskManager.saveTaskResult(taskId);
        emitLog("Saved " + taskId + " to " + saved.jsonFile().getFileName());
        return saved;
    }

    public int saveAllResults() {
        int count = taskManager.saveAllResults();
        emitLog("Saved " + count + " task result(s) to " + taskManager.resultStore().resultsDir().toAbsolutePath());
        return count;
    }

    public String getStdout(String taskId) {
        Optional<TaskEntry> entry = taskRepository.findById(taskId);
        if (entry.isPresent() && entry.get().result() != null) {
            return entry.get().result().stdout();
        }
        StringBuilder sb = liveStdout.get(taskId);
        if (sb == null) {
            return "";
        }
        synchronized (sb) {
            return sb.toString();
        }
    }

    public String getStderr(String taskId) {
        Optional<TaskEntry> entry = taskRepository.findById(taskId);
        if (entry.isPresent() && entry.get().result() != null) {
            return entry.get().result().stderr();
        }
        StringBuilder sb = liveStderr.get(taskId);
        if (sb == null) {
            return "";
        }
        synchronized (sb) {
            return sb.toString();
        }
    }

    public Optional<FileTransferService.TransferSummary> transferSummary(String taskId) {
        return Optional.ofNullable(transferSummaries.get(taskId));
    }

    public void requestShutdown() {
        if (onShutdownRequested != null) {
            onShutdownRequested.run();
        }
    }

    private static Map<String, String> parseEnvPairs(String envText) {
        if (envText == null || envText.isBlank()) {
            return Map.of();
        }
        Map<String, String> env = new LinkedHashMap<>();
        String[] parts = envText.split("[;\\n]");
        for (String raw : parts) {
            String trimmed = raw.trim();
            if (trimmed.isEmpty()) {
                continue;
            }
            int eq = trimmed.indexOf('=');
            if (eq <= 0) {
                throw new IllegalArgumentException("Invalid Env entry '" + trimmed + "' (use KEY=VALUE; KEY2=VALUE2).");
            }
            String k = trimmed.substring(0, eq).trim();
            String v = trimmed.substring(eq + 1);
            if (k.isEmpty()) {
                throw new IllegalArgumentException("Environment variable name must not be blank.");
            }
            env.put(k, v);
        }
        return Collections.unmodifiableMap(env);
    }

    // --- NodeEventListener ---

    @Override
    public void onNodeRegistered(NodeEntry entry, boolean isReconnect) {
        NodeInfo info = entry.nodeInfo();
        emitLog(String.format("%s %s (%s, %d slots)",
                entry.nodeId(),
                isReconnect ? "reconnected" : "registered",
                info.osName(),
                info.maxConcurrentTasks()));
        notifyNodesChanged();
    }

    @Override
    public void onNodeSuspected(NodeEntry entry, long silenceDurationMs) {
        emitLog(entry.nodeId() + " suspected (no heartbeat for " + TableFormatter.formatDuration(silenceDurationMs) + ")");
        notifyNodesChanged();
    }

    @Override
    public void onNodeRecovered(NodeEntry entry) {
        emitLog(entry.nodeId() + " recovered");
        notifyNodesChanged();
    }

    @Override
    public void onNodeOffline(NodeEntry entry, String reason) {
        emitLog(entry.nodeId() + " offline (" + reason + ")");
        notifyNodesChanged();
    }

    @Override
    public void onNodeDisconnected(NodeEntry entry, String reason) {
        emitLog(entry.nodeId() + " disconnected (" + reason + ")");
        notifyNodesChanged();
    }

    // --- TaskEventListener ---

    @Override
    public void onTaskSubmitted(TaskEntry entry) {
        liveStdout.put(entry.taskId(), new StringBuilder());
        liveStderr.put(entry.taskId(), new StringBuilder());
        notifyTasksChanged(entry.taskId());
        notifyNodesChanged();
    }

    @Override
    public void onTaskDispatched(TaskEntry entry) {
        notifyTasksChanged(null);
        notifyNodesChanged();
    }

    @Override
    public void onFileTransferCompleted(TaskEntry entry, FileTransferService.TransferSummary summary) {
        transferSummaries.put(entry.taskId(), summary);
        String detail;
        if (summary.uploadedFiles() == 0 && summary.cacheHits() > 0) {
            detail = summary.cacheHits() + " cache hit (0 B)";
        } else {
            detail = String.format("%d uploaded (%s), %d cache hit",
                    summary.uploadedFiles(),
                    MinimalTheme.formatBytes(summary.bytesUploaded()),
                    summary.cacheHits());
        }
        emitLog(entry.taskId() + " -> " + entry.nodeId() + " files ready: " + detail);
        notifyTasksChanged(null);
    }

    @Override
    public void onTaskStarted(TaskEntry entry) {
        emitLog(entry.taskId() + " started on " + entry.nodeId()
                + (entry.pid() != null ? " (pid " + entry.pid() + ")" : ""));
        notifyTasksChanged(null);
        notifyNodesChanged();
    }

    @Override
    public void onTaskOutputChunk(TaskEntry entry, TaskOutputChunkMessage chunk) {
        if (chunk == null || chunk.chunk() == null || chunk.chunk().isEmpty()) {
            return;
        }
        String taskId = entry.taskId();
        Map<String, StringBuilder> targetMap =
                chunk.streamType() == OutputStreamType.STDERR ? liveStderr : liveStdout;
        StringBuilder sb = targetMap.computeIfAbsent(taskId, k -> new StringBuilder());
        synchronized (sb) {
            if (sb.length() < MAX_LIVE_BUFFER_CHARS) {
                sb.append(chunk.chunk());
            }
        }
        runOnEdt(() -> {
            for (GuiViewListener l : viewListeners) {
                l.onTaskOutputAppended(taskId, chunk.streamType(), chunk.chunk());
            }
        });
    }

    @Override
    public void onTaskFinished(TaskEntry entry) {
        TaskResult result = entry.result();
        String exitPart = (result != null && result.exitCode() != null)
                ? ", exit " + result.exitCode()
                : "";
        emitLog(String.format("%s finished on %s (%s%s, %s)",
                entry.taskId(),
                entry.nodeId(),
                entry.status(),
                exitPart,
                TableFormatter.formatDuration(entry.durationMs())));
        notifyTasksChanged(null);
        notifyNodesChanged();
    }

    @Override
    public void onTaskRejected(TaskEntry entry) {
        emitLog(entry.taskId() + " rejected by " + entry.nodeId() + ": " + entry.statusReason());
        notifyTasksChanged(null);
        notifyNodesChanged();
    }

    @Override
    public void onTaskLost(TaskEntry entry) {
        emitLog(entry.taskId() + " marked LOST on " + entry.nodeId());
        notifyTasksChanged(null);
        notifyNodesChanged();
    }

    private void notifyNodesChanged() {
        runOnEdt(() -> {
            for (GuiViewListener l : viewListeners) {
                l.onNodesChanged();
            }
        });
    }

    private void notifyTasksChanged(String focusTaskId) {
        runOnEdt(() -> {
            for (GuiViewListener l : viewListeners) {
                l.onTasksChanged(focusTaskId);
            }
        });
    }

    private void emitLog(String message) {
        String stamped = LocalTime.now().format(TIME_FMT) + "  " + message;
        runOnEdt(() -> {
            for (GuiViewListener l : viewListeners) {
                l.onEventLogged(stamped);
            }
        });
    }

    private static void runOnEdt(Runnable action) {
        if (SwingUtilities.isEventDispatchThread()) {
            action.run();
        } else {
            SwingUtilities.invokeLater(action);
        }
    }
}

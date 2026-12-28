package core.launcher.agent.exec;

import core.launcher.agent.AgentConfig;
import core.launcher.agent.files.AgentFileCache;
import core.launcher.agent.net.AgentSessionListener;
import core.launcher.agent.net.ServerConnectionManager;
import core.launcher.common.model.FileReference;
import core.launcher.common.model.TaskResult;
import core.launcher.common.model.TaskSpec;
import core.launcher.common.model.TaskStatus;
import core.launcher.common.protocol.CancelTaskMessage;
import core.launcher.common.protocol.Message;
import core.launcher.common.protocol.RunTaskMessage;
import core.launcher.common.protocol.TaskAcceptedMessage;
import core.launcher.common.protocol.TaskFinishedMessage;
import core.launcher.common.protocol.TaskOutputChunkMessage;
import core.launcher.common.protocol.TaskRejectedMessage;
import core.launcher.common.protocol.TaskResultAckMessage;
import core.launcher.common.protocol.TaskStartedMessage;
import core.launcher.common.util.AppLogger;
import core.launcher.common.util.LamportClock;

import java.io.Closeable;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Manages concurrent execution of remote application tasks on an agent node.
 * Enforces maxConcurrentTasks slot limits and optional command whitelisting, runs processes
 * via a fixed thread pool, reports lifecycle updates (ACCEPTED/REJECTED/STARTED/FINISHED),
 * supports cancellation, and buffers unacknowledged results across temporary server disconnects.
 */
public final class AgentTaskExecutor implements AgentSessionListener, Closeable {

    private static final Logger LOG = AppLogger.getLogger(AgentTaskExecutor.class);

    private final AgentConfig config;
    private final ServerConnectionManager connectionManager;
    private final LamportClock logicalClock;
    private final AgentFileCache fileCache;
    private final ProcessRunner processRunner;
    private final ExecutorService workerPool;
    private final Map<String, RunningTask> activeTasks = new ConcurrentHashMap<>();
    private final Map<String, TaskResult> pendingResults = new ConcurrentHashMap<>();
    private final Object admissionLock = new Object();

    private volatile boolean closed = false;

    private record RunningTask(TaskSpec spec, ProcessRunner.ExecutionHandle handle) {
    }

    public AgentTaskExecutor(
            AgentConfig config,
            ServerConnectionManager connectionManager,
            LamportClock logicalClock
    ) {
        this(config, connectionManager, logicalClock,
                new AgentFileCache(config.cacheDir(), config.maxCacheBytes()));
    }

    public AgentTaskExecutor(
            AgentConfig config,
            ServerConnectionManager connectionManager,
            LamportClock logicalClock,
            AgentFileCache fileCache
    ) {
        this.config = Objects.requireNonNull(config, "config must not be null");
        this.connectionManager = Objects.requireNonNull(connectionManager, "connectionManager must not be null");
        this.logicalClock = Objects.requireNonNull(logicalClock, "logicalClock must not be null");
        this.fileCache = Objects.requireNonNull(fileCache, "fileCache must not be null");
        this.processRunner = new ProcessRunner(config.processCharset());

        AtomicInteger threadCounter = new AtomicInteger(0);
        this.workerPool = Executors.newFixedThreadPool(config.maxConcurrentTasks(), runnable -> {
            Thread t = new Thread(runnable, "agent-task-worker-" + threadCounter.incrementAndGet());
            t.setDaemon(true);
            return t;
        });
    }

    public void handleMessage(Message message) {
        switch (message) {
            case RunTaskMessage runMsg -> handleRunTask(runMsg);
            case CancelTaskMessage cancelMsg -> handleCancelTask(cancelMsg);
            case TaskResultAckMessage ackMsg -> handleTaskResultAck(ackMsg);
            default -> LOG.fine(() -> "Ignored non-task message in AgentTaskExecutor: "
                    + message.getClass().getSimpleName());
        }
    }

    public List<String> runningTaskIds() {
        return new ArrayList<>(activeTasks.keySet());
    }

    public int pendingResultCount() {
        return pendingResults.size();
    }

    private void handleRunTask(RunTaskMessage message) {
        TaskSpec spec = message.taskSpec();
        if (spec == null) {
            LOG.warning("Received RunTaskMessage with null TaskSpec");
            return;
        }
        String taskId = spec.taskId();
        String nodeId = connectionManager.assignedNodeId();
        long epoch = connectionManager.sessionEpoch();

        if (closed) {
            sendRejected(nodeId, epoch, taskId, "Agent is shutting down");
            return;
        }

        if (!isCommandAllowed(spec)) {
            LOG.warning(() -> String.format(
                    "Rejected task=%s: command '%s' is not in allowedCommands whitelist",
                    taskId,
                    spec.command()
            ));
            sendRejected(nodeId, epoch, taskId, "Command not allowed by agent whitelist: " + spec.command());
            return;
        }

        ProcessRunner.ExecutionHandle handle = new ProcessRunner.ExecutionHandle();
        synchronized (admissionLock) {
            if (activeTasks.containsKey(taskId)) {
                sendRejected(nodeId, epoch, taskId, "Task with this ID is already running on this agent");
                return;
            }
            if (activeTasks.size() >= config.maxConcurrentTasks()) {
                sendRejected(nodeId, epoch, taskId,
                        "No free execution slots (" + activeTasks.size() + "/" + config.maxConcurrentTasks() + ")");
                return;
            }
            activeTasks.put(taskId, new RunningTask(spec, handle));
        }

        LOG.info(() -> String.format(
                "Accepted task=%s (cmd='%s', shell=%s, timeout=%dms, active=%d/%d)",
                taskId,
                spec.command(),
                spec.useShell(),
                spec.timeoutMs(),
                activeTasks.size(),
                config.maxConcurrentTasks()
        ));

        connectionManager.send(TaskAcceptedMessage.create(
                nodeId,
                epoch,
                taskId,
                logicalClock.tick()
        ));

        workerPool.submit(() -> executeTask(spec, handle));
    }

    private void executeTask(TaskSpec spec, ProcessRunner.ExecutionHandle handle) {
        String taskId = spec.taskId();
        String currentNodeId = connectionManager.assignedNodeId();
        AgentFileCache.StagedWorkspace stagedWorkspace = null;
        try {
            TaskSpec effectiveSpec = spec;
            if (!spec.files().isEmpty()) {
                long stageStart = System.currentTimeMillis();
                try {
                    stagedWorkspace = fileCache.stageFilesForTask(taskId, spec.files());
                    effectiveSpec = resolveStagedTaskSpec(spec, stagedWorkspace);
                } catch (Exception stageEx) {
                    LOG.log(Level.WARNING, "Failed to stage cached files for task=" + taskId, stageEx);
                    TaskResult failedResult = new TaskResult(
                            taskId,
                            currentNodeId,
                            TaskStatus.FAILED,
                            null,
                            "",
                            "",
                            false,
                            stageStart,
                            System.currentTimeMillis(),
                            "Failed to stage cached task files: " + stageEx.getMessage()
                    );
                    pendingResults.put(taskId, failedResult);
                    sendTaskFinished(failedResult);
                    return;
                }
            }

            TaskResult result = processRunner.run(
                    currentNodeId,
                    effectiveSpec,
                    handle,
                    (pid, startedAt) -> {
                        LOG.info(() -> String.format("Task started: taskId=%s, pid=%d", taskId, pid));
                        connectionManager.send(TaskStartedMessage.create(
                                connectionManager.assignedNodeId(),
                                connectionManager.sessionEpoch(),
                                taskId,
                                pid,
                                startedAt,
                                logicalClock.tick()
                        ));
                    },
                    (streamType, chunk) -> {
                        if (connectionManager.isRegistered() && chunk != null && !chunk.isEmpty()) {
                            connectionManager.send(TaskOutputChunkMessage.create(
                                    connectionManager.assignedNodeId(),
                                    connectionManager.sessionEpoch(),
                                    taskId,
                                    streamType,
                                    chunk,
                                    logicalClock.tick()
                            ));
                        }
                    }
            );

            LOG.info(() -> String.format(
                    "Task finished: taskId=%s, status=%s, exitCode=%s, duration=%dms, stdoutLen=%d, stderrLen=%d, truncated=%s",
                    taskId,
                    result.status(),
                    result.exitCode(),
                    result.durationMs(),
                    result.stdout().length(),
                    result.stderr().length(),
                    result.outputTruncated()
            ));

            // Buffer result until server acknowledges receipt (TaskResultAckMessage)
            pendingResults.put(taskId, result);
            sendTaskFinished(result);

        } catch (Exception ex) {
            LOG.log(Level.SEVERE, "Unexpected error while executing task=" + taskId, ex);
        } finally {
            fileCache.cleanupWorkspace(stagedWorkspace);
            synchronized (admissionLock) {
                activeTasks.remove(taskId);
            }
        }
    }

    private static TaskSpec resolveStagedTaskSpec(TaskSpec spec, AgentFileCache.StagedWorkspace staged) {
        String resolvedCommand = applyPlaceholders(spec.command(), staged);
        if (!spec.useShell() && staged.filesByName().containsKey(resolvedCommand)) {
            resolvedCommand = staged.filesByName().get(resolvedCommand).toAbsolutePath().toString();
        }
        List<String> resolvedArgs = new ArrayList<>(spec.args().size());
        for (String arg : spec.args()) {
            resolvedArgs.add(applyPlaceholders(arg, staged));
        }
        String effectiveWorkingDir = (spec.workingDir() == null || spec.workingDir().isBlank())
                ? staged.workDir().toAbsolutePath().toString()
                : applyPlaceholders(spec.workingDir(), staged);

        return new TaskSpec(
                spec.taskId(),
                spec.jobId(),
                resolvedCommand,
                resolvedArgs,
                spec.useShell(),
                effectiveWorkingDir,
                spec.env(),
                spec.timeoutMs(),
                spec.maxOutputBytes(),
                spec.files()
        );
    }

    private static String applyPlaceholders(String input, AgentFileCache.StagedWorkspace staged) {
        if (input == null || !input.contains("{{")) {
            return input;
        }
        String result = input;
        if (staged.primaryFile() != null) {
            result = result.replace("{{file}}", staged.primaryFile().toAbsolutePath().toString());
        }
        result = result.replace("{{workdir}}", staged.workDir().toAbsolutePath().toString());
        for (Map.Entry<String, Path> entry : staged.filesByName().entrySet()) {
            result = result.replace("{{file:" + entry.getKey() + "}}", entry.getValue().toAbsolutePath().toString());
        }
        return result;
    }

    private void handleCancelTask(CancelTaskMessage message) {
        String taskId = message.taskId();
        RunningTask running = activeTasks.get(taskId);
        if (running == null) {
            LOG.warning(() -> "Received CancelTaskMessage for unknown or already completed taskId=" + taskId);
            return;
        }
        LOG.info(() -> String.format("Cancelling taskId=%s (reason=%s)", taskId, message.reason()));
        running.handle().cancel();
    }

    private void handleTaskResultAck(TaskResultAckMessage ack) {
        TaskResult removed = pendingResults.remove(ack.taskId());
        if (removed != null) {
            LOG.fine(() -> "Server acknowledged result for taskId=" + ack.taskId() + ", removed from retry buffer");
        }
    }

    @Override
    public void onRegistered(String nodeId, long sessionEpoch, long heartbeatIntervalMs) {
        if (pendingResults.isEmpty()) {
            return;
        }
        LOG.info(() -> "Re-sending " + pendingResults.size() + " buffered task result(s) after (re-)registration...");
        for (TaskResult buffered : pendingResults.values()) {
            sendTaskFinished(buffered);
        }
    }

    private void sendTaskFinished(TaskResult result) {
        if (!connectionManager.isRegistered()) {
            LOG.warning(() -> "Server disconnected; buffered result for taskId=" + result.taskId()
                    + " will be delivered upon reconnection.");
            return;
        }
        TaskFinishedMessage msg = TaskFinishedMessage.create(
                connectionManager.assignedNodeId(),
                connectionManager.sessionEpoch(),
                result,
                logicalClock.tick()
        );
        connectionManager.send(msg);
    }

    private void sendRejected(String nodeId, long epoch, String taskId, String reason) {
        connectionManager.send(TaskRejectedMessage.create(
                nodeId,
                epoch,
                taskId,
                reason,
                logicalClock.tick()
        ));
    }

    private boolean isCommandAllowed(TaskSpec spec) {
        Set<String> whitelist = config.allowedCommands();
        if (whitelist == null || whitelist.isEmpty()) {
            return true;
        }
        String rawCommand = spec.command().trim();
        if ("{{file}}".equals(rawCommand) && !spec.files().isEmpty()) {
            rawCommand = spec.files().get(0).fileName();
        }
        String firstToken = rawCommand.split("\\s+")[0];
        String executableName = extractFileName(firstToken).toLowerCase(Locale.ROOT);
        String executableWithoutExe = executableName.endsWith(".exe")
                ? executableName.substring(0, executableName.length() - 4)
                : executableName;

        for (String allowed : whitelist) {
            String normalized = allowed.trim().toLowerCase(Locale.ROOT);
            if (normalized.equals(executableName) || normalized.equals(executableWithoutExe)) {
                return true;
            }
        }
        return false;
    }

    private static String extractFileName(String token) {
        try {
            Path p = Path.of(token).getFileName();
            return p != null ? p.toString() : token;
        } catch (Exception e) {
            return token;
        }
    }

    @Override
    public void close() {
        closed = true;
        for (RunningTask running : activeTasks.values()) {
            running.handle().cancel();
        }
        workerPool.shutdownNow();
        LOG.info("AgentTaskExecutor stopped.");
    }
}

package core.launcher.server.tasks;

import core.launcher.common.model.FileReference;
import core.launcher.common.model.NodeStatus;
import core.launcher.common.model.TaskResult;
import core.launcher.common.model.TaskSpec;
import core.launcher.common.model.TaskStatus;
import core.launcher.common.protocol.CancelTaskMessage;
import core.launcher.common.protocol.FileCheckResponseMessage;
import core.launcher.common.protocol.FileTransferAckMessage;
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
import core.launcher.server.ServerConfig;
import core.launcher.server.files.FileTransferService;
import core.launcher.server.net.ClientSession;
import core.launcher.server.registry.NodeEntry;
import core.launcher.server.registry.NodeEventListener;
import core.launcher.server.registry.NodeRegistry;
import core.launcher.server.results.ResultStore;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Central task coordinator implementing scheduling, slot-aware queueing, chunked file transfer
 * with SHA-256 caching, agent protocol handling, failure handling, and result persistence.
 */
public final class TaskManager implements NodeEventListener {

    private static final Logger LOG = AppLogger.getLogger(TaskManager.class);

    private final ServerConfig config;
    private final NodeRegistry nodeRegistry;
    private final TaskRepository taskRepository;
    private final NodeSelector nodeSelector;
    private final ResultStore resultStore;
    private final LamportClock logicalClock;
    private final FileTransferService fileTransferService;
    private final ExecutorService fileDispatchPool;
    private final Map<String, List<FileTransferService.PreparedFile>> taskFilesByTaskId = new ConcurrentHashMap<>();
    private final Map<String, Future<?>> inFlightFileDispatches = new ConcurrentHashMap<>();
    private final List<TaskEventListener> listeners = new CopyOnWriteArrayList<>();
    private final Object dispatchLock = new Object();

    public record SubmissionRequest(
            String targetExpression,
            String command,
            List<String> args,
            boolean useShell,
            String workingDir,
            Map<String, String> env,
            Long timeoutMsOverride,
            List<Path> files
    ) {
        public SubmissionRequest(
                String targetExpression,
                String command,
                List<String> args,
                boolean useShell,
                String workingDir,
                Map<String, String> env,
                Long timeoutMsOverride
        ) {
            this(targetExpression, command, args, useShell, workingDir, env, timeoutMsOverride, List.of());
        }

        public SubmissionRequest {
            files = (files == null) ? List.of() : List.copyOf(files);
        }
    }

    public record SubmissionOutcome(
            boolean accepted,
            String jobId,
            List<TaskEntry> tasks,
            String errorMessage
    ) {
        public static SubmissionOutcome ok(String jobId, List<TaskEntry> tasks) {
            return new SubmissionOutcome(true, jobId, List.copyOf(tasks), null);
        }

        public static SubmissionOutcome rejected(String errorMessage) {
            return new SubmissionOutcome(false, null, List.of(), errorMessage);
        }
    }

    public record CancelOutcome(boolean success, String message) {
    }

    public TaskManager(
            ServerConfig config,
            NodeRegistry nodeRegistry,
            TaskRepository taskRepository,
            ResultStore resultStore,
            LamportClock logicalClock
    ) {
        this.config = Objects.requireNonNull(config, "config must not be null");
        this.nodeRegistry = Objects.requireNonNull(nodeRegistry, "nodeRegistry must not be null");
        this.taskRepository = Objects.requireNonNull(taskRepository, "taskRepository must not be null");
        this.nodeSelector = new NodeSelector(nodeRegistry);
        this.resultStore = Objects.requireNonNull(resultStore, "resultStore must not be null");
        this.logicalClock = Objects.requireNonNull(logicalClock, "logicalClock must not be null");
        this.fileTransferService = new FileTransferService(config, logicalClock);
        AtomicInteger uploadThreadSeq = new AtomicInteger(0);
        this.fileDispatchPool = Executors.newCachedThreadPool(runnable -> {
            Thread t = new Thread(runnable, "server-file-dispatch-" + uploadThreadSeq.incrementAndGet());
            t.setDaemon(true);
            return t;
        });
    }

    public FileTransferService fileTransferService() {
        return fileTransferService;
    }

    public void addListener(TaskEventListener listener) {
        listeners.add(Objects.requireNonNull(listener, "listener must not be null"));
    }

    public void removeListener(TaskEventListener listener) {
        listeners.remove(listener);
    }

    public SubmissionOutcome submit(SubmissionRequest request) {
        if (request == null || request.command() == null || request.command().isBlank()) {
            return SubmissionOutcome.rejected("Command must not be blank");
        }

        List<FileTransferService.PreparedFile> preparedFiles;
        try {
            preparedFiles = fileTransferService.prepareFiles(request.files());
        } catch (IOException | IllegalArgumentException ex) {
            return SubmissionOutcome.rejected("Failed to prepare attached file(s): " + ex.getMessage());
        }
        List<FileReference> fileRefs = preparedFiles.stream()
                .map(FileTransferService.PreparedFile::reference)
                .toList();

        synchronized (dispatchLock) {
            NodeSelector.SelectionResult selection = nodeSelector.select(
                    request.targetExpression(),
                    taskRepository::countInFlightForNode
            );
            if (!selection.success()) {
                return SubmissionOutcome.rejected(selection.errorMessage());
            }

            String jobId = selection.groupJob() ? taskRepository.nextJobId() : null;
            long timeoutMs = request.timeoutMsOverride() != null
                    ? request.timeoutMsOverride()
                    : config.defaultTaskTimeoutMs();

            List<TaskEntry> createdTasks = new ArrayList<>();
            long now = System.currentTimeMillis();

            for (NodeEntry targetNode : selection.nodes()) {
                String taskId = taskRepository.nextTaskId();
                TaskSpec spec = new TaskSpec(
                        taskId,
                        jobId,
                        request.command(),
                        request.args(),
                        request.useShell(),
                        request.workingDir(),
                        request.env(),
                        timeoutMs,
                        config.maxOutputBytes(),
                        fileRefs
                );
                TaskEntry entry = new TaskEntry(taskId, jobId, targetNode.nodeId(), spec, now);
                taskRepository.add(entry);
                if (!preparedFiles.isEmpty()) {
                    taskFilesByTaskId.put(taskId, preparedFiles);
                }
                createdTasks.add(entry);
                notifyListeners(l -> l.onTaskSubmitted(entry));

                dispatchOrQueueLocked(targetNode, entry);
            }

            return SubmissionOutcome.ok(jobId, createdTasks);
        }
    }

    public CancelOutcome cancelTask(String taskId, String reason) {
        Optional<TaskEntry> maybeTask = taskRepository.findById(taskId);
        if (maybeTask.isEmpty()) {
            return new CancelOutcome(false, "Task not found: " + taskId);
        }
        TaskEntry entry = maybeTask.get();
        String effectiveReason = (reason != null && !reason.isBlank()) ? reason : "Cancelled by operator";

        synchronized (dispatchLock) {
            TaskStatus status = entry.status();
            if (status.isTerminal()) {
                return new CancelOutcome(false, "Task " + taskId + " is already in terminal state: " + status);
            }
            if (status == TaskStatus.QUEUED || status == TaskStatus.CREATED) {
                taskFilesByTaskId.remove(taskId);
                entry.markCancelledLocally(effectiveReason, System.currentTimeMillis());
                saveResultQuietly(entry);
                LOG.info(() -> "Cancelled queued taskId=" + taskId + " locally");
                notifyListeners(l -> l.onTaskFinished(entry));
                return new CancelOutcome(true, "Cancelled queued task " + taskId);
            }

            Future<?> uploadFuture = inFlightFileDispatches.remove(taskId);
            if (uploadFuture != null && status == TaskStatus.DISPATCHED) {
                uploadFuture.cancel(true);
                taskFilesByTaskId.remove(taskId);
                long now = System.currentTimeMillis();
                entry.markFinished(new TaskResult(
                        taskId, entry.nodeId(), TaskStatus.CANCELLED, null,
                        "", "", false, entry.createdAtEpochMs(), now, effectiveReason
                ), now);
                saveResultQuietly(entry);
                notifyListeners(l -> l.onTaskFinished(entry));
                drainQueueForNode(entry.nodeId());
                return new CancelOutcome(true, "Cancelled task " + taskId + " during file upload");
            }

            Optional<NodeEntry> maybeNode = nodeRegistry.findById(entry.nodeId());
            if (maybeNode.isEmpty() || maybeNode.get().status() != NodeStatus.ACTIVE) {
                return new CancelOutcome(false, "Cannot cancel task " + taskId + ": node " + entry.nodeId() + " is not ACTIVE");
            }
            NodeEntry node = maybeNode.get();
            boolean sent = node.send(CancelTaskMessage.create(
                    node.nodeId(),
                    node.sessionEpoch(),
                    taskId,
                    effectiveReason,
                    logicalClock.tick()
            ));
            if (!sent) {
                return new CancelOutcome(false, "Failed to send CancelTaskMessage to node " + node.nodeId());
            }
            LOG.info(() -> "Sent CancelTaskMessage for taskId=" + taskId + " to node=" + node.nodeId());
            return new CancelOutcome(true, "Cancellation request sent for task " + taskId + " on node " + node.nodeId());
        }
    }

    public void handleAgentMessage(ClientSession session, Message message) {
        switch (message) {
            case TaskAcceptedMessage accepted -> handleTaskAccepted(accepted);
            case TaskRejectedMessage rejected -> handleTaskRejected(rejected);
            case TaskStartedMessage started -> handleTaskStarted(started);
            case TaskOutputChunkMessage chunk -> handleTaskOutputChunk(chunk);
            case TaskFinishedMessage finished -> handleTaskFinished(session, finished);
            case FileCheckResponseMessage fileCheckResp -> fileTransferService.handleFileMessage(session, fileCheckResp);
            case FileTransferAckMessage fileAck -> fileTransferService.handleFileMessage(session, fileAck);
            default -> LOG.fine(() -> "Unhandled task protocol message: " + message.getClass().getSimpleName());
        }
    }

    private void handleTaskAccepted(TaskAcceptedMessage msg) {
        LOG.fine(() -> String.format("Task accepted by node=%s: taskId=%s", msg.nodeId(), msg.taskId()));
    }

    private void handleTaskRejected(TaskRejectedMessage msg) {
        Optional<TaskEntry> maybeTask = taskRepository.findById(msg.taskId());
        if (maybeTask.isEmpty()) {
            LOG.warning(() -> "Received TaskRejectedMessage for unknown taskId=" + msg.taskId());
            return;
        }
        TaskEntry entry = maybeTask.get();
        if (entry.markRejected(msg.reason(), System.currentTimeMillis())) {
            LOG.warning(() -> String.format(
                    "Task rejected by node=%s: taskId=%s, reason=%s",
                    msg.nodeId(),
                    msg.taskId(),
                    msg.reason()
            ));
            saveResultQuietly(entry);
            notifyListeners(l -> l.onTaskRejected(entry));
        }
        drainQueueForNode(msg.nodeId());
    }

    private void handleTaskStarted(TaskStartedMessage msg) {
        Optional<TaskEntry> maybeTask = taskRepository.findById(msg.taskId());
        if (maybeTask.isEmpty()) {
            LOG.warning(() -> "Received TaskStartedMessage for unknown taskId=" + msg.taskId());
            return;
        }
        TaskEntry entry = maybeTask.get();
        if (entry.markStarted(msg.pid(), msg.startedAtEpochMs())) {
            LOG.info(() -> String.format(
                    "Task started on node=%s: taskId=%s, pid=%d",
                    msg.nodeId(),
                    msg.taskId(),
                    msg.pid()
            ));
            notifyListeners(l -> l.onTaskStarted(entry));
        }
    }

    private void handleTaskOutputChunk(TaskOutputChunkMessage msg) {
        taskRepository.findById(msg.taskId())
                .ifPresent(entry -> notifyListeners(l -> l.onTaskOutputChunk(entry, msg)));
    }

    private void handleTaskFinished(ClientSession session, TaskFinishedMessage msg) {
        TaskResult result = msg.result();
        if (result == null) {
            LOG.warning(() -> "Received TaskFinishedMessage with null TaskResult from node=" + msg.nodeId());
            return;
        }

        // Always acknowledge receipt so the agent removes this result from its local retry buffer
        session.send(TaskResultAckMessage.create(
                session.nodeId(),
                session.sessionEpoch(),
                result.taskId(),
                logicalClock.tick()
        ));

        Optional<TaskEntry> maybeTask = taskRepository.findById(result.taskId());
        if (maybeTask.isEmpty()) {
            LOG.warning(() -> "Received TaskFinishedMessage for unknown taskId=" + result.taskId()
                    + " (acknowledged anyway)");
            return;
        }

        TaskEntry entry = maybeTask.get();
        boolean recoveredFromLost = entry.status() == TaskStatus.LOST;
        if (entry.markFinished(result, System.currentTimeMillis())) {
            LOG.info(() -> String.format(
                    "Task finished on node=%s: taskId=%s, status=%s, exitCode=%s, duration=%dms%s",
                    entry.nodeId(),
                    entry.taskId(),
                    entry.status(),
                    result.exitCode(),
                    entry.durationMs(),
                    recoveredFromLost ? " (recovered after reconnect)" : ""
            ));
            saveResultQuietly(entry);
            notifyListeners(l -> l.onTaskFinished(entry));
        }
        drainQueueForNode(entry.nodeId());
    }

    @Override
    public void onNodeOffline(NodeEntry node, String reason) {
        fileTransferService.onNodeUnavailable(node.nodeId(), reason);
        markNodeTasksLost(node.nodeId(), "Node went OFFLINE: " + reason);
    }

    @Override
    public void onNodeDisconnected(NodeEntry node, String reason) {
        fileTransferService.onNodeUnavailable(node.nodeId(), reason);
        markNodeTasksLost(node.nodeId(), "Node disconnected: " + reason);
    }

    private void markNodeTasksLost(String nodeId, String reason) {
        long now = System.currentTimeMillis();
        List<TaskEntry> lostEntries = new ArrayList<>();

        synchronized (dispatchLock) {
            for (TaskEntry entry : taskRepository.findNonTerminalForNode(nodeId)) {
                Future<?> uploadFuture = inFlightFileDispatches.remove(entry.taskId());
                if (uploadFuture != null) {
                    uploadFuture.cancel(true);
                }
                taskFilesByTaskId.remove(entry.taskId());
                if (entry.markLost(reason, now)) {
                    lostEntries.add(entry);
                }
            }
        }

        for (TaskEntry lost : lostEntries) {
            LOG.warning(() -> String.format(
                    "Task marked LOST: taskId=%s, nodeId=%s, reason=%s",
                    lost.taskId(),
                    lost.nodeId(),
                    reason
            ));
            saveResultQuietly(lost);
            notifyListeners(l -> l.onTaskLost(lost));
        }
    }

    public void drainQueueForNode(String nodeId) {
        synchronized (dispatchLock) {
            Optional<NodeEntry> maybeNode = nodeRegistry.findById(nodeId);
            if (maybeNode.isEmpty() || maybeNode.get().status() != NodeStatus.ACTIVE) {
                return;
            }
            NodeEntry node = maybeNode.get();
            List<TaskEntry> queuedTasks = taskRepository.findQueuedForNode(nodeId);
            for (TaskEntry queued : queuedTasks) {
                if (!hasAvailableSlotLocked(node)) {
                    break;
                }
                dispatchTaskLocked(node, queued);
            }
        }
    }

    private void dispatchOrQueueLocked(NodeEntry node, TaskEntry entry) {
        if (hasAvailableSlotLocked(node)) {
            dispatchTaskLocked(node, entry);
        } else {
            entry.markQueued();
            LOG.info(() -> String.format(
                    "Task queued (node=%s at slot limit %d): taskId=%s",
                    node.nodeId(),
                    node.nodeInfo().maxConcurrentTasks(),
                    entry.taskId()
            ));
        }
    }

    private boolean hasAvailableSlotLocked(NodeEntry node) {
        int inFlight = taskRepository.countInFlightForNode(node.nodeId());
        return inFlight < node.nodeInfo().maxConcurrentTasks();
    }

    private void dispatchTaskLocked(NodeEntry node, TaskEntry entry) {
        long now = System.currentTimeMillis();
        if (!entry.markDispatched(now)) {
            return;
        }

        List<FileTransferService.PreparedFile> preparedFiles = taskFilesByTaskId.get(entry.taskId());
        if (preparedFiles != null && !preparedFiles.isEmpty()) {
            long targetEpoch = node.sessionEpoch();
            notifyListeners(l -> l.onTaskDispatched(entry));
            Future<?> uploadFuture = fileDispatchPool.submit(() ->
                    uploadFilesAndDispatch(node, targetEpoch, entry, preparedFiles));
            inFlightFileDispatches.put(entry.taskId(), uploadFuture);
            return;
        }

        sendRunTaskMessage(node, entry);
    }

    private void uploadFilesAndDispatch(
            NodeEntry node,
            long targetEpoch,
            TaskEntry entry,
            List<FileTransferService.PreparedFile> preparedFiles
    ) {
        String taskId = entry.taskId();
        try {
            FileTransferService.TransferSummary summary = fileTransferService.ensureFilesOnNode(node, preparedFiles);
            notifyListeners(l -> l.onFileTransferCompleted(entry, summary));

            synchronized (dispatchLock) {
                inFlightFileDispatches.remove(taskId);
                taskFilesByTaskId.remove(taskId);

                if (entry.status() != TaskStatus.DISPATCHED) {
                    return;
                }
                if (node.status() != NodeStatus.ACTIVE || node.sessionEpoch() != targetEpoch) {
                    if (entry.markLost("Node disconnected before RunTaskMessage could be sent", System.currentTimeMillis())) {
                        saveResultQuietly(entry);
                        notifyListeners(l -> l.onTaskLost(entry));
                    }
                    return;
                }
                sendRunTaskMessage(node, entry);
            }
        } catch (Exception ex) {
            boolean shouldDrain = false;
            synchronized (dispatchLock) {
                inFlightFileDispatches.remove(taskId);
                taskFilesByTaskId.remove(taskId);

                if (entry.status() == TaskStatus.DISPATCHED) {
                    long failedAt = System.currentTimeMillis();
                    if (node.status() != NodeStatus.ACTIVE) {
                        if (entry.markLost("File transfer aborted: " + ex.getMessage(), failedAt)) {
                            saveResultQuietly(entry);
                            notifyListeners(l -> l.onTaskLost(entry));
                        }
                    } else {
                        TaskResult failedResult = new TaskResult(
                                taskId,
                                node.nodeId(),
                                TaskStatus.FAILED,
                                null,
                                "",
                                "",
                                false,
                                entry.createdAtEpochMs(),
                                failedAt,
                                "File transfer failed: " + ex.getMessage()
                        );
                        if (entry.markFinished(failedResult, failedAt)) {
                            LOG.warning(() -> "Task " + taskId + " failed during file transfer to "
                                    + node.nodeId() + ": " + ex.getMessage());
                            saveResultQuietly(entry);
                            notifyListeners(l -> l.onTaskFinished(entry));
                            shouldDrain = true;
                        }
                    }
                }
            }
            if (shouldDrain) {
                drainQueueForNode(node.nodeId());
            }
        }
    }

    private void sendRunTaskMessage(NodeEntry node, TaskEntry entry) {
        RunTaskMessage msg = RunTaskMessage.create(
                node.nodeId(),
                node.sessionEpoch(),
                entry.spec(),
                logicalClock.tick()
        );
        boolean sent = node.send(msg);
        if (!sent) {
            entry.markLost("Failed to send RunTaskMessage over TCP connection", System.currentTimeMillis());
            LOG.warning(() -> "Failed to dispatch taskId=" + entry.taskId() + " to node=" + node.nodeId());
            notifyListeners(l -> l.onTaskLost(entry));
            return;
        }
        LOG.info(() -> String.format(
                "Dispatched taskId=%s to node=%s (cmd='%s', shell=%s, files=%d)",
                entry.taskId(),
                node.nodeId(),
                entry.spec().command(),
                entry.spec().useShell(),
                entry.spec().files().size()
        ));
        if (entry.spec().files().isEmpty()) {
            notifyListeners(l -> l.onTaskDispatched(entry));
        }
    }

    public ResultStore.SavedFiles saveTaskResult(String taskId) throws IOException {
        TaskEntry entry = taskRepository.findById(taskId)
                .orElseThrow(() -> new IllegalArgumentException("Task not found: " + taskId));
        return resultStore.save(entry);
    }

    public int saveAllResults() {
        return resultStore.saveAll(taskRepository.listAll());
    }

    public TaskRepository repository() {
        return taskRepository;
    }

    public ResultStore resultStore() {
        return resultStore;
    }

    private void saveResultQuietly(TaskEntry entry) {
        try {
            resultStore.save(entry);
        } catch (IOException ex) {
            LOG.log(Level.WARNING, "Failed to auto-save result for taskId=" + entry.taskId(), ex);
        }
    }

    private void notifyListeners(Consumer<TaskEventListener> action) {
        for (TaskEventListener listener : listeners) {
            try {
                action.accept(listener);
            } catch (Exception ex) {
                LOG.log(Level.WARNING, "Unhandled exception in TaskEventListener", ex);
            }
        }
    }
}

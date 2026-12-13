package core.launcher.server.tasks;

import core.launcher.common.model.TaskStatus;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * In-memory repository for all tasks managed by the coordinator server.
 * Generates monotonically increasing task and job identifiers and provides filtered queries.
 */
public final class TaskRepository {

    private final Map<String, TaskEntry> tasksById = new ConcurrentHashMap<>();
    private final AtomicInteger taskSequence = new AtomicInteger(0);
    private final AtomicInteger jobSequence = new AtomicInteger(0);

    public String nextTaskId() {
        return "task-" + taskSequence.incrementAndGet();
    }

    public String nextJobId() {
        return "job-" + jobSequence.incrementAndGet();
    }

    public void add(TaskEntry entry) {
        tasksById.put(entry.taskId(), entry);
    }

    public Optional<TaskEntry> findById(String taskId) {
        if (taskId == null) {
            return Optional.empty();
        }
        return Optional.ofNullable(tasksById.get(taskId));
    }

    public List<TaskEntry> listAll() {
        List<TaskEntry> list = new ArrayList<>(tasksById.values());
        list.sort(Comparator.comparingLong(TaskEntry::createdAtEpochMs)
                .thenComparing(TaskEntry::taskId));
        return list;
    }

    public List<TaskEntry> listFiltered(String nodeIdFilter, TaskStatus statusFilter) {
        List<TaskEntry> result = new ArrayList<>();
        for (TaskEntry entry : listAll()) {
            if (nodeIdFilter != null && !nodeIdFilter.isBlank()
                    && !nodeIdFilter.equalsIgnoreCase(entry.nodeId())) {
                continue;
            }
            if (statusFilter != null && entry.status() != statusFilter) {
                continue;
            }
            result.add(entry);
        }
        return result;
    }

    public List<TaskEntry> findQueuedForNode(String nodeId) {
        List<TaskEntry> queued = new ArrayList<>();
        for (TaskEntry entry : listAll()) {
            if (nodeId.equals(entry.nodeId()) && entry.status() == TaskStatus.QUEUED) {
                queued.add(entry);
            }
        }
        return queued;
    }

    public List<TaskEntry> findNonTerminalForNode(String nodeId) {
        List<TaskEntry> active = new ArrayList<>();
        for (TaskEntry entry : listAll()) {
            if (nodeId.equals(entry.nodeId()) && !entry.status().isTerminal()) {
                active.add(entry);
            }
        }
        return active;
    }

    public int countInFlightForNode(String nodeId) {
        int count = 0;
        for (TaskEntry entry : tasksById.values()) {
            if (nodeId.equals(entry.nodeId()) && entry.isInFlight()) {
                count++;
            }
        }
        return count;
    }
}

package core.launcher.server.tasks;

import core.launcher.common.model.NodeStatus;
import core.launcher.server.registry.NodeEntry;
import core.launcher.server.registry.NodeRegistry;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.ToIntFunction;

/**
 * Resolves a target expression into one or more ACTIVE execution nodes:
 * - "all": broadcasts to all ACTIVE nodes (creates a group Job).
 * - "auto": picks the single ACTIVE node with the most available execution slots.
 * - "node1,node2": targets a specific list of nodes by nodeId or hostname.
 * - "node1": targets a single node by nodeId or hostname.
 */
public final class NodeSelector {

    private final NodeRegistry nodeRegistry;

    public NodeSelector(NodeRegistry nodeRegistry) {
        this.nodeRegistry = nodeRegistry;
    }

    public SelectionResult select(String targetExpression, ToIntFunction<String> inFlightCounter) {
        if (targetExpression == null || targetExpression.isBlank()) {
            return SelectionResult.error("Target node expression must not be blank");
        }

        String trimmed = targetExpression.trim();
        List<NodeEntry> allNodes = nodeRegistry.listAll();
        List<NodeEntry> activeNodes = allNodes.stream()
                .filter(n -> n.status() == NodeStatus.ACTIVE)
                .toList();

        if ("all".equalsIgnoreCase(trimmed)) {
            if (activeNodes.isEmpty()) {
                return SelectionResult.error("No ACTIVE nodes available for broadcast target 'all'");
            }
            return SelectionResult.ok(activeNodes, activeNodes.size() > 1);
        }

        if ("auto".equalsIgnoreCase(trimmed)) {
            if (activeNodes.isEmpty()) {
                return SelectionResult.error("No ACTIVE nodes available for automatic target 'auto'");
            }
            NodeEntry best = activeNodes.stream()
                    .max(Comparator
                            .comparingInt((NodeEntry n) -> effectiveFreeSlots(n, inFlightCounter))
                            .thenComparingDouble(n -> -(n.systemCpuLoad() < 0 ? 50.0 : n.systemCpuLoad()))
                            .thenComparing(NodeEntry::nodeId, Comparator.reverseOrder()))
                    .orElseThrow();
            return SelectionResult.ok(List.of(best), false);
        }

        String[] tokens = trimmed.split(",");
        Map<String, NodeEntry> selectedById = new LinkedHashMap<>();
        for (String rawToken : tokens) {
            String token = rawToken.trim();
            if (token.isEmpty()) {
                continue;
            }
            NodeEntry match = findByIdOrHostname(allNodes, token);
            if (match == null) {
                return SelectionResult.error("Unknown target node: '" + token + "'");
            }
            if (match.status() != NodeStatus.ACTIVE) {
                return SelectionResult.error(String.format(
                        "Target node '%s' is not ACTIVE (current status: %s)",
                        match.nodeId(),
                        match.status()
                ));
            }
            selectedById.put(match.nodeId(), match);
        }

        if (selectedById.isEmpty()) {
            return SelectionResult.error("No valid target nodes specified in '" + targetExpression + "'");
        }
        List<NodeEntry> targets = new ArrayList<>(selectedById.values());
        return SelectionResult.ok(targets, targets.size() > 1);
    }

    private int effectiveFreeSlots(NodeEntry node, ToIntFunction<String> inFlightCounter) {
        int maxTasks = node.nodeInfo().maxConcurrentTasks();
        int serverInFlight = inFlightCounter.applyAsInt(node.nodeId());
        int serverEstimatedFree = maxTasks - serverInFlight;
        return Math.min(serverEstimatedFree, node.freeSlots());
    }

    private static NodeEntry findByIdOrHostname(List<NodeEntry> nodes, String query) {
        for (NodeEntry n : nodes) {
            if (n.nodeId().equalsIgnoreCase(query)) {
                return n;
            }
        }
        for (NodeEntry n : nodes) {
            if (n.nodeInfo().hostname().equalsIgnoreCase(query)) {
                return n;
            }
        }
        return null;
    }

    public record SelectionResult(
            boolean success,
            List<NodeEntry> nodes,
            boolean groupJob,
            String errorMessage
    ) {
        public static SelectionResult ok(List<NodeEntry> nodes, boolean groupJob) {
            return new SelectionResult(true, List.copyOf(nodes), groupJob, null);
        }

        public static SelectionResult error(String errorMessage) {
            return new SelectionResult(false, List.of(), false, errorMessage);
        }
    }
}

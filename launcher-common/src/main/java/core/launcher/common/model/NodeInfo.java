package core.launcher.common.model;

import java.io.Serial;
import java.io.Serializable;

/**
 * Metadata describing an execution node (agent) machine and its capacity.
 */
public record NodeInfo(
        String nodeId,
        String hostname,
        String ipAddress,
        String osName,
        int cpuCores,
        int maxConcurrentTasks,
        String agentVersion
) implements Serializable {

    @Serial
    private static final long serialVersionUID = 1L;

    public NodeInfo {
        if (hostname == null || hostname.isBlank()) {
            hostname = "unknown-host";
        }
        if (ipAddress == null || ipAddress.isBlank()) {
            ipAddress = "0.0.0.0";
        }
        if (osName == null || osName.isBlank()) {
            osName = "unknown-os";
        }
        if (cpuCores < 1) {
            throw new IllegalArgumentException("cpuCores must be at least 1, got: " + cpuCores);
        }
        if (maxConcurrentTasks < 1) {
            throw new IllegalArgumentException("maxConcurrentTasks must be at least 1, got: " + maxConcurrentTasks);
        }
        if (agentVersion == null || agentVersion.isBlank()) {
            agentVersion = "1.0.0";
        }
    }

    public NodeInfo withNodeId(String assignedNodeId) {
        return new NodeInfo(
                assignedNodeId,
                hostname,
                ipAddress,
                osName,
                cpuCores,
                maxConcurrentTasks,
                agentVersion
        );
    }
}

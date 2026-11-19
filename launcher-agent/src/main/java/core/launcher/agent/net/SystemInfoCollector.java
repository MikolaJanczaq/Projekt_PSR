package core.launcher.agent.net;

import core.launcher.agent.AgentConfig;
import core.launcher.common.model.NodeInfo;
import core.launcher.common.util.AppLogger;

import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.lang.management.OperatingSystemMXBean;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collections;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Collects local hardware, OS, and network metadata for agent registration,
 * and manages persistence of the assigned nodeId in a local .agent-id file.
 */
public final class SystemInfoCollector {

    private static final Logger LOG = AppLogger.getLogger(SystemInfoCollector.class);
    private static final String AGENT_VERSION = "1.0.0";
    private static final Path DEFAULT_ID_FILE = Path.of(".agent-id");

    private final AgentConfig config;
    private final Path nodeIdFile;
    private volatile String currentNodeId;

    public SystemInfoCollector(AgentConfig config) {
        this(config, DEFAULT_ID_FILE);
    }

    public SystemInfoCollector(AgentConfig config, Path nodeIdFile) {
        this.config = config;
        this.nodeIdFile = nodeIdFile;
        this.currentNodeId = loadInitialNodeId();
    }

    public NodeInfo collectNodeInfo() {
        String hostname = config.nodeName();
        String ipAddress = detectPrimaryIpv4Address();
        String osName = System.getProperty("os.name", "Unknown OS")
                + " (" + System.getProperty("os.arch", "unknown") + ")";
        int cpuCores = Math.max(1, Runtime.getRuntime().availableProcessors());
        int maxTasks = config.maxConcurrentTasks();

        return new NodeInfo(
                currentNodeId,
                hostname,
                ipAddress,
                osName,
                cpuCores,
                maxTasks,
                AGENT_VERSION
        );
    }

    public String currentNodeId() {
        return currentNodeId;
    }

    public void updateAndPersistNodeId(String assignedNodeId) {
        if (assignedNodeId == null || assignedNodeId.isBlank()) {
            return;
        }
        String trimmed = assignedNodeId.trim();
        this.currentNodeId = trimmed;

        // Only write to .agent-id if not explicitly overridden by CLI/config
        if (config.nodeId() == null || config.nodeId().isBlank()) {
            try {
                Files.writeString(nodeIdFile, trimmed, StandardCharsets.UTF_8);
            } catch (IOException e) {
                LOG.log(Level.FINE, "Could not persist nodeId to " + nodeIdFile, e);
            }
        }
    }

    public double currentCpuLoad() {
        OperatingSystemMXBean osBean = ManagementFactory.getOperatingSystemMXBean();
        if (osBean instanceof com.sun.management.OperatingSystemMXBean extBean) {
            double load = extBean.getCpuLoad();
            if (load >= 0.0) {
                return Math.round(load * 1000.0) / 10.0;
            }
        }
        double avg = osBean.getSystemLoadAverage();
        return avg >= 0.0 ? avg : -1.0;
    }

    public long freeMemoryBytes() {
        Runtime rt = Runtime.getRuntime();
        long allocatedFree = rt.freeMemory();
        long unallocated = rt.maxMemory() - rt.totalMemory();
        return Math.max(0L, allocatedFree + unallocated);
    }

    private String loadInitialNodeId() {
        if (config.nodeId() != null && !config.nodeId().isBlank()) {
            return config.nodeId().trim();
        }
        if (nodeIdFile != null && Files.isRegularFile(nodeIdFile)) {
            try {
                String saved = Files.readString(nodeIdFile, StandardCharsets.UTF_8).trim();
                if (!saved.isEmpty()) {
                    LOG.info(() -> "Loaded persisted nodeId from " + nodeIdFile + ": " + saved);
                    return saved;
                }
            } catch (IOException e) {
                LOG.log(Level.FINE, "Failed to read persisted nodeId from " + nodeIdFile, e);
            }
        }
        return "";
    }

    public static String detectPrimaryIpv4Address() {
        try {
            for (NetworkInterface ni : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                if (!ni.isUp() || ni.isLoopback() || ni.isVirtual()) {
                    continue;
                }
                for (InetAddress addr : Collections.list(ni.getInetAddresses())) {
                    if (addr instanceof Inet4Address && !addr.isLoopbackAddress() && !addr.isLinkLocalAddress()) {
                        return addr.getHostAddress();
                    }
                }
            }
            return InetAddress.getLocalHost().getHostAddress();
        } catch (Exception e) {
            return "127.0.0.1";
        }
    }
}

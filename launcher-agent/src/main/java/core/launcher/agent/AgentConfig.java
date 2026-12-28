package core.launcher.agent;

import core.launcher.common.config.CliArgs;
import core.launcher.common.net.DiscoveryProtocol;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Collections;
import java.util.Properties;
import java.util.Set;
import java.util.stream.Collectors;

public record AgentConfig(
        String serverHost,
        int serverPort,
        String nodeId,
        String nodeName,
        int maxConcurrentTasks,
        long reconnectInitialDelayMs,
        long reconnectMaxDelayMs,
        String processCharset,
        String authToken,
        Set<String> allowedCommands,
        String logLevel,
        boolean discoveryEnabled,
        String discoveryGroup,
        int discoveryPort,
        long discoveryTimeoutMs,
        Path cacheDir,
        long maxCacheBytes,
        long maxFileSizeBytes
) {

    public static final Path DEFAULT_CACHE_DIR = Path.of("agent-cache");
    public static final long DEFAULT_MAX_CACHE_BYTES = 512L * 1024L * 1024L;
    public static final long DEFAULT_MAX_FILE_SIZE_BYTES = 100L * 1024L * 1024L;

    /**
     * Convenience constructor defaulting UDP multicast discovery to disabled and using default cache settings.
     */
    public AgentConfig(
            String serverHost,
            int serverPort,
            String nodeId,
            String nodeName,
            int maxConcurrentTasks,
            long reconnectInitialDelayMs,
            long reconnectMaxDelayMs,
            String processCharset,
            String authToken,
            Set<String> allowedCommands,
            String logLevel
    ) {
        this(
                serverHost,
                serverPort,
                nodeId,
                nodeName,
                maxConcurrentTasks,
                reconnectInitialDelayMs,
                reconnectMaxDelayMs,
                processCharset,
                authToken,
                allowedCommands,
                logLevel,
                false,
                DiscoveryProtocol.DEFAULT_MULTICAST_GROUP,
                DiscoveryProtocol.DEFAULT_MULTICAST_PORT,
                DiscoveryProtocol.DEFAULT_DISCOVERY_TIMEOUT_MS,
                DEFAULT_CACHE_DIR,
                DEFAULT_MAX_CACHE_BYTES,
                DEFAULT_MAX_FILE_SIZE_BYTES
        );
    }

    /**
     * Convenience constructor using default file cache settings.
     */
    public AgentConfig(
            String serverHost,
            int serverPort,
            String nodeId,
            String nodeName,
            int maxConcurrentTasks,
            long reconnectInitialDelayMs,
            long reconnectMaxDelayMs,
            String processCharset,
            String authToken,
            Set<String> allowedCommands,
            String logLevel,
            boolean discoveryEnabled,
            String discoveryGroup,
            int discoveryPort,
            long discoveryTimeoutMs
    ) {
        this(
                serverHost,
                serverPort,
                nodeId,
                nodeName,
                maxConcurrentTasks,
                reconnectInitialDelayMs,
                reconnectMaxDelayMs,
                processCharset,
                authToken,
                allowedCommands,
                logLevel,
                discoveryEnabled,
                discoveryGroup,
                discoveryPort,
                discoveryTimeoutMs,
                DEFAULT_CACHE_DIR,
                DEFAULT_MAX_CACHE_BYTES,
                DEFAULT_MAX_FILE_SIZE_BYTES
        );
    }

    public AgentConfig withServerEndpoint(String newHost, int newPort) {
        return new AgentConfig(
                newHost,
                newPort,
                nodeId,
                nodeName,
                maxConcurrentTasks,
                reconnectInitialDelayMs,
                reconnectMaxDelayMs,
                processCharset,
                authToken,
                allowedCommands,
                logLevel,
                discoveryEnabled,
                discoveryGroup,
                discoveryPort,
                discoveryTimeoutMs,
                cacheDir,
                maxCacheBytes,
                maxFileSizeBytes
        );
    }

    public AgentConfig {
        if (serverHost == null || serverHost.isBlank()) {
            throw new IllegalArgumentException("Server host address must not be blank");
        }
        if (serverPort <= 0 || serverPort > 65535) {
            throw new IllegalArgumentException("Server TCP port must be in range 1..65535, got: " + serverPort);
        }
        if (maxConcurrentTasks < 1) {
            throw new IllegalArgumentException("Max concurrent tasks must be at least 1, got: " + maxConcurrentTasks);
        }
        if (cacheDir == null) {
            cacheDir = DEFAULT_CACHE_DIR;
        }
        if (maxCacheBytes <= 0) {
            maxCacheBytes = DEFAULT_MAX_CACHE_BYTES;
        }
        if (maxFileSizeBytes <= 0) {
            maxFileSizeBytes = DEFAULT_MAX_FILE_SIZE_BYTES;
        }
    }

    public static AgentConfig load(String[] args) {
        CliArgs cli = CliArgs.parse(args);
        String customConfigPath = cli.get("config", null, null, null);
        Properties props = CliArgs.loadProperties("agent.properties", customConfigPath);
        return fromPropertiesAndArgs(props, cli);
    }

    public static AgentConfig fromPropertiesAndArgs(Properties props, CliArgs cli) {
        String host = cli.get("host", props, "agent.server.host", "127.0.0.1");
        int port = cli.getInt("port", props, "agent.server.port", 54321);

        String serverEndpoint = cli.get("server", null, null, null);
        if (serverEndpoint != null && !serverEndpoint.isBlank()) {
            int colonIdx = serverEndpoint.lastIndexOf(':');
            if (colonIdx > 0 && colonIdx < serverEndpoint.length() - 1) {
                host = serverEndpoint.substring(0, colonIdx).trim();
                port = Integer.parseInt(serverEndpoint.substring(colonIdx + 1).trim());
            } else {
                host = serverEndpoint.trim();
            }
        }

        String nodeId = cli.get("node-id", props, "agent.node.id", "");
        String rawName = cli.get("name", props, "agent.node.name", "");
        String nodeName = (rawName == null || rawName.isBlank()) ? resolveDefaultHostname() : rawName.trim();

        int defaultSlots = Math.max(2, Runtime.getRuntime().availableProcessors());
        int maxTasks = cli.getInt("max-tasks", props, "agent.max.tasks", defaultSlots);
        long reconnectInitialMs = cli.getDurationMs("reconnect-initial", props, "agent.reconnect.initial.ms", 1000L);
        long reconnectMaxMs = cli.getDurationMs("reconnect-max", props, "agent.reconnect.max.ms", 30_000L);
        String charset = cli.get("charset", props, "agent.process.charset", "");
        String authToken = cli.get("token", props, "agent.auth.token", "");

        String allowedRaw = cli.get("allowed-commands", props, "agent.allowed.commands", "");
        Set<String> allowedCommands = parseAllowedCommands(allowedRaw);

        String logLevel = cli.hasFlag("debug")
                ? "DEBUG"
                : cli.get("log-level", props, "agent.log.level", "INFO");

        boolean discoveryEnabled = cli.hasFlag("discover")
                || Boolean.parseBoolean(cli.get("discovery", props, "agent.discovery.enabled", "false"));
        String discoveryGroup = cli.get("discovery-group", props, "agent.discovery.group",
                DiscoveryProtocol.DEFAULT_MULTICAST_GROUP);
        int discoveryPort = cli.getInt("discovery-port", props, "agent.discovery.port",
                DiscoveryProtocol.DEFAULT_MULTICAST_PORT);
        long discoveryTimeoutMs = cli.getDurationMs("discovery-timeout", props, "agent.discovery.timeout.ms",
                DiscoveryProtocol.DEFAULT_DISCOVERY_TIMEOUT_MS);

        String cacheDirStr = cli.get("cache-dir", props, "agent.cache.dir", DEFAULT_CACHE_DIR.toString());
        long maxCacheBytes = cli.getLong("max-cache-bytes", props, "agent.cache.max.bytes", DEFAULT_MAX_CACHE_BYTES);
        long maxFileSizeBytes = cli.getLong("max-file-size-bytes", props, "agent.file.max.size.bytes", DEFAULT_MAX_FILE_SIZE_BYTES);

        return new AgentConfig(
                host,
                port,
                nodeId,
                nodeName,
                maxTasks,
                reconnectInitialMs,
                reconnectMaxMs,
                charset,
                authToken,
                allowedCommands,
                logLevel,
                discoveryEnabled,
                discoveryGroup,
                discoveryPort,
                discoveryTimeoutMs,
                Path.of(cacheDirStr),
                maxCacheBytes,
                maxFileSizeBytes
        );
    }

    private static Set<String> parseAllowedCommands(String raw) {
        if (raw == null || raw.isBlank()) {
            return Collections.emptySet();
        }
        return Arrays.stream(raw.split(","))
                .map(String::trim)
                .filter(s -> !s.isEmpty())
                .collect(Collectors.toUnmodifiableSet());
    }

    private static String resolveDefaultHostname() {
        try {
            return InetAddress.getLocalHost().getHostName();
        } catch (UnknownHostException e) {
            return "unknown-host";
        }
    }
}

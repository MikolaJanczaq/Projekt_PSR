package core.launcher.agent;

import core.launcher.agent.exec.AgentTaskExecutor;
import core.launcher.agent.files.AgentFileCache;
import core.launcher.agent.files.AgentFileReceiver;
import core.launcher.agent.net.HeartbeatSender;
import core.launcher.agent.net.MulticastDiscoveryClient;
import core.launcher.agent.net.ServerConnectionManager;
import core.launcher.agent.net.SystemInfoCollector;
import core.launcher.common.config.CliArgs;
import core.launcher.common.net.DiscoveryProtocol;
import core.launcher.common.util.AppLogger;
import core.launcher.common.util.LamportClock;

import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.logging.Logger;

/**
 * Entry point for the execution node (agent) of the distributed application launcher.
 */
public final class AgentMain {

    public static void main(String[] args) {
        CliArgs cli = CliArgs.parse(args);
        if (cli.hasFlag("help")) {
            printUsage();
            return;
        }

        AgentConfig config = AgentConfig.load(args);
        AppLogger.configure(config.logLevel());
        Logger log = AppLogger.getLogger(AgentMain.class);

        if (config.discoveryEnabled()) {
            Optional<DiscoveryProtocol.DiscoveredServer> discovered = MulticastDiscoveryClient.discover(
                    config.discoveryGroup(),
                    config.discoveryPort(),
                    config.discoveryTimeoutMs()
            );
            if (discovered.isPresent()) {
                DiscoveryProtocol.DiscoveredServer server = discovered.get();
                config = config.withServerEndpoint(server.host(), server.port());
            } else {
                log.warning("Falling back to configured server endpoint "
                        + config.serverHost() + ":" + config.serverPort());
            }
        }

        final AgentConfig effectiveConfig = config;
        log.info(() -> String.format(
                "Starting PSR Launcher Agent (server=%s:%d, name=%s, maxTasks=%d)",
                effectiveConfig.serverHost(),
                effectiveConfig.serverPort(),
                effectiveConfig.nodeName(),
                effectiveConfig.maxConcurrentTasks()
        ));

        LamportClock logicalClock = new LamportClock();
        SystemInfoCollector systemInfoCollector = new SystemInfoCollector(effectiveConfig);
        ServerConnectionManager connectionManager = new ServerConnectionManager(
                effectiveConfig,
                systemInfoCollector,
                logicalClock
        );
        AgentFileCache fileCache = new AgentFileCache(
                effectiveConfig.cacheDir(),
                effectiveConfig.maxCacheBytes()
        );
        AgentFileReceiver fileReceiver = new AgentFileReceiver(
                effectiveConfig,
                fileCache,
                connectionManager,
                logicalClock
        );
        AgentTaskExecutor taskExecutor = new AgentTaskExecutor(
                effectiveConfig,
                connectionManager,
                logicalClock,
                fileCache
        );
        HeartbeatSender heartbeatSender = new HeartbeatSender(
                effectiveConfig,
                connectionManager,
                systemInfoCollector,
                logicalClock,
                taskExecutor::runningTaskIds
        );

        connectionManager.setTaskMessageHandler(taskExecutor::handleMessage);
        connectionManager.setFileMessageHandler(fileReceiver::handleMessage);
        connectionManager.addSessionListener(fileReceiver);
        connectionManager.addSessionListener(taskExecutor);
        connectionManager.addSessionListener(heartbeatSender);

        CountDownLatch shutdownLatch = new CountDownLatch(1);

        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            log.info("Shutdown signal received, disconnecting agent...");
            heartbeatSender.close();
            taskExecutor.close();
            fileReceiver.close();
            connectionManager.close();
            shutdownLatch.countDown();
        }, "agent-shutdown-hook"));

        connectionManager.start();

        try {
            shutdownLatch.await();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } finally {
            heartbeatSender.close();
            taskExecutor.close();
            fileReceiver.close();
            connectionManager.close();
        }
    }

    private static void printUsage() {
        System.out.println("""
                Usage: java -jar launcher-agent.jar [options]
                  --config <file>             Path to external .properties configuration file
                  --server <host:port>        Server address and port (e.g. 192.168.1.10:54321)
                  --host <host>               Server IP address or hostname (default: 127.0.0.1)
                  --port <port>               Server TCP port (default: 54321)
                  --node-id <id>              Persistent node identifier (optional)
                  --name <name>               Human-readable execution node name
                  --max-tasks <N>             Maximum number of concurrent tasks (default: 4)
                  --charset <encoding>        Process output character encoding (e.g. CP852, UTF-8)
                  --token <secret>            Shared authentication token
                  --discover                  Auto-discover server via UDP multicast on LAN
                  --discovery-group <ip>      UDP multicast group (default: 239.255.42.42)
                  --discovery-port <port>     UDP multicast port (default: 54322)
                  --discovery-timeout <dur>   Discovery timeout (default: 5s)
                  --cache-dir <dir>           Directory for SHA-256 cached files (default: agent-cache)
                  --max-cache-bytes <bytes>   Maximum local cache size in bytes (default: 536870912)
                  --max-file-size-bytes <B>   Maximum accepted single file size (default: 104857600)
                  --debug                     Enable verbose DEBUG logging
                  --help                      Display this help message
                """);
    }
}

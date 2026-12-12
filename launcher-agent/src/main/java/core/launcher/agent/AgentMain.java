package core.launcher.agent;

import core.launcher.agent.exec.AgentTaskExecutor;
import core.launcher.agent.net.HeartbeatSender;
import core.launcher.agent.net.ServerConnectionManager;
import core.launcher.agent.net.SystemInfoCollector;
import core.launcher.common.config.CliArgs;
import core.launcher.common.util.AppLogger;
import core.launcher.common.util.LamportClock;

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

        log.info(() -> String.format(
                "Starting PSR Launcher Agent (server=%s:%d, name=%s, maxTasks=%d)",
                config.serverHost(),
                config.serverPort(),
                config.nodeName(),
                config.maxConcurrentTasks()
        ));

        LamportClock logicalClock = new LamportClock();
        SystemInfoCollector systemInfoCollector = new SystemInfoCollector(config);
        ServerConnectionManager connectionManager = new ServerConnectionManager(
                config,
                systemInfoCollector,
                logicalClock
        );
        AgentTaskExecutor taskExecutor = new AgentTaskExecutor(
                config,
                connectionManager,
                logicalClock
        );
        HeartbeatSender heartbeatSender = new HeartbeatSender(
                config,
                connectionManager,
                systemInfoCollector,
                logicalClock,
                taskExecutor::runningTaskIds
        );

        connectionManager.setTaskMessageHandler(taskExecutor::handleMessage);
        connectionManager.addSessionListener(taskExecutor);
        connectionManager.addSessionListener(heartbeatSender);

        CountDownLatch shutdownLatch = new CountDownLatch(1);

        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            log.info("Shutdown signal received, disconnecting agent...");
            heartbeatSender.close();
            taskExecutor.close();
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
                  --debug                     Enable verbose DEBUG logging
                  --help                      Display this help message
                """);
    }
}

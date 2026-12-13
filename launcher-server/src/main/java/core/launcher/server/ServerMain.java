package core.launcher.server;

import core.launcher.common.config.CliArgs;
import core.launcher.common.util.AppLogger;
import core.launcher.common.util.LamportClock;
import core.launcher.server.net.TcpAcceptor;
import core.launcher.server.registry.HeartbeatMonitor;
import core.launcher.server.registry.NodeRegistry;
import core.launcher.server.results.ResultStore;
import core.launcher.server.tasks.TaskManager;
import core.launcher.server.tasks.TaskRepository;

import java.io.IOException;
import java.util.concurrent.CountDownLatch;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Entry point for the coordinator server of the distributed application launcher.
 */
public final class ServerMain {

    public static void main(String[] args) {
        CliArgs cli = CliArgs.parse(args);
        if (cli.hasFlag("help")) {
            printUsage();
            return;
        }

        ServerConfig config = ServerConfig.load(args);
        AppLogger.configure(config.logLevel());
        Logger log = AppLogger.getLogger(ServerMain.class);

        log.info(() -> String.format(
                "Starting PSR Launcher Server (bind=%s:%d, heartbeat=%dms, suspected=%dms, offline=%dms, resultsDir=%s)",
                config.bindHost(),
                config.port(),
                config.heartbeatIntervalMs(),
                config.suspectedTimeoutMs(),
                config.offlineTimeoutMs(),
                config.resultsDir()
        ));

        LamportClock logicalClock = new LamportClock();
        NodeRegistry nodeRegistry = new NodeRegistry(config);
        TaskRepository taskRepository = new TaskRepository();
        ResultStore resultStore = new ResultStore(config.resultsDir());
        TaskManager taskManager = new TaskManager(
                config,
                nodeRegistry,
                taskRepository,
                resultStore,
                logicalClock
        );
        nodeRegistry.addListener(taskManager);

        HeartbeatMonitor heartbeatMonitor = new HeartbeatMonitor(config, nodeRegistry);
        TcpAcceptor acceptor = new TcpAcceptor(
                config,
                nodeRegistry,
                logicalClock,
                taskManager::handleAgentMessage
        );
        CountDownLatch shutdownLatch = new CountDownLatch(1);

        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            log.info("Shutdown signal received, stopping server...");
            heartbeatMonitor.close();
            acceptor.close();
            shutdownLatch.countDown();
        }, "server-shutdown-hook"));

        try {
            heartbeatMonitor.start();
            acceptor.start();
            log.info("Server is ready and waiting for agent connections (press Ctrl+C to stop).");
            shutdownLatch.await();
        } catch (IOException e) {
            log.log(Level.SEVERE, "Failed to start TCP Acceptor on port " + config.port(), e);
            System.exit(1);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } finally {
            heartbeatMonitor.close();
            acceptor.close();
        }
    }

    private static void printUsage() {
        System.out.println("""
                Usage: java -jar launcher-server.jar [options]
                  --config <file>             Path to external .properties configuration file
                  --host <ip>                 TCP bind address (default: 0.0.0.0)
                  --port <port>               TCP listen port (default: 54321)
                  --heartbeat <duration>      Heartbeat interval, e.g. 3s or 3000ms
                  --default-timeout <dur>     Default task execution timeout, e.g. 60s
                  --results-dir <dir>         Directory for storing task results (default: results)
                  --token <secret>            Optional shared authentication token for agents
                  --debug                     Enable verbose DEBUG logging
                  --help                      Display this help message
                """);
    }
}

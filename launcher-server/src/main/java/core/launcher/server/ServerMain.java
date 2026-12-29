package core.launcher.server;

import core.launcher.common.config.CliArgs;
import core.launcher.common.util.AppLogger;
import core.launcher.common.util.LamportClock;
import core.launcher.server.console.OperatorConsole;
import core.launcher.server.gui.MinimalTheme;
import core.launcher.server.gui.ServerGuiController;
import core.launcher.server.gui.ServerGuiFrame;
import core.launcher.server.net.MulticastBeacon;
import core.launcher.server.net.TcpAcceptor;
import core.launcher.server.registry.HeartbeatMonitor;
import core.launcher.server.registry.NodeRegistry;
import core.launcher.server.results.ResultStore;
import core.launcher.server.tasks.TaskManager;
import core.launcher.server.tasks.TaskRepository;

import javax.swing.SwingUtilities;
import java.awt.GraphicsEnvironment;
import java.io.IOException;
import java.lang.reflect.InvocationTargetException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicBoolean;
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
        configureLogging(config);
        Logger log = AppLogger.getLogger(ServerMain.class);

        log.info(() -> String.format(
                "Starting PSR Launcher Server (bind=%s:%d, heartbeat=%dms, suspected=%dms, offline=%dms, resultsDir=%s, console=%s)",
                config.bindHost(),
                config.port(),
                config.heartbeatIntervalMs(),
                config.suspectedTimeoutMs(),
                config.offlineTimeoutMs(),
                config.resultsDir(),
                config.consoleEnabled()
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
        MulticastBeacon multicastBeacon = config.discoveryEnabled() ? new MulticastBeacon(config) : null;

        CountDownLatch shutdownLatch = new CountDownLatch(1);
        AtomicBoolean shuttingDown = new AtomicBoolean(false);
        OperatorConsole[] consoleRef = new OperatorConsole[1];
        ServerGuiFrame[] guiRef = new ServerGuiFrame[1];

        Runnable shutdownAction = () -> {
            if (!shuttingDown.compareAndSet(false, true)) {
                return;
            }
            log.info("Shutting down server...");
            if (consoleRef[0] != null) {
                consoleRef[0].stop();
            }
            if (guiRef[0] != null) {
                ServerGuiFrame frame = guiRef[0];
                SwingUtilities.invokeLater(frame::closeWithoutTriggeringShutdown);
            }
            if (multicastBeacon != null) {
                multicastBeacon.close();
            }
            heartbeatMonitor.close();
            acceptor.close();
            shutdownLatch.countDown();
            log.info("Server stopped cleanly.");
        };

        Runtime.getRuntime().addShutdownHook(new Thread(shutdownAction, "server-shutdown-hook"));

        try {
            heartbeatMonitor.start();
            acceptor.start();
            if (multicastBeacon != null) {
                multicastBeacon.start();
            }

            if (config.guiEnabled()) {
                if (GraphicsEnvironment.isHeadless()) {
                    log.severe("Cannot start desktop GUI in a headless environment. Run without --gui for CLI mode.");
                    System.err.println("ERROR: Desktop GUI requires a graphical display. Omit --gui for CLI mode.");
                    System.exit(1);
                }
                ServerGuiController guiController = new ServerGuiController(
                        config,
                        nodeRegistry,
                        taskRepository,
                        taskManager,
                        shutdownAction
                );
                nodeRegistry.addListener(guiController);
                taskManager.addListener(guiController);
                SwingUtilities.invokeAndWait(() -> {
                    MinimalTheme.installLookAndFeel();
                    ServerGuiFrame frame = new ServerGuiFrame(guiController);
                    guiRef[0] = frame;
                    frame.setVisible(true);
                });
                log.info("Desktop GUI opened. Close the window or press Ctrl+C to stop the server.");
                shutdownLatch.await();
            } else if (config.consoleEnabled()) {
                OperatorConsole console = new OperatorConsole(
                        config,
                        nodeRegistry,
                        taskRepository,
                        taskManager,
                        shutdownAction
                );
                consoleRef[0] = console;
                nodeRegistry.addListener(console);
                taskManager.addListener(console);
                console.run();
            } else {
                log.info("Server is ready in headless mode and waiting for agent connections (press Ctrl+C to stop).");
                shutdownLatch.await();
            }
        } catch (IOException e) {
            log.log(Level.SEVERE, "Failed to start TCP Acceptor on port " + config.port(), e);
            System.err.println("ERROR: Failed to start TCP Acceptor on port " + config.port() + ": " + e.getMessage());
            System.exit(1);
        } catch (InvocationTargetException e) {
            log.log(Level.SEVERE, "Failed to initialize desktop GUI", e.getCause());
            System.err.println("ERROR: Failed to initialize desktop GUI: " + e.getCause());
            System.exit(1);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } finally {
            shutdownAction.run();
        }
    }

    private static void configureLogging(ServerConfig config) {
        if (config.consoleEnabled()) {
            boolean fileOk = AppLogger.configure(config.logLevel(), config.consoleLogLevel(), config.logFile());
            if (!fileOk && config.logFile() != null) {
                AppLogger.configure(config.logLevel());
            }
        } else {
            AppLogger.configure(config.logLevel(), config.logLevel(), config.logFile());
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
                  --log-file <file>           Path to server log file (default: logs/server.log)
                  --console-log-level <lvl>   Console log threshold while CLI is active (default: ERROR)
                  --gui                       Launch minimalist Java Swing desktop GUI instead of CLI
                  --no-console                Run server in headless mode without interactive CLI
                  --no-discovery              Disable UDP multicast LAN discovery beacon
                  --discovery-group <ip>      UDP multicast group (default: 239.255.42.42)
                  --discovery-port <port>     UDP multicast port (default: 54322)
                  --file-chunk-size <bytes>   Chunk size for file uploads (default: 65536)
                  --file-transfer-timeout <d> Timeout per file upload, e.g. 120s (default: 120s)
                  --max-file-size-bytes <B>   Maximum single file upload size (default: 104857600)
                  --debug                     Enable verbose DEBUG logging
                  --help                      Display this help message
                """);
    }
}

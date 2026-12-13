package core.launcher.common.util;

import java.io.IOException;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.logging.ConsoleHandler;
import java.util.logging.FileHandler;
import java.util.logging.Formatter;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;

public final class AppLogger {

    private static final DateTimeFormatter TIME_FMT =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss.SSS").withZone(ZoneId.systemDefault());

    private static volatile boolean initialized = false;

    private AppLogger() {
    }

    public static synchronized void configure(String levelName) {
        configure(levelName, levelName, null);
    }

    /**
     * Configures logging with independent console and file thresholds.
     *
     * @param fileLevelName    level written to the log file (ignored when {@code logFile} is null)
     * @param consoleLevelName level written to stderr; use "OFF" to silence the console completely
     * @param logFile          optional log file path (appended, UTF-8); parent directories are created
     * @return true if the log file handler was installed successfully
     */
    public static synchronized boolean configure(String fileLevelName, String consoleLevelName, Path logFile) {
        Level consoleLevel = parseLevel(consoleLevelName);
        Level fileLevel = parseLevel(fileLevelName);
        Logger root = Logger.getLogger("");

        for (Handler handler : root.getHandlers()) {
            root.removeHandler(handler);
            handler.close();
        }

        ConsoleHandler consoleHandler = new ConsoleHandler();
        consoleHandler.setLevel(consoleLevel);
        consoleHandler.setFormatter(new SingleLineFormatter());
        root.addHandler(consoleHandler);

        Level rootLevel = consoleLevel;
        boolean fileInstalled = false;
        if (logFile != null) {
            try {
                Path parent = logFile.toAbsolutePath().getParent();
                if (parent != null) {
                    Files.createDirectories(parent);
                }
                FileHandler fileHandler = new FileHandler(logFile.toString(), true);
                fileHandler.setEncoding(StandardCharsets.UTF_8.name());
                fileHandler.setLevel(fileLevel);
                fileHandler.setFormatter(new SingleLineFormatter());
                root.addHandler(fileHandler);
                fileInstalled = true;
                if (fileLevel.intValue() < rootLevel.intValue()) {
                    rootLevel = fileLevel;
                }
            } catch (IOException | SecurityException ex) {
                System.err.println("WARNING: Could not open log file '" + logFile + "': " + ex.getMessage());
            }
        }
        root.setLevel(rootLevel);
        initialized = true;
        return fileInstalled;
    }

    public static Logger getLogger(Class<?> clazz) {
        if (!initialized) {
            configure("INFO");
        }
        return Logger.getLogger(clazz.getSimpleName());
    }

    public static Level parseLevel(String levelName) {
        if (levelName == null || levelName.isBlank()) {
            return Level.INFO;
        }
        return switch (levelName.trim().toUpperCase()) {
            case "DEBUG", "FINE", "FINER", "FINEST" -> Level.FINE;
            case "WARN", "WARNING" -> Level.WARNING;
            case "ERROR", "SEVERE" -> Level.SEVERE;
            case "OFF", "NONE" -> Level.OFF;
            default -> Level.INFO;
        };
    }

    private static final class SingleLineFormatter extends Formatter {
        @Override
        public String format(LogRecord record) {
            String timestamp = TIME_FMT.format(Instant.ofEpochMilli(record.getMillis()));
            String level = formatLevel(record.getLevel());
            String threadName = Thread.currentThread().getName();
            String loggerName = record.getLoggerName() != null ? record.getLoggerName() : "root";
            String message = formatMessage(record);

            StringBuilder sb = new StringBuilder(128);
            sb.append('[').append(timestamp).append("] ")
              .append(String.format("[%-5s] ", level))
              .append('[').append(threadName).append("] ")
              .append('[').append(loggerName).append("] ")
              .append(message)
              .append(System.lineSeparator());

            if (record.getThrown() != null) {
                StringWriter sw = new StringWriter();
                try (PrintWriter pw = new PrintWriter(sw)) {
                    record.getThrown().printStackTrace(pw);
                }
                sb.append(sw);
            }
            return sb.toString();
        }

        private String formatLevel(Level level) {
            if (level == Level.SEVERE) {
                return "ERROR";
            }
            if (level == Level.WARNING) {
                return "WARN";
            }
            if (level == Level.FINE || level == Level.FINER || level == Level.FINEST) {
                return "DEBUG";
            }
            return "INFO";
        }
    }
}

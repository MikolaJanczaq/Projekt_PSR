package core.launcher.server.console;

import core.launcher.common.config.CliArgs;
import core.launcher.common.model.TaskStatus;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * Parses interactive operator CLI command lines with quote support and validates
 * structured arguments for commands such as {@code run} and {@code tasks}.
 */
public final class CommandParser {

    private CommandParser() {
    }

    /**
     * Splits a raw command line into tokens, supporting single and double quotes.
     * Inside double quotes, {@code \"} and {@code \\} are unescaped while other backslashes
     * (such as Windows file paths) are preserved literally.
     */
    public static List<String> tokenize(String line) {
        if (line == null || line.isBlank()) {
            return List.of();
        }

        List<String> tokens = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        boolean inSingleQuote = false;
        boolean inDoubleQuote = false;
        boolean tokenStarted = false;

        for (int i = 0; i < line.length(); i++) {
            char c = line.charAt(i);

            if (inSingleQuote) {
                if (c == '\'') {
                    inSingleQuote = false;
                } else {
                    current.append(c);
                }
                continue;
            }

            if (inDoubleQuote) {
                if (c == '"') {
                    inDoubleQuote = false;
                } else if (c == '\\' && i + 1 < line.length()) {
                    char next = line.charAt(i + 1);
                    if (next == '"' || next == '\\') {
                        current.append(next);
                        i++;
                    } else {
                        current.append(c);
                    }
                } else {
                    current.append(c);
                }
                continue;
            }

            if (Character.isWhitespace(c)) {
                if (tokenStarted) {
                    tokens.add(current.toString());
                    current.setLength(0);
                    tokenStarted = false;
                }
            } else if (c == '\'') {
                inSingleQuote = true;
                tokenStarted = true;
            } else if (c == '"') {
                inDoubleQuote = true;
                tokenStarted = true;
            } else {
                current.append(c);
                tokenStarted = true;
            }
        }

        if (inSingleQuote || inDoubleQuote) {
            throw new IllegalArgumentException("Unclosed quote in command line");
        }
        if (tokenStarted) {
            tokens.add(current.toString());
        }
        return tokens;
    }

    /**
     * Parses arguments following the {@code run} command:
     * {@code <target> [--timeout <dur>] [--shell] [--stream] [--file <path>]... [--cwd <dir>] [--env K=V]... [--] <command> [args...]}
     */
    public static ParsedRunCommand parseRunArguments(List<String> args) {
        if (args == null || args.isEmpty()) {
            throw new IllegalArgumentException(
                    "Usage: run <node|n1,n2|all|auto> [--timeout 30s] [--shell] [--stream] [--file <path>] [--cwd <dir>] [--env K=V] <command> [args...]");
        }

        String target = args.get(0);
        if (target.isBlank() || target.startsWith("--")) {
            throw new IllegalArgumentException(
                    "Missing target node expression before options (expected nodeId, n1,n2, all, or auto)");
        }

        Long timeoutMs = null;
        boolean useShell = false;
        boolean streamOutput = false;
        String workingDir = null;
        Map<String, String> env = new LinkedHashMap<>();
        List<Path> files = new ArrayList<>();

        int idx = 1;
        while (idx < args.size()) {
            String token = args.get(idx);
            if ("--".equals(token)) {
                idx++;
                break;
            }
            if (!token.startsWith("--")) {
                break;
            }

            if ("--shell".equalsIgnoreCase(token)) {
                useShell = true;
                idx++;
            } else if ("--stream".equalsIgnoreCase(token)) {
                streamOutput = true;
                idx++;
            } else if ("--file".equalsIgnoreCase(token)) {
                if (idx + 1 >= args.size()) {
                    throw new IllegalArgumentException("Option --file requires a local file path");
                }
                String filePath = args.get(++idx);
                if (filePath.isBlank()) {
                    throw new IllegalArgumentException("Option --file path must not be blank");
                }
                files.add(Path.of(filePath));
                idx++;
            } else if (token.toLowerCase(Locale.ROOT).startsWith("--file=")) {
                String filePath = token.substring("--file=".length());
                if (filePath.isBlank()) {
                    throw new IllegalArgumentException("Option --file path must not be blank");
                }
                files.add(Path.of(filePath));
                idx++;
            } else if ("--timeout".equalsIgnoreCase(token)) {
                if (idx + 1 >= args.size()) {
                    throw new IllegalArgumentException("Option --timeout requires a duration value (e.g. 10s, 500ms)");
                }
                timeoutMs = parsePositiveDuration(args.get(++idx));
                idx++;
            } else if (token.toLowerCase(Locale.ROOT).startsWith("--timeout=")) {
                timeoutMs = parsePositiveDuration(token.substring("--timeout=".length()));
                idx++;
            } else if ("--cwd".equalsIgnoreCase(token) || "--dir".equalsIgnoreCase(token)) {
                if (idx + 1 >= args.size()) {
                    throw new IllegalArgumentException("Option " + token + " requires a directory path");
                }
                workingDir = args.get(++idx);
                idx++;
            } else if (token.toLowerCase(Locale.ROOT).startsWith("--cwd=")) {
                workingDir = token.substring("--cwd=".length());
                idx++;
            } else if (token.toLowerCase(Locale.ROOT).startsWith("--dir=")) {
                workingDir = token.substring("--dir=".length());
                idx++;
            } else if ("--env".equalsIgnoreCase(token)) {
                if (idx + 1 >= args.size()) {
                    throw new IllegalArgumentException("Option --env requires a KEY=VALUE pair");
                }
                parseEnvEntry(args.get(++idx), env);
                idx++;
            } else if (token.toLowerCase(Locale.ROOT).startsWith("--env=")) {
                parseEnvEntry(token.substring("--env=".length()), env);
                idx++;
            } else {
                throw new IllegalArgumentException("Unknown option for 'run': " + token);
            }
        }

        if (idx >= args.size()) {
            throw new IllegalArgumentException("Missing command to execute after target/options");
        }

        String command = args.get(idx);
        if (command.isBlank()) {
            throw new IllegalArgumentException("Command must not be blank");
        }
        List<String> commandArgs = (idx + 1 < args.size())
                ? List.copyOf(args.subList(idx + 1, args.size()))
                : List.of();

        return new ParsedRunCommand(
                target,
                command,
                commandArgs,
                useShell,
                streamOutput,
                workingDir,
                Collections.unmodifiableMap(env),
                timeoutMs,
                List.copyOf(files)
        );
    }

    /**
     * Parses optional filter arguments for the {@code tasks} command:
     * {@code [--node <nodeId>] [--status <TaskStatus>]}
     */
    public static ParsedTasksFilter parseTasksFilter(List<String> args) {
        String nodeId = null;
        TaskStatus status = null;

        if (args != null) {
            for (int i = 0; i < args.size(); i++) {
                String token = args.get(i);
                if ("--node".equalsIgnoreCase(token)) {
                    if (i + 1 >= args.size()) {
                        throw new IllegalArgumentException("Option --node requires a node identifier");
                    }
                    nodeId = args.get(++i);
                } else if (token.toLowerCase(Locale.ROOT).startsWith("--node=")) {
                    nodeId = token.substring("--node=".length());
                } else if ("--status".equalsIgnoreCase(token)) {
                    if (i + 1 >= args.size()) {
                        throw new IllegalArgumentException("Option --status requires a task status value");
                    }
                    status = parseTaskStatus(args.get(++i));
                } else if (token.toLowerCase(Locale.ROOT).startsWith("--status=")) {
                    status = parseTaskStatus(token.substring("--status=".length()));
                } else {
                    throw new IllegalArgumentException(
                            "Unknown argument for 'tasks': " + token + " (expected --node <id> or --status <status>)");
                }
            }
        }
        return new ParsedTasksFilter(nodeId, status);
    }

    private static long parsePositiveDuration(String raw) {
        long ms = CliArgs.parseDurationMs(raw);
        if (ms <= 0) {
            throw new IllegalArgumentException("Timeout duration must be positive, got: " + raw);
        }
        return ms;
    }

    private static void parseEnvEntry(String raw, Map<String, String> target) {
        int eq = raw.indexOf('=');
        if (eq <= 0) {
            throw new IllegalArgumentException("Invalid --env format '" + raw + "' (expected KEY=VALUE)");
        }
        String key = raw.substring(0, eq).trim();
        String value = raw.substring(eq + 1);
        if (key.isEmpty()) {
            throw new IllegalArgumentException("Environment variable name must not be blank in '" + raw + "'");
        }
        target.put(key, value);
    }

    private static TaskStatus parseTaskStatus(String raw) {
        try {
            return TaskStatus.valueOf(raw.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException ex) {
            String valid = Arrays.stream(TaskStatus.values())
                    .map(Enum::name)
                    .collect(Collectors.joining(", "));
            throw new IllegalArgumentException("Unknown task status '" + raw + "'. Valid values: " + valid);
        }
    }

    public record ParsedRunCommand(
            String targetExpression,
            String command,
            List<String> commandArgs,
            boolean useShell,
            boolean streamOutput,
            String workingDir,
            Map<String, String> env,
            Long timeoutMsOverride,
            List<Path> files
    ) {
    }

    public record ParsedTasksFilter(String nodeId, TaskStatus status) {
    }
}

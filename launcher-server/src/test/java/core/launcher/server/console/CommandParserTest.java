package core.launcher.server.console;

import core.launcher.common.model.TaskStatus;
import core.launcher.common.util.LamportClock;
import core.launcher.server.ServerConfig;
import core.launcher.server.registry.NodeRegistry;
import core.launcher.server.results.ResultStore;
import core.launcher.server.tasks.TaskManager;
import core.launcher.server.tasks.TaskRepository;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CommandParserTest {

    @TempDir
    Path tempDir;

    @Test
    void tokenizesQuotesEscapesAndWindowsPaths() {
        List<String> tokens = CommandParser.tokenize(
                "run node-1 --timeout 10s --shell \"echo \\\"hi\\\" && dir C:\\Windows\\System32\" 'single arg'");
        assertEquals(List.of(
                "run",
                "node-1",
                "--timeout",
                "10s",
                "--shell",
                "echo \"hi\" && dir C:\\Windows\\System32",
                "single arg"
        ), tokens);
    }

    @Test
    void rejectsUnclosedQuote() {
        assertThrows(IllegalArgumentException.class,
                () -> CommandParser.tokenize("run node-1 \"missing end quote"));
    }

    @Test
    void parsesRunCommandOptionsAndArgs() {
        List<String> tokens = CommandParser.tokenize(
                "all --timeout=15s --shell --stream --file scripts/PrimeWorker.java --file=data/input.txt --cwd /tmp --env MODE=fast --env DEBUG=1 echo hello world");
        CommandParser.ParsedRunCommand parsed = CommandParser.parseRunArguments(tokens);

        assertEquals("all", parsed.targetExpression());
        assertEquals(15_000L, parsed.timeoutMsOverride());
        assertTrue(parsed.useShell());
        assertTrue(parsed.streamOutput());
        assertEquals(List.of(Path.of("scripts/PrimeWorker.java"), Path.of("data/input.txt")), parsed.files());
        assertEquals("/tmp", parsed.workingDir());
        assertEquals("fast", parsed.env().get("MODE"));
        assertEquals("1", parsed.env().get("DEBUG"));
        assertEquals("echo", parsed.command());
        assertEquals(List.of("hello", "world"), parsed.commandArgs());
    }

    @Test
    void rejectsInvalidRunOptionsOrMissingCommand() {
        assertThrows(IllegalArgumentException.class,
                () -> CommandParser.parseRunArguments(List.of("node-1", "--unknown-flag", "echo")));
        assertThrows(IllegalArgumentException.class,
                () -> CommandParser.parseRunArguments(List.of("node-1", "--timeout", "10s")));
        assertThrows(IllegalArgumentException.class,
                () -> CommandParser.parseRunArguments(List.of("node-1", "--timeout", "0s", "echo")));
        assertThrows(IllegalArgumentException.class,
                () -> CommandParser.parseRunArguments(List.of("node-1", "--file")));
        assertThrows(IllegalArgumentException.class,
                () -> CommandParser.parseRunArguments(List.of("node-1", "--file=", "echo")));
    }

    @Test
    void parsesTasksFilterOptions() {
        CommandParser.ParsedTasksFilter filter = CommandParser.parseTasksFilter(
                List.of("--node", "node-2", "--status=completed"));
        assertEquals("node-2", filter.nodeId());
        assertEquals(TaskStatus.COMPLETED, filter.status());

        CommandParser.ParsedTasksFilter empty = CommandParser.parseTasksFilter(List.of());
        assertNull(empty.nodeId());
        assertNull(empty.status());

        assertThrows(IllegalArgumentException.class,
                () -> CommandParser.parseTasksFilter(List.of("--status", "NOT_A_STATUS")));
    }

    @Test
    void operatorConsoleHandlesAllCommandsAndInvalidInputsSafely() {
        ServerConfig config = new ServerConfig(
                "127.0.0.1", 54321, 1000L, 2, 4, 30_000L, 65_536,
                tempDir.resolve("results"), tempDir.resolve("wal.jsonl"),
                "", "WARN", null, false, "ERROR"
        );
        NodeRegistry registry = new NodeRegistry(config);
        TaskRepository repo = new TaskRepository();
        TaskManager manager = new TaskManager(config, registry, repo, new ResultStore(config.resultsDir()), new LamportClock());

        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        OperatorConsole console = new OperatorConsole(
                config, registry, repo, manager,
                new BufferedReader(new StringReader("")),
                new PrintStream(baos, true, StandardCharsets.UTF_8),
                () -> {}
        );

        assertTrue(console.executeLine("help"));
        assertTrue(console.executeLine("nodes"));
        assertTrue(console.executeLine("tasks"));
        assertTrue(console.executeLine("events off"));
        assertFalse(console.isEventsEnabled());
        assertTrue(console.executeLine("events on"));
        assertTrue(console.isEventsEnabled());
        assertTrue(console.executeLine("stream on"));
        assertTrue(console.isStreamAllEnabled());
        assertTrue(console.executeLine("stream off"));
        assertFalse(console.isStreamAllEnabled());
        assertTrue(console.executeLine("unknown-cmd"));
        assertTrue(console.executeLine("task task-999"));
        assertTrue(console.executeLine("run node-1 \"unclosed"));
        assertFalse(console.executeLine("exit"));

        String output = baos.toString(StandardCharsets.UTF_8);
        assertTrue(output.contains("Available commands:"));
        assertTrue(output.contains("No execution nodes registered yet."));
        assertTrue(output.contains("Unknown command: 'unknown-cmd'"));
        assertTrue(output.contains("Error: Task not found: task-999"));
        assertTrue(output.contains("Shutting down server..."));
    }
}

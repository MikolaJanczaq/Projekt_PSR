package core.launcher.agent.exec;

import core.launcher.common.model.TaskResult;
import core.launcher.common.model.TaskSpec;
import core.launcher.common.model.TaskStatus;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ProcessRunnerTest {

    private static final boolean IS_WINDOWS =
            System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");

    private final ProcessRunner runner = new ProcessRunner("");

    @Test
    void runsDirectCommandAndCapturesOutput() {
        TaskSpec spec = new TaskSpec(
                "t-direct", null, "java", List.of("-version"),
                false, null, Map.of(), 10_000L, 65_536
        );
        AtomicLong pid = new AtomicLong(-1);
        TaskResult result = runner.run(
                "node-1", spec, new ProcessRunner.ExecutionHandle(),
                (p, ts) -> pid.set(p), null
        );

        assertEquals(TaskStatus.COMPLETED, result.status());
        assertEquals(0, result.exitCode());
        assertTrue(pid.get() > 0);
        assertFalse((result.stdout() + result.stderr()).isBlank());
    }

    @Test
    void runsShellCommandCapturingStdoutStderrAndNonZeroExitCode() {
        String cmd = IS_WINDOWS
                ? "echo OUT_LINE & echo ERR_LINE 1>&2 & exit /b 42"
                : "echo OUT_LINE; echo ERR_LINE 1>&2; exit 42";
        TaskSpec spec = new TaskSpec(
                "t-shell", null, cmd, List.of(),
                true, null, Map.of(), 10_000L, 65_536
        );

        TaskResult result = runner.run(
                "node-1", spec, new ProcessRunner.ExecutionHandle(), null, null);

        assertEquals(TaskStatus.COMPLETED, result.status());
        assertEquals(42, result.exitCode());
        assertTrue(result.stdout().contains("OUT_LINE"));
        assertTrue(result.stderr().contains("ERR_LINE"));
    }

    @Test
    void returnsFailedStatusForNonExistentExecutable() {
        TaskSpec spec = new TaskSpec(
                "t-missing", null, "non_existent_binary_psr_xyz_12345", List.of(),
                false, null, Map.of(), 10_000L, 65_536
        );

        TaskResult result = runner.run(
                "node-1", spec, new ProcessRunner.ExecutionHandle(), null, null);

        assertEquals(TaskStatus.FAILED, result.status());
        assertNotNull(result.errorMessage());
    }

    @Test
    void enforcesTimeoutAndKillsProcessTree() {
        String cmd = IS_WINDOWS ? "ping -n 15 127.0.0.1" : "sleep 15";
        TaskSpec spec = new TaskSpec(
                "t-timeout", null, cmd, List.of(),
                true, null, Map.of(), 800L, 65_536
        );

        TaskResult result = runner.run(
                "node-1", spec, new ProcessRunner.ExecutionHandle(), null, null);

        assertEquals(TaskStatus.TIMEOUT, result.status());
        assertTrue(result.durationMs() < 6_000L, "Timed-out process should be killed promptly");
    }

    @Test
    void cancelsRunningProcessViaExecutionHandle() throws Exception {
        String cmd = IS_WINDOWS ? "ping -n 15 127.0.0.1" : "sleep 15";
        TaskSpec spec = new TaskSpec(
                "t-cancel", null, cmd, List.of(),
                true, null, Map.of(), 15_000L, 65_536
        );
        ProcessRunner.ExecutionHandle handle = new ProcessRunner.ExecutionHandle();
        CountDownLatch started = new CountDownLatch(1);
        TaskResult[] resultHolder = new TaskResult[1];

        Thread worker = new Thread(() -> resultHolder[0] = runner.run(
                "node-1", spec, handle, (p, ts) -> started.countDown(), null));
        worker.start();

        assertTrue(started.await(5, TimeUnit.SECONDS));
        assertTrue(handle.cancel());
        worker.join(5_000L);

        assertNotNull(resultHolder[0]);
        assertEquals(TaskStatus.CANCELLED, resultHolder[0].status());
    }

    @Test
    void truncatesOutputWhenExceedingMaxOutputBytes() {
        String cmd = IS_WINDOWS
                ? "for /L %i in (1,1,150) do echo 0123456789ABCDEF0123456789ABCDEF"
                : "i=0; while [ $i -lt 150 ]; do echo 0123456789ABCDEF0123456789ABCDEF; i=$((i+1)); done";
        TaskSpec spec = new TaskSpec(
                "t-trunc", null, cmd, List.of(),
                true, null, Map.of(), 10_000L, 1024
        );

        TaskResult result = runner.run(
                "node-1", spec, new ProcessRunner.ExecutionHandle(), null, null);

        assertEquals(TaskStatus.COMPLETED, result.status());
        assertTrue(result.outputTruncated(), "Output should be marked truncated");
        assertTrue(result.stdout().length() <= 1100);
    }
}

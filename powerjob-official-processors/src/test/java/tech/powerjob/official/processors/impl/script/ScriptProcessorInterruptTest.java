package tech.powerjob.official.processors.impl.script;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;
import tech.powerjob.official.processors.TestUtils;
import tech.powerjob.worker.core.processor.ProcessResult;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/**
 * A job is stopped or times out by interrupting its processor
 *
 * @author Echo009
 * @since 2026/12/29
 */
@DisabledOnOs(OS.WINDOWS)
class ScriptProcessorInterruptTest {

    @TempDir
    Path directory;

    private final ExecutorService executor = Executors.newSingleThreadExecutor();
    private Path pidFile;

    @BeforeEach
    void setUp() {
        pidFile = directory.resolve("pid");
    }

    @AfterEach
    void tearDown() throws Exception {
        executor.shutdownNow();
        if (Files.exists(pidFile) && isAlive()) {
            new ProcessBuilder("kill", "-9", pid()).start().waitFor();
        }
    }

    @Test
    void interruptedScriptFailsAndItsProcessIsTerminated() throws Exception {
        Future<Thread> thread = executor.submit(Thread::currentThread);
        Future<ProcessResult> result = executor.submit(() -> new ShellProcessor().process(TestUtils.genTaskContext(
                "echo started\necho $$ > " + pidFile + ".tmp\nmv " + pidFile + ".tmp " + pidFile + "\nexec sleep 60\n")));
        await(() -> Files.exists(pidFile));
        assertTrue(isAlive());

        thread.get().interrupt();

        ProcessResult processResult = result.get(5, TimeUnit.SECONDS);
        assertFalse(processResult.isSuccess(), processResult.getMsg());
        await(() -> !isAlive());
    }

    @Test
    void exitCodeStillDecidesTheResult() throws Exception {
        ProcessResult succeeded = new ShellProcessor().process(TestUtils.genTaskContext("echo output"));
        assertTrue(succeeded.isSuccess());
        assertTrue(succeeded.getMsg().contains("output"), succeeded.getMsg());
        assertFalse(new ShellProcessor().process(TestUtils.genTaskContext("exit 3")).isSuccess());
    }

    private String pid() throws Exception {
        return new String(Files.readAllBytes(pidFile), StandardCharsets.UTF_8).trim();
    }

    private boolean isAlive() throws Exception {
        return new ProcessBuilder("kill", "-0", pid()).start().waitFor() == 0;
    }

    private static void await(Condition condition) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (!condition.isMet()) {
            assertTrue(System.nanoTime() < deadline, "timeout");
            Thread.sleep(20);
        }
    }

    private interface Condition {
        boolean isMet() throws Exception;
    }
}

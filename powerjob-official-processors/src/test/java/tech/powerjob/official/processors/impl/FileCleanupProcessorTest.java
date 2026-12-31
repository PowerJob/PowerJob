package tech.powerjob.official.processors.impl;

import com.alibaba.fastjson.JSONArray;
import com.alibaba.fastjson.JSONObject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tech.powerjob.official.processors.TestUtils;
import tech.powerjob.official.processors.util.SecurityUtils;
import tech.powerjob.worker.core.processor.ProcessResult;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/**
 * test FileCleanupProcessor, which really deletes files: never let it search outside the temporary directory
 *
 * @author tjq
 * @since 2021/2/1
 */
class FileCleanupProcessorTest {

    private static final String WORKER_SCRIPT = "(shell|python)_[0-9]*\\.(sh|py)";

    @TempDir
    Path directory;

    @AfterEach
    void tearDown() {
        System.clearProperty(SecurityUtils.ENABLE_FILE_CLEANUP_PROCESSOR);
    }

    @Test
    void deletesMatchingFilesInAllSubdirectories() throws Exception {
        File log = createFile("app.log", 0);
        File nestedLog = createFile("a/b/nested.log", 0);
        File other = createFile("a/app.txt", 0);

        assertCleaned(2, clean(directory, "[\\s\\S]*log", 0));

        assertFalse(log.exists());
        assertFalse(nestedLog.exists());
        assertTrue(other.exists());
    }

    /**
     * The scripts left by the workers are cleaned in this way. GitHub#136
     */
    @Test
    void deletesOnlyExpiredWorkerScripts() throws Exception {
        File expiredShell = createFile("shell_158671537124147264.sh", 48);
        File expiredPython = createFile("python_158671537124147264.py", 48);
        File freshShell = createFile("shell_158671537124147265.sh", 1);
        File userScript = createFile("deploy.sh", 48);

        assertCleaned(2, clean(directory, WORKER_SCRIPT, 24));

        assertFalse(expiredShell.exists());
        assertFalse(expiredPython.exists());
        assertTrue(freshShell.exists());
        assertTrue(userScript.exists());
    }

    @Test
    void invalidDirectoryOrPatternIsSkipped() throws Exception {
        File file = createFile("app.log", 48);

        assertCleaned(0, clean(directory.resolve("missing"), ".*", 0));
        assertCleaned(0, clean(file.toPath(), ".*", 0));
        assertCleaned(0, clean(directory, "", 0));

        assertTrue(file.exists());
    }

    @Test
    void isDisabledByDefault() throws Exception {
        assertFalse(new FileCleanupProcessor().preProcess(TestUtils.genTaskContext("[]")).isSuccess());

        System.setProperty(SecurityUtils.ENABLE_FILE_CLEANUP_PROCESSOR, Boolean.TRUE.toString());
        assertTrue(new FileCleanupProcessor().preProcess(TestUtils.genTaskContext("[]")).isSuccess());
    }

    private File createFile(String name, int ageInHours) throws Exception {
        Path path = directory.resolve(name);
        Files.createDirectories(path.getParent());
        File file = Files.createFile(path).toFile();
        assertTrue(file.setLastModified(System.currentTimeMillis() - TimeUnit.HOURS.toMillis(ageInHours)));
        return file;
    }

    private static ProcessResult clean(Path dirPath, String filePattern, int retentionTime) throws Exception {
        JSONObject params = new JSONObject();
        params.put("dirPath", dirPath.toString());
        params.put("filePattern", filePattern);
        params.put("retentionTime", retentionTime);
        JSONArray array = new JSONArray();
        array.add(params);
        return new FileCleanupProcessor().process(TestUtils.genTaskContext(array.toJSONString()));
    }

    private static void assertCleaned(int expected, ProcessResult result) {
        assertTrue(result.isSuccess());
        assertTrue(result.getMsg().endsWith(",clean:" + expected), result.getMsg());
    }
}

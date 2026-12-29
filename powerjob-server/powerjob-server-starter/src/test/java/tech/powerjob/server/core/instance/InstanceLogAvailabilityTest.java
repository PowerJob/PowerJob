package tech.powerjob.server.core.instance;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.scheduling.concurrent.ConcurrentTaskExecutor;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.TransactionTemplate;
import tech.powerjob.common.enums.InstanceStatus;
import tech.powerjob.common.enums.LogLevel;
import tech.powerjob.common.model.InstanceLogContent;
import tech.powerjob.server.common.utils.OmsFileUtils;
import tech.powerjob.server.extension.dfs.*;
import tech.powerjob.server.persistence.local.LocalInstanceLogDO;
import tech.powerjob.server.persistence.local.LocalInstanceLogRepository;
import tech.powerjob.server.persistence.remote.model.InstanceInfoDO;
import tech.powerjob.server.persistence.remote.repository.InstanceInfoRepository;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class InstanceLogAvailabilityTest {
    @TempDir Path temporary;

    @Test void earlyQueryDoesNotReplaceLogsReportedBeforeSync() throws Exception {
        node("owner", "early-query-archive");
    }

    @Test void independentServerCanReadArchiveAfterAnEarlierMiss() throws Exception {
        node("reader", "early-query");
        node("owner", "archive");
        node("reader", "read-archive");
    }

    @Test void syncWithoutLogsDoesNotArchivePlaceholderOrDeleteLocalData() throws Exception {
        node("owner", "early-sync");
    }

    @Test void placeholderFromPreviousVersionDoesNotHideSharedArchive() throws Exception {
        node("owner", "archive");
        node("reader", "legacy-placeholder-read");
    }

    @Test void placeholderFromPreviousVersionDoesNotReplaceNewLocalReports() throws Exception {
        node("owner", "legacy-placeholder-archive");
    }

    @Test void validStableFileAndRepeatedSyncKeepTheSameBytes() throws Exception {
        node("owner", "stable-cache");
    }

    @Test void logsReportedAfterTheArchiveAreRemovedAndTheArchiveIsShownAgain() throws Exception {
        node("owner", "clean-late-logs");
    }

    @Test void archiveWhichCouldNotBeUploadedIsUploadedWithoutTheLogsReportedLater() throws Exception {
        node("owner", "clean-upload-failed");
    }

    @Test void partOfTheLogsDoesNotReplaceTheArchiveOfAnotherServer() throws Exception {
        node("owner", "archive");
        node("former-owner", "clean-part-of-logs");
    }

    @Test void finishedInstanceWhichWasNeverArchivedIsArchived() throws Exception {
        node("owner", "clean-never-archived");
    }

    @Test void logsOfUnfinishedOrJustFinishedInstanceAreKept() throws Exception {
        node("owner", "clean-unfinished");
    }

    @Test void logsAreKeptIfTheArchiveCanNotBeQueried() throws Exception {
        node("owner", "clean-query-failed");
    }

    @Test void instanceRetriedDuringTheCheckIsNotCleaned() throws Exception {
        node("owner", "clean-retried");
    }

    /** The default charset depends on the environment, for example it is ASCII without LANG. GitHub#913 */
    @Test void logsDoNotDependOnTheDefaultCharset() throws Exception {
        node("owner", "page", "-Dfile.encoding=US-ASCII");
        node("reader", "read-archive", "-Dfile.encoding=GBK");
    }

    private void node(String name, String scenario, String... options) throws Exception {
        Path home = temporary.resolve(name);
        Path dfs = temporary.resolve("shared-dfs");
        Files.createDirectories(home); Files.createDirectories(dfs);
        Path output = temporary.resolve(name + "-" + scenario + ".log");
        String classpath = System.getProperty("surefire.test.class.path", System.getProperty("java.class.path"));
        // OmsFileUtils fixes user.home in a static field: separate JVMs model separate Server caches
        // without changing the test runner's home or touching a real PowerJob workspace.
        List<String> command = new ArrayList<>(Arrays.asList(Paths.get(System.getProperty("java.home"), "bin", "java").toString(), "-Duser.home=" + home));
        command.addAll(Arrays.asList(options));
        command.addAll(Arrays.asList("-cp", classpath, Node.class.getName(), scenario, dfs.toString()));
        Process process = new ProcessBuilder(command)
                .redirectErrorStream(true).redirectOutput(output.toFile()).start();
        if (!process.waitFor(60, TimeUnit.SECONDS)) {
            process.destroyForcibly();
            fail("Isolated log service probe exceeded deadline");
        }
        assertEquals(0, process.exitValue(), new String(Files.readAllBytes(output), StandardCharsets.UTF_8));
    }

    /** Invoked only in a child JVM whose entire home is a JUnit temporary directory. */
    public static final class Node {
        private static final long INSTANCE = 40L;
        private static final String NO_LOG = "SYSTEM: There is no online log for this job instance.";
        private final List<LocalInstanceLogDO> rows = new ArrayList<>();
        private final LocalInstanceLogRepository repository = mock(LocalInstanceLogRepository.class);
        private final InstanceLogService service = new InstanceLogService();
        private final InstanceInfoRepository instances = mock(InstanceInfoRepository.class);
        private final InstanceInfoDO instance = new InstanceInfoDO();
        private final DirectoryDfs dfs;

        private Node(Path shared) {
            dfs = new DirectoryDfs(shared);
            when(repository.saveAll(anyList())).thenAnswer(call -> {
                List<LocalInstanceLogDO> input = call.getArgument(0); rows.addAll(input); return input;
            });
            when(repository.findByInstanceIdOrderByLogTime(INSTANCE)).thenAnswer(call -> new ArrayList<>(rows).stream());
            when(repository.deleteByInstanceId(INSTANCE)).thenAnswer(call -> { long size = rows.size(); rows.clear(); return size; });
            PlatformTransactionManager transactions = mock(PlatformTransactionManager.class);
            when(transactions.getTransaction(any())).thenReturn(mock(TransactionStatus.class));
            ReflectionTestUtils.setField(service, "localTransactionTemplate", new TransactionTemplate(transactions));
            ReflectionTestUtils.setField(service, "localInstanceLogRepository", repository);
            ReflectionTestUtils.setField(service, "dFsService", dfs);
            ReflectionTestUtils.setField(service, "instanceMetadataService", mock(InstanceMetadataService.class));
            ReflectionTestUtils.setField(service, "instanceInfoRepository", instances);
            instance.setInstanceId(INSTANCE);
            when(instances.findByInstanceIdInAndStatusInAndGmtModifiedBefore(anyList(), anyList(), any())).thenAnswer(call -> {
                boolean matched = call.<List<Long>>getArgument(0).contains(INSTANCE) && call.<List<Integer>>getArgument(1).contains(instance.getStatus())
                        && instance.getGmtModified().before(call.getArgument(2));
                return matched ? Collections.singletonList(instance) : Collections.emptyList();
            });
            ReflectionTestUtils.setField(service, "powerJobBackgroundPool", new ConcurrentTaskExecutor(Runnable::run));
        }

        public static void main(String[] args) throws Exception {
            new Node(Paths.get(args[1])).execute(args[0]);
        }

        private void execute(String scenario) throws Exception {
            switch (scenario) {
                case "early-query":
                    assertEquals(NO_LOG, read(service.downloadInstanceLog(INSTANCE)));
                    return;
                case "early-query-archive":
                    assertEquals(NO_LOG, read(service.downloadInstanceLog(INSTANCE)));
                    archive(true);
                    return;
                case "archive":
                    archive();
                    return;
                case "page":
                    submitLogs();
                    assertRealLogs(service.fetchInstanceLog(1L, INSTANCE, 0L).getData());
                    rows.clear();
                    archive();
                    return;
                case "early-sync":
                    service.sync(INSTANCE);
                    assertFalse(Files.exists(dfs.archived()), "A missing log is not an archive");
                    verify(repository, never()).deleteByInstanceId(INSTANCE);
                    archive();
                    return;
                case "legacy-placeholder-read":
                    placeholder();
                    readArchive();
                    return;
                case "read-archive":
                    readArchive();
                    return;
                case "legacy-placeholder-archive":
                    placeholder();
                    archive();
                    return;
                case "stable-cache":
                    archive();
                    byte[] original = Files.readAllBytes(stable());
                    Files.delete(dfs.archived());
                    assertArrayEquals(original, Files.readAllBytes(service.downloadInstanceLog(INSTANCE).toPath()));
                    service.sync(INSTANCE);
                    assertArrayEquals(original, Files.readAllBytes(dfs.archived()));
                    verify(repository, times(1)).findByInstanceIdOrderByLogTime(INSTANCE);
                    assertEquals(0, dfs.downloads);
                    return;
                case "clean-late-logs":
                    archive();
                    submitLateLog();
                    silentFor(11);
                    changedTo(InstanceStatus.STOPPED, 11);
                    service.timingCheck();
                    assertTrue(rows.isEmpty());
                    assertRealLogs(read(service.downloadInstanceLog(INSTANCE)));
                    assertRealLogs(new String(Files.readAllBytes(dfs.archived()), StandardCharsets.UTF_8));
                    return;
                case "clean-upload-failed":
                    archive();
                    Files.delete(dfs.archived());
                    submitLateLog();
                    silentFor(11);
                    changedTo(InstanceStatus.STOPPED, 11);
                    service.timingCheck();
                    assertTrue(rows.isEmpty());
                    assertRealLogs(new String(Files.readAllBytes(dfs.archived()), StandardCharsets.UTF_8));
                    return;
                case "clean-part-of-logs":
                    submitLateLog();
                    silentFor(11);
                    changedTo(InstanceStatus.SUCCEED, 11);
                    service.timingCheck();
                    readArchive();
                    assertRealLogs(new String(Files.readAllBytes(dfs.archived()), StandardCharsets.UTF_8));
                    return;
                case "clean-never-archived":
                    submitLogs();
                    silentFor(11);
                    changedTo(InstanceStatus.FAILED, 11);
                    service.timingCheck();
                    assertRealLogs(new String(Files.readAllBytes(dfs.archived()), StandardCharsets.UTF_8));
                    assertTrue(rows.isEmpty());
                    service.timingCheck();
                    verify(instances, times(1)).findByInstanceIdInAndStatusInAndGmtModifiedBefore(anyList(), anyList(), any());
                    return;
                case "clean-unfinished":
                    submitLogs();
                    silentFor(60);
                    changedTo(InstanceStatus.RUNNING, 60);
                    service.timingCheck();
                    assertEquals(2, rows.size(), "A running instance may be silent for a long time");
                    changedTo(InstanceStatus.SUCCEED, 9);
                    service.timingCheck();
                    assertEquals(2, rows.size(), "The last logs may still be on the way");
                    assertFalse(Files.exists(dfs.archived()));
                    return;
                case "clean-query-failed":
                    submitLogs();
                    silentFor(11);
                    changedTo(InstanceStatus.SUCCEED, 11);
                    dfs.down = true;
                    service.timingCheck();
                    assertEquals(2, rows.size());
                    dfs.down = false;
                    service.timingCheck();
                    assertRealLogs(new String(Files.readAllBytes(dfs.archived()), StandardCharsets.UTF_8));
                    return;
                case "clean-retried":
                    submitLogs();
                    silentFor(11);
                    changedTo(InstanceStatus.SUCCEED, 11);
                    when(instances.findByInstanceIdInAndStatusInAndGmtModifiedBefore(anyList(), anyList(), any())).thenAnswer(call -> {
                        submitLateLog();
                        return Collections.singletonList(instance);
                    });
                    service.timingCheck();
                    assertEquals(3, rows.size());
                    assertFalse(Files.exists(dfs.archived()));
                    return;
                default: throw new AssertionError("Unknown fixture scenario");
            }
        }

        private void submitLateLog() {
            service.submitLogs("worker:27777", Collections.singletonList(new InstanceLogContent(INSTANCE, 1700000002000L, LogLevel.INFO.getV(), "late")));
        }

        private void silentFor(int minutes) {
            Map<?, ?> reported = (Map<?, ?>) ReflectionTestUtils.getField(service, "reportedInstances");
            reported.values().forEach(x -> ReflectionTestUtils.setField(x, "lastReportTime", minutesAgo(minutes)));
        }

        private void changedTo(InstanceStatus status, int minutes) {
            instance.setStatus(status.getV());
            instance.setGmtModified(new Date(minutesAgo(minutes)));
        }

        private static long minutesAgo(int minutes) { return System.currentTimeMillis() - TimeUnit.MINUTES.toMillis(minutes); }

        private void archive() throws Exception {
            archive(false);
        }

        private void archive(boolean inspectLiveLog) throws Exception {
            submitLogs();
            if (inspectLiveLog) assertRealLogs(read(service.downloadInstanceLog(INSTANCE)));
            service.sync(INSTANCE);
            String archived = new String(Files.readAllBytes(dfs.archived()), StandardCharsets.UTF_8);
            assertRealLogs(archived);
            assertTrue(rows.isEmpty(), "Local rows are removed only after generating the real archive");
            assertArrayEquals(Files.readAllBytes(dfs.archived()), Files.readAllBytes(stable()));
            assertArrayEquals(Files.readAllBytes(dfs.archived()), Files.readAllBytes(service.downloadInstanceLog(INSTANCE).toPath()));
        }

        private void submitLogs() {
            service.submitLogs("worker:27777", Arrays.asList(
                    new InstanceLogContent(INSTANCE, 1700000000000L, LogLevel.INFO.getV(), "first-中文😀"),
                    new InstanceLogContent(INSTANCE, 1700000001000L, LogLevel.INFO.getV(), "second-quote\"&")));
            assertEquals(2, rows.size());
        }

        private void readArchive() throws Exception {
            assertTrue(rows.isEmpty(), "Reader has no local report data");
            File file = service.downloadInstanceLog(INSTANCE);
            assertRealLogs(read(file));
            assertArrayEquals(Files.readAllBytes(dfs.archived()), Files.readAllBytes(file.toPath()));
            assertEquals(1, dfs.downloads, "Earlier DFS miss must not suppress a later download");
            assertEquals(read(file), read(service.downloadInstanceLog(INSTANCE)));
            assertEquals(1, dfs.downloads, "Valid stable file should remain cached");
        }

        private void placeholder() throws Exception {
            Files.createDirectories(stable().getParent());
            Files.write(stable(), NO_LOG.getBytes(StandardCharsets.UTF_8));
        }

        private static Path stable() { return Paths.get(OmsFileUtils.genLogDirPath(), INSTANCE + "-stable.log"); }
        private static String read(File file) throws Exception { return new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8); }
        private static void assertRealLogs(String value) {
            assertTrue(value.contains("[worker:27777] INFO first-中文😀"), value);
            assertTrue(value.contains("[worker:27777] INFO second-quote\"&"), value);
            assertEquals(2, value.split("\\r?\\n").length);
            assertFalse(value.contains(NO_LOG));
        }

        private static final class DirectoryDfs implements DFsService {
            private final Path directory;
            private int downloads;
            private boolean down;
            private DirectoryDfs(Path directory) { this.directory = directory; }
            private Path archived() { return directory.resolve("oms-" + INSTANCE + ".log"); }
            @Override public void store(StoreRequest request) throws Exception {
                assertEquals("oms-" + INSTANCE + ".log", request.getFileLocation().getName());
                Files.copy(request.getLocalFile().toPath(), archived(), StandardCopyOption.REPLACE_EXISTING);
            }
            @Override public void download(DownloadRequest request) throws Exception {
                assertEquals("oms-" + INSTANCE + ".log", request.getFileLocation().getName());
                Files.copy(archived(), request.getTarget().toPath(), StandardCopyOption.REPLACE_EXISTING); downloads++;
            }
            @Override public Optional<FileMeta> fetchFileMeta(FileLocation location) throws Exception {
                if (down) throw new IOException("storage is down");
                return Files.exists(archived()) ? Optional.of(new FileMeta().setLength(Files.size(archived()))) : Optional.empty();
            }
        }
    }
}

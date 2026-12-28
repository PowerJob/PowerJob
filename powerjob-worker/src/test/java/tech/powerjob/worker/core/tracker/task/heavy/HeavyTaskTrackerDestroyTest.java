package tech.powerjob.worker.core.tracker.task.heavy;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tech.powerjob.common.PowerSerializable;
import tech.powerjob.common.enums.ExecuteType;
import tech.powerjob.common.enums.InstanceStatus;
import tech.powerjob.common.enums.TimeExpressionType;
import tech.powerjob.common.model.WorkerAppInfo;
import tech.powerjob.common.request.ServerScheduleJobReq;
import tech.powerjob.common.request.TaskTrackerReportInstanceStatusReq;
import tech.powerjob.common.response.AskResponse;
import tech.powerjob.common.utils.CommonUtils;
import tech.powerjob.remote.framework.base.URL;
import tech.powerjob.remote.framework.transporter.Protocol;
import tech.powerjob.remote.framework.transporter.Transporter;
import tech.powerjob.worker.background.discovery.ServerDiscoveryService;
import tech.powerjob.worker.common.WorkerRuntime;
import tech.powerjob.worker.common.constants.StoreStrategy;
import tech.powerjob.worker.common.constants.TaskStatus;
import tech.powerjob.worker.core.tracker.manager.HeavyTaskTrackerManager;
import tech.powerjob.worker.persistence.InterceptedDatabase;
import tech.powerjob.worker.persistence.TaskDO;
import tech.powerjob.worker.pojo.request.TaskTrackerStartTaskReq;
import tech.powerjob.worker.pojo.request.TaskTrackerStopInstanceReq;

import java.lang.reflect.Field;
import java.time.Duration;
import java.util.Collections;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.*;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.function.Consumer;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.*;
import static tech.powerjob.worker.persistence.InterceptedDatabase.tasks;

/**
 * All heavy tasks of a worker share one H2 database, which is closed if a thread is interrupted while it reads or writes the file.
 *
 * @author Echo009
 * @since 2026/12/27
 */
class HeavyTaskTrackerDestroyTest {

    private static final long INSTANCE_ID = 1179L;
    private static final long OTHER_INSTANCE_ID = 1180L;
    private static final String WORKER = "127.0.0.1:27777";
    private static final String SERVER = "127.0.0.1:10010";

    private final List<PowerSerializable> requests = new CopyOnWriteArrayList<>();
    /**
     * The first tracker, a retry doesn't replace it.
     */
    private final CompletableFuture<HeavyTaskTracker> tracker = new CompletableFuture<>();
    private InterceptedDatabase database;
    private Consumer<TaskTrackerStartTaskReq> onDispatch = task -> {
    };
    private Runnable onResult = () -> {
    };

    @BeforeEach
    void setUp() throws Exception {
        database = new InterceptedDatabase(StoreStrategy.MEMORY);
    }

    @AfterEach
    void tearDown() {
        Optional.ofNullable(HeavyTaskTrackerManager.getTaskTracker(INSTANCE_ID)).ifPresent(HeavyTaskTracker::stopTask);
        // It's still there if stopping has failed.
        HeavyTaskTrackerManager.removeTaskTracker(INSTANCE_ID);
    }

    @Test
    void stoppingDoesNotInterruptThreadsWhichUseTheDatabase() throws Exception {
        CompletableFuture<Boolean> interrupted = new CompletableFuture<>();
        database.whileQuerying.set(() -> {
            stop();
            interrupted.complete(Thread.currentThread().isInterrupted());
        });

        start(ExecuteType.MAP, TimeExpressionType.API, null);

        assertFalse(interrupted.get(5, TimeUnit.SECONDS));
        assertDestroyed();
    }

    /**
     * This is what users run into: "The database has been closed [90098]" for all heavy tasks of the worker.
     */
    @Test
    void otherTasksCanStillUseTheDatabaseFileAfterATaskIsStopped() throws Exception {
        database = new InterceptedDatabase(StoreStrategy.DISK);
        database.batchSave(tasks(OTHER_INSTANCE_ID, 5000));
        database.disableCache();
        database.whileQuerying.set(() -> {
            stop();
            database.countTasks(OTHER_INSTANCE_ID);
        });

        start(ExecuteType.MAP, TimeExpressionType.API, null);
        assertDestroyed();

        assertEquals(5000, database.countTasks(OTHER_INSTANCE_ID));
        assertTrue(database.batchSave(tasks(OTHER_INSTANCE_ID + 1, 1)));
    }

    @Test
    void remainingSubTasksAreNotDispatchedAfterTheTaskIsStopped() throws Exception {
        database.batchSave(tasks(INSTANCE_ID, 99));
        onDispatch = task -> {
            if (dispatchedTasks() == 20) {
                stop();
            }
        };

        start(ExecuteType.MAP, TimeExpressionType.API, null);
        assertDestroyed();

        assertEquals(20, dispatchedTasks());
    }

    @Test
    void subTaskIsNotSentIfTheTaskIsStoppedWhileItIsUpdated() throws Exception {
        database.whileUpdating.set(this::stop);

        start(ExecuteType.MAP, TimeExpressionType.API, null);
        assertDestroyed();

        assertEquals(0, dispatchedTasks());
    }

    @Test
    void remainingSubTasksAreNotMistakenForThoseOfARetry() throws Exception {
        database.batchSave(tasks(INSTANCE_ID, 99));
        onDispatch = task -> {
            onDispatch = ignore -> {
            };
            stop();
            // The sub tasks of the retry have the same IDs.
            database.batchSave(tasks(INSTANCE_ID, 99));
            start(ExecuteType.MAP, TimeExpressionType.API, null);
        };

        start(ExecuteType.MAP, TimeExpressionType.API, null);
        assertThreadsExit();

        assertTimeoutPreemptively(Duration.ofSeconds(3), () -> {
            while (dispatchedTasks() < 101) {
                Thread.sleep(10);
            }
        }, "1 by the stopped tracker, and all 100 by the retry");
        assertEquals(101, dispatchedTasks());
    }

    @Test
    void subTasksAreNotLeftBehindIfTheTaskIsStoppedWhileTheyAreSaved() throws Exception {
        start(ExecuteType.MAP, TimeExpressionType.API, null);
        CompletableFuture<Void> stopped = stopDuringNextSave();

        tracker.join().submitTask(tasks(INSTANCE_ID, 100));
        stopped.get(5, TimeUnit.SECONDS);
        assertDestroyed();

        start(ExecuteType.MAP, TimeExpressionType.API, null);
        assertTrue(HeavyTaskTrackerManager.getTaskTracker(INSTANCE_ID).submitTask(tasks(INSTANCE_ID, 100)), "the sub tasks of a retry have the same IDs");
    }

    @Test
    void subTasksAreNotSavedIfTheTaskIsStoppedJustBefore() throws Exception {
        start(ExecuteType.MAP, TimeExpressionType.API, null);
        Field saveLock = HeavyTaskTracker.class.getDeclaredField("saveLock");
        saveLock.setAccessible(true);
        // At this point, submitTask has already checked that the task hasn't ended.
        saveLock.set(tracker.join(), new ReentrantReadWriteLock() {
            @Override
            public ReadLock readLock() {
                stop();
                return super.readLock();
            }
        });

        tracker.join().submitTask(tasks(INSTANCE_ID, 100));

        assertDestroyed();
    }

    /**
     * Deleting many tasks takes seconds. If requests which have passed the check in submitTask waited for it, those of other tasks would be delayed, and could time out.
     */
    @Test
    void subTasksAreIgnoredWhileTheOthersAreBeingDeleted() throws Exception {
        start(ExecuteType.MAP, TimeExpressionType.API, null);
        database.whileDeleting.set(() -> assertTrue(assertTimeoutPreemptively(Duration.ofSeconds(5), () -> tracker.join().saveTasks(tasks(INSTANCE_ID, 100)))));

        stop();

        assertDestroyed();
    }

    /**
     * Otherwise its tasks would be deleted as well.
     */
    @Test
    void retryIsNotCreatedBeforeEverythingHasBeenDeleted() throws Exception {
        start(ExecuteType.MAP, TimeExpressionType.API, null);
        database.whileDeleting.set(() -> {
            start(ExecuteType.MAP, TimeExpressionType.API, null);
            assertSame(tracker.join(), HeavyTaskTrackerManager.getTaskTracker(INSTANCE_ID));
        });

        stop();

        assertDestroyed();
    }

    @Test
    void subTasksCanBeSavedAtTheSameTime() throws Exception {
        List<TaskDO> subTasks = tasks(INSTANCE_ID, 200);
        CountDownLatch rootTask = new CountDownLatch(1);
        onDispatch = task -> rootTask.countDown();
        start(ExecuteType.MAP, TimeExpressionType.API, null);
        // Sub tasks must not be submitted before the root task has been dispatched, otherwise they are discarded.
        assertTrue(rootTask.await(5, TimeUnit.SECONDS));
        // This submits them in another thread. The same thread could always acquire the lock again.
        database.whileSaving.set(() -> assertTimeoutPreemptively(Duration.ofSeconds(5), () -> tracker.join().submitTask(subTasks.subList(100, 200))));

        tracker.join().submitTask(subTasks.subList(0, 100));

        assertEquals(201, database.countTasks(INSTANCE_ID), "including the root task");
    }

    /**
     * Otherwise a retry finds it, and reduces the results before there are any.
     */
    @Test
    void lastTaskIsNotLeftBehindIfTheTaskIsStoppedWhileItIsCreated() throws Exception {
        onDispatch = this::succeed;
        start(ExecuteType.MAP_REDUCE, TimeExpressionType.API, null);

        stopDuringNextSave().get(10, TimeUnit.SECONDS);

        assertDestroyed();
    }

    @Test
    void launchInProgressIsAbandonedIfTheTaskIsStopped() throws Exception {
        CompletableFuture<Void> stopped = stopDuringNextSave();

        start(ExecuteType.STANDALONE, TimeExpressionType.FIXED_RATE, "1000");
        stopped.get(5, TimeUnit.SECONDS);
        assertDestroyed();

        assertEquals(0, dispatchedTasks());
    }

    @Test
    void finishedTaskIsReportedOnceAndCleanedUp() throws Exception {
        onDispatch = this::succeed;

        start(ExecuteType.MAP, TimeExpressionType.API, null);
        assertDestroyed();

        assertEquals(Collections.singletonList(InstanceStatus.SUCCEED), reportedStatus());
    }

    @Test
    void statusCheckInProgressIsAbandonedIfTheTaskIsStopped() throws Exception {
        CompletableFuture<HeavyTaskTracker> retry = new CompletableFuture<>();
        database.whileCounting.set(() -> retry.complete(stopAndRetry()));

        start(ExecuteType.MAP, TimeExpressionType.API, null);

        assertRetryIsNotAffected(retry);
        assertEquals(Collections.emptyList(), reportedStatus(), "a stopped instance has no result");
    }

    @Test
    void statusCheckInProgressIsAbandonedIfASecondLevelTaskIsStopped() throws Exception {
        // The records are gone, which would be mistaken for a failed launch.
        database.whileCounting.set(this::stop);

        start(ExecuteType.STANDALONE, TimeExpressionType.FIXED_RATE, "1000");
        assertThreadsExit();

        assertEquals(Collections.emptyList(), reportedStatus());
    }

    @Test
    void retryIsNotDestroyedByAResultWhichIsStillBeingReported() throws Exception {
        CompletableFuture<HeavyTaskTracker> retry = new CompletableFuture<>();
        onDispatch = this::succeed;
        onResult = () -> {
            // The retry keeps running.
            onDispatch = task -> {
            };
            retry.complete(stopAndRetry());
        };

        start(ExecuteType.MAP, TimeExpressionType.API, null);

        assertRetryIsNotAffected(retry);
    }

    @Test
    void threadsDoNotWaitForTheNextLaunchOfAFixedDelayTask() throws Exception {
        // The first launch fails at once, and the next one is two minutes later.
        database.writable = false;
        start(ExecuteType.STANDALONE, TimeExpressionType.FIXED_DELAY, String.valueOf(TimeUnit.MINUTES.toMillis(2)));
        BlockingQueue<Runnable> pending = ((ScheduledThreadPoolExecutor) tracker.join().scheduledPool).getQueue();
        assertTimeoutPreemptively(Duration.ofSeconds(5), () -> {
            while (pending.stream().noneMatch(e -> ((Delayed) e).getDelay(TimeUnit.SECONDS) > 100)) {
                Thread.sleep(10);
            }
        });

        stop();

        assertDestroyed();
    }

    private void succeed(TaskTrackerStartTaskReq task) {
        tracker.join().updateTaskStatus(INSTANCE_ID, task.getTaskId(), TaskStatus.WORKER_PROCESS_SUCCESS.getValue(), System.currentTimeMillis(), "");
    }

    /**
     * The user retries the instance at once, and it is dispatched to the same worker again.
     */
    private HeavyTaskTracker stopAndRetry() {
        stop();
        start(ExecuteType.MAP, TimeExpressionType.API, null);
        return HeavyTaskTrackerManager.getTaskTracker(INSTANCE_ID);
    }

    private void assertRetryIsNotAffected(CompletableFuture<HeavyTaskTracker> retry) throws Exception {
        HeavyTaskTracker trackerOfRetry = retry.get(10, TimeUnit.SECONDS);
        assertThreadsExit();
        assertNotSame(tracker.join(), trackerOfRetry);
        assertSame(trackerOfRetry, HeavyTaskTrackerManager.getTaskTracker(INSTANCE_ID));
        assertEquals(1, database.countTasks(INSTANCE_ID), "the root task of the retry");
    }

    private void assertDestroyed() throws Exception {
        assertThreadsExit();
        assertNull(HeavyTaskTrackerManager.getTaskTracker(INSTANCE_ID));
        assertEquals(0, database.countTasks(INSTANCE_ID));
        // Processors are interrupted by the ProcessorTracker, not by the TaskTracker.
        assertEquals(1, requests.stream().filter(e -> e instanceof TaskTrackerStopInstanceReq).count());
    }

    private void assertThreadsExit() throws Exception {
        ScheduledExecutorService threads = tracker.get(5, TimeUnit.SECONDS).scheduledPool;
        assertTrue(threads.awaitTermination(10, TimeUnit.SECONDS), "threads must not outlive the tracker");
    }

    private long dispatchedTasks() {
        return requests.stream().filter(e -> e instanceof TaskTrackerStartTaskReq).count();
    }

    private List<InstanceStatus> reportedStatus() {
        return requests.stream().filter(e -> e instanceof TaskTrackerReportInstanceStatusReq)
                .map(e -> InstanceStatus.of(((TaskTrackerReportInstanceStatusReq) e).getInstanceStatus()))
                .collect(Collectors.toList());
    }

    private void start(ExecuteType executeType, TimeExpressionType timeExpressionType, String timeExpression) {
        ServerScheduleJobReq req = new ServerScheduleJobReq();
        req.setInstanceId(INSTANCE_ID);
        req.setJobId(1L);
        req.setExecuteType(executeType.name());
        req.setTimeExpressionType(timeExpressionType.name());
        req.setTimeExpression(timeExpression);
        req.setMaxInstanceNum(0);
        req.setThreadConcurrency(50);
        req.setAllWorkerAddress(Collections.singletonList(WORKER));
        HeavyTaskTrackerManager.atomicCreateTaskTracker(INSTANCE_ID, ignore -> HeavyTaskTracker.create(req, workerRuntime()));
        tracker.complete(HeavyTaskTrackerManager.getTaskTracker(INSTANCE_ID));
    }

    /**
     * Requests of the server are handled by another thread than those of the tracker.
     */
    private void stop() {
        CompletableFuture.runAsync(() -> tracker.join().stopTask()).join();
    }

    /**
     * Stops the task while the next tasks are being saved. This takes long enough to delete everything meanwhile, unless stopping waits.
     *
     * @return completed when the task has been stopped
     */
    private CompletableFuture<Void> stopDuringNextSave() {
        CompletableFuture<Void> saving = new CompletableFuture<>();
        database.whileSaving.set(() -> {
            saving.complete(null);
            assertTimeoutPreemptively(Duration.ofSeconds(5), () -> {
                while (!tracker.join().scheduledPool.isShutdown()) {
                    Thread.sleep(10);
                }
            }, "stopping has begun");
            CommonUtils.easySleep(500);
        });
        return saving.thenRunAsync(() -> tracker.join().stopTask());
    }

    private WorkerRuntime workerRuntime() {
        WorkerAppInfo appInfo = new WorkerAppInfo();
        appInfo.setAppId(1L);
        WorkerRuntime runtime = new WorkerRuntime();
        runtime.setAppInfo(appInfo);
        runtime.setWorkerAddress(WORKER);
        runtime.setTaskPersistenceService(database);
        runtime.setTransporter(new RecordingTransporter());
        runtime.setServerDiscoveryService(new ServerDiscoveryService() {
            @Override
            public WorkerAppInfo assertApp() {
                return appInfo;
            }

            @Override
            public String getCurrentServerAddress() {
                return SERVER;
            }

            @Override
            public void timingCheck(ScheduledExecutorService timingPool) {
                // The server never changes.
            }
        });
        return runtime;
    }

    private class RecordingTransporter implements Transporter {

        @Override
        public Protocol getProtocol() {
            throw new UnsupportedOperationException();
        }

        @Override
        public void tell(URL url, PowerSerializable request) {
            requests.add(request);
            if (request instanceof TaskTrackerStartTaskReq) {
                onDispatch.accept((TaskTrackerStartTaskReq) request);
            }
        }

        @Override
        public <T> CompletionStage<T> ask(URL url, PowerSerializable request, Class<T> clz) {
            requests.add(request);
            onResult.run();
            // The tracker has to wait for the answer, otherwise it would not notice an interrupt.
            return CompletableFuture.supplyAsync(() -> {
                CommonUtils.easySleep(20);
                return clz.cast(AskResponse.succeed(null));
            });
        }
    }
}

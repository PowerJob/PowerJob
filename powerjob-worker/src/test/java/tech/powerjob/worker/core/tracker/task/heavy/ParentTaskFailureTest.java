package tech.powerjob.worker.core.tracker.task.heavy;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tech.powerjob.common.PowerJobDKey;
import tech.powerjob.common.PowerSerializable;
import tech.powerjob.common.enums.ExecuteType;
import tech.powerjob.common.enums.InstanceStatus;
import tech.powerjob.common.enums.TimeExpressionType;
import tech.powerjob.common.model.InstanceDetail;
import tech.powerjob.common.model.WorkerAppInfo;
import tech.powerjob.common.request.ServerQueryInstanceStatusReq;
import tech.powerjob.common.request.ServerScheduleJobReq;
import tech.powerjob.common.request.TaskTrackerReportInstanceStatusReq;
import tech.powerjob.common.response.AskResponse;
import tech.powerjob.common.utils.CommonUtils;
import tech.powerjob.remote.framework.base.URL;
import tech.powerjob.remote.framework.transporter.Protocol;
import tech.powerjob.remote.framework.transporter.Transporter;
import tech.powerjob.worker.actors.TaskTrackerActor;
import tech.powerjob.worker.background.discovery.ServerDiscoveryService;
import tech.powerjob.worker.common.PowerJobWorkerConfig;
import tech.powerjob.worker.common.ThreadLocalStore;
import tech.powerjob.worker.common.WorkerRuntime;
import tech.powerjob.worker.common.constants.StoreStrategy;
import tech.powerjob.worker.common.constants.TaskConstant;
import tech.powerjob.worker.common.constants.TaskStatus;
import tech.powerjob.worker.core.tracker.manager.HeavyTaskTrackerManager;
import tech.powerjob.worker.persistence.InterceptedDatabase;
import tech.powerjob.worker.persistence.TaskDO;
import tech.powerjob.worker.pojo.request.ProcessorMapTaskRequest;
import tech.powerjob.worker.pojo.request.ProcessorTrackerStatusReportReq;
import tech.powerjob.worker.pojo.request.TaskTrackerStartTaskReq;

import java.lang.reflect.Field;
import java.time.Duration;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.function.Consumer;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.*;
import static tech.powerjob.worker.core.tracker.task.heavy.CommonTaskTracker.ROOT_TASK_ID;
import static tech.powerjob.worker.persistence.InterceptedDatabase.tasks;

/**
 * If a task which submits sub tasks fails, some of them may be missing. If it is executed again, it gets a new ID and submits all of them once more.
 *
 * @author Echo009
 * @since 2026/12/28
 */
class ParentTaskFailureTest {

    private static final long INSTANCE_ID = 1233L;
    private static final String WORKER = "127.0.0.1:27777";

    private final BlockingQueue<TaskTrackerReportInstanceStatusReq> results = new LinkedBlockingQueue<>();
    private final CompletableFuture<HeavyTaskTracker> tracker = new CompletableFuture<>();
    private final List<String> dispatched = new CopyOnWriteArrayList<>();
    private Consumer<TaskTrackerStartTaskReq> onDispatch = task -> {
    };
    private InterceptedDatabase database;
    private TaskTrackerActor actor;
    private long instanceTimeoutMS = 60000;
    private int taskRetryNum = 1;

    @BeforeEach
    void setUp() throws Exception {
        System.setProperty(PowerJobDKey.WORKER_STATUS_CHECK_PERIOD, "1");
        database = new InterceptedDatabase(StoreStrategy.MEMORY);
    }

    @AfterEach
    void tearDown() {
        System.clearProperty(PowerJobDKey.WORKER_STATUS_CHECK_PERIOD);
        System.clearProperty(PowerJobDKey.WORKER_RUNTIME_SWAP_MAX_ACTIVE_TASK_NUM);
        System.clearProperty(PowerJobDKey.WORKER_RUNTIME_SWAP_TASK_SCHEDULE_INTERVAL_MS);
        // It's gone if the instance has ended.
        Optional.ofNullable(HeavyTaskTrackerManager.getTaskTracker(INSTANCE_ID)).ifPresent(HeavyTaskTracker::stopTask);
        // If it's just ending, stopTask returns at once. The next test uses the same ID.
        assertTimeoutPreemptively(Duration.ofSeconds(10), () -> {
            while (HeavyTaskTrackerManager.getTaskTracker(INSTANCE_ID) != null) {
                Thread.sleep(5);
            }
        });
    }

    @Test
    void instanceFailsIfTheRootTaskHasFailedEvenIfReduceSucceeds() throws Exception {
        assertInstanceFailsWithItsRootTask(ExecuteType.MAP_REDUCE);
    }

    @Test
    void instanceFailsIfPreProcessHasFailedEvenIfPostProcessSucceeds() throws Exception {
        assertInstanceFailsWithItsRootTask(ExecuteType.BROADCAST);
    }

    private void assertInstanceFailsWithItsRootTask(ExecuteType executeType) throws Exception {
        onDispatch = task -> {
            if (TaskConstant.ROOT_TASK_NAME.equals(task.getTaskName())) {
                report(task.getTaskId(), TaskStatus.WORKER_PROCESS_FAILED, "the data source is unavailable");
            } else {
                report(task.getTaskId(), TaskStatus.WORKER_PROCESS_SUCCESS, "0 results");
            }
        };

        start(executeType, TimeExpressionType.API, null);

        assertResult(InstanceStatus.FAILED, "root task failed: the data source is unavailable; result: 0 results");
    }

    @Test
    void broadcastSucceedsIfAllTasksHaveSucceeded() throws Exception {
        onDispatch = task -> {
            if (TaskConstant.ROOT_TASK_NAME.equals(task.getTaskName())) {
                tracker.join().broadcast(true, INSTANCE_ID, task.getTaskId(), "");
            }
            report(task.getTaskId(), TaskStatus.WORKER_PROCESS_SUCCESS, "ok");
        };

        start(ExecuteType.BROADCAST, TimeExpressionType.API, null);

        assertResult(InstanceStatus.SUCCEED, "ok");
    }

    /**
     * It isn't known then whether the root task has failed.
     */
    @Test
    void instanceDoesNotEndWhileTheRootTaskCanNotBeRead() throws Exception {
        database.rootTaskReadable = false;
        CompletableFuture<Void> reduced = new CompletableFuture<>();
        onDispatch = task -> {
            report(task.getTaskId(), TaskStatus.WORKER_PROCESS_SUCCESS, "ok");
            if (TaskConstant.LAST_TASK_NAME.equals(task.getTaskName())) {
                reduced.complete(null);
            }
        };

        start(ExecuteType.MAP_REDUCE, TimeExpressionType.API, null);

        reduced.get(20, TimeUnit.SECONDS);
        assertNull(results.poll(1500, TimeUnit.MILLISECONDS), "the status is checked every second");
        database.rootTaskReadable = true;
        assertResult(InstanceStatus.SUCCEED, "ok");
    }

    /**
     * The root task has another ID then.
     */
    @Test
    void instanceSucceedsIfItsRootTaskSucceedsAfterARetry() throws Exception {
        onDispatch = task -> {
            boolean firstExecution = ROOT_TASK_ID.equals(task.getTaskId());
            if (firstExecution) {
                assertTrue(map(task.getTaskId(), 1));
            }
            report(task.getTaskId(), firstExecution ? TaskStatus.WORKER_PROCESS_FAILED : TaskStatus.WORKER_PROCESS_SUCCESS, "ok");
        };

        start(ExecuteType.MAP_REDUCE, TimeExpressionType.API, null);

        assertResult(InstanceStatus.SUCCEED, "ok");
    }

    /**
     * reduce receives the results of all sub tasks, so it can decide on its own.
     */
    @Test
    void reduceDecidesTheResultIfOnlyASubTaskHasFailed() throws Exception {
        onDispatch = task -> {
            if (TaskConstant.ROOT_TASK_NAME.equals(task.getTaskName())) {
                assertTrue(map(task.getTaskId(), 1));
                report(task.getTaskId(), TaskStatus.WORKER_PROCESS_SUCCESS, "");
            } else if (TaskConstant.LAST_TASK_NAME.equals(task.getTaskName())) {
                report(task.getTaskId(), TaskStatus.WORKER_PROCESS_SUCCESS, "1 failed");
            } else {
                report(task.getTaskId(), TaskStatus.WORKER_PROCESS_FAILED, "");
            }
        };

        start(ExecuteType.MAP_REDUCE, TimeExpressionType.API, null);

        assertResult(InstanceStatus.SUCCEED, "1 failed");
    }

    /**
     * If there are too many sub tasks, finished tasks are moved from the database to a file.
     */
    @Test
    void instanceSucceedsIfAllTasksHaveSucceededButOnlySomeAreInTheDatabase() throws Exception {
        System.setProperty(PowerJobDKey.WORKER_RUNTIME_SWAP_MAX_ACTIVE_TASK_NUM, "100");
        System.setProperty(PowerJobDKey.WORKER_RUNTIME_SWAP_TASK_SCHEDULE_INTERVAL_MS, "20");
        onDispatch = task -> {
            if (TaskConstant.ROOT_TASK_NAME.equals(task.getTaskName())) {
                assertTrue(map(task.getTaskId(), 101));
                assertTrue(mapMore(task.getTaskId(), 50));
            }
            report(task.getTaskId(), TaskStatus.WORKER_PROCESS_SUCCESS, "ok");
        };

        start(ExecuteType.MAP_REDUCE, TimeExpressionType.API, null);

        assertResult(InstanceStatus.SUCCEED, "ok");
    }

    @Test
    void roundOfASecondLevelTaskFailsIfItsRootTaskHasFailed() {
        InstanceDetail.SubInstanceDetail round = executeRound(TaskStatus.WORKER_PROCESS_FAILED);

        assertEquals(InstanceStatus.FAILED.getV(), round.getStatus());
        assertEquals("root task failed: result of the root task; result: result of reduce", round.getResult());
    }

    @Test
    void roundOfASecondLevelTaskSucceedsIfAllTasksHaveSucceeded() {
        InstanceDetail.SubInstanceDetail round = executeRound(TaskStatus.WORKER_PROCESS_SUCCESS);

        assertEquals(InstanceStatus.SUCCEED.getV(), round.getStatus());
        assertEquals("result of reduce", round.getResult());
    }

    @Test
    void roundOfASecondLevelTaskDoesNotEndWhileItsRootTaskCanNotBeRead() throws Exception {
        database.rootTaskReadable = false;
        CompletableFuture<Void> reduced = new CompletableFuture<>();
        onDispatch = task -> {
            report(task.getTaskId(), TaskStatus.WORKER_PROCESS_SUCCESS, "ok");
            if (TaskConstant.LAST_TASK_NAME.equals(task.getTaskName())) {
                reduced.complete(null);
            }
        };

        start(ExecuteType.MAP_REDUCE, TimeExpressionType.FIXED_DELAY, "5000");

        reduced.get(20, TimeUnit.SECONDS);
        // The status is checked every 5 s.
        CommonUtils.easySleep(6000);
        assertFalse(InstanceStatus.FINISHED_STATUS.contains(firstRound().getStatus()));
    }

    private InstanceDetail.SubInstanceDetail executeRound(TaskStatus statusOfRootTask) {
        onDispatch = task -> {
            boolean root = TaskConstant.ROOT_TASK_NAME.equals(task.getTaskName());
            report(task.getTaskId(), root ? statusOfRootTask : TaskStatus.WORKER_PROCESS_SUCCESS, root ? "result of the root task" : "result of reduce");
        };
        start(ExecuteType.MAP_REDUCE, TimeExpressionType.FIXED_DELAY, "5000");
        awaitRootTask();
        return assertTimeoutPreemptively(Duration.ofSeconds(20), () -> {
            while (!InstanceStatus.FINISHED_STATUS.contains(firstRound().getStatus())) {
                Thread.sleep(20);
            }
            return firstRound();
        });
    }

    /**
     * Otherwise the IDs of the sub tasks would be duplicates, so none could be submitted.
     */
    @Test
    void retriedTaskOfAMapReduceJobSubmitsAllSubTasksAgain() {
        assertRetriedTaskSubmitsAllSubTasksAgain(ExecuteType.MAP_REDUCE, TimeExpressionType.API, null);
    }

    @Test
    void retriedTaskOfAMapJobSubmitsAllSubTasksAgain() {
        assertRetriedTaskSubmitsAllSubTasksAgain(ExecuteType.MAP, TimeExpressionType.API, null);
    }

    @Test
    void retriedTaskOfASecondLevelJobSubmitsAllSubTasksAgain() {
        assertRetriedTaskSubmitsAllSubTasksAgain(ExecuteType.MAP_REDUCE, TimeExpressionType.FIXED_RATE, "60000");
    }

    private void assertRetriedTaskSubmitsAllSubTasksAgain(ExecuteType executeType, TimeExpressionType timeExpressionType, String timeExpression) {
        startAndExecuteRootTask(executeType, timeExpressionType, timeExpression);
        String rootTaskId = dispatched.get(0);
        assertTrue(map(rootTaskId, 200));
        report(rootTaskId, TaskStatus.WORKER_PROCESS_FAILED, "");

        assertEquals(Collections.singletonList(rootTaskId + "-r1"), dispatchWaitingTasks(), "sub tasks of the failed execution are not dispatched");

        assertTrue(map(rootTaskId + "-r1", 300));
        assertEquals(300, database.countTasks(INSTANCE_ID, TaskStatus.WAITING_DISPATCH));
    }

    @Test
    void everyExecutionHasItsOwnId() {
        taskRetryNum = 2;
        startAndExecuteRootTask();
        assertTrue(map(ROOT_TASK_ID, 1));
        report(ROOT_TASK_ID, TaskStatus.WORKER_PROCESS_FAILED, "");
        assertEquals(Collections.singletonList("0-r1"), dispatchWaitingTasks());
        assertTrue(map("0-r1", 1));
        report("0-r1", TaskStatus.WORKER_PROCESS_FAILED, "");

        assertEquals(Collections.singletonList("0-r2"), dispatchWaitingTasks());
        assertTrue(map("0-r2", 1));
    }

    /**
     * Otherwise the same data could be processed twice at the same time.
     */
    @Test
    void taskIsNotRetriedWhileItsSubTasksAreRunning() {
        startAndExecuteRootTask();
        assertTrue(map(ROOT_TASK_ID, 150));
        List<String> running = dispatchWaitingTasks();
        assertEquals(100, running.size(), "twice the thread concurrency");
        report(ROOT_TASK_ID, TaskStatus.WORKER_PROCESS_FAILED, "");

        assertEquals(Collections.emptyList(), dispatchWaitingTasks());
        assertEquals(101, database.countTasks(INSTANCE_ID), "those which are still waiting are discarded at once");

        running.forEach(taskId -> report(taskId, TaskStatus.WORKER_PROCESS_SUCCESS, ""));
        assertEquals(Collections.singletonList("0-r1"), dispatchWaitingTasks());
        assertEquals(1, database.countTasks(INSTANCE_ID));
    }

    /**
     * A worker reports a result again if it hasn't been confirmed. The new sub task would never be executed if the report counted for it.
     */
    @Test
    void lateReportOfADiscardedSubTaskIsIgnored() {
        startAndExecuteRootTask();
        assertTrue(map(ROOT_TASK_ID, 1));
        String discarded = dispatchWaitingTasks().get(0);
        report(discarded, TaskStatus.WORKER_PROCESS_SUCCESS, "");
        report(ROOT_TASK_ID, TaskStatus.WORKER_PROCESS_FAILED, "");
        assertTrue(map(dispatchWaitingTasks().get(0), 1));

        report(discarded, TaskStatus.WORKER_PROCESS_SUCCESS, "");

        assertEquals(1, database.countTasks(INSTANCE_ID, TaskStatus.WAITING_DISPATCH));
    }

    @Test
    void onlySubTasksOfTheRetriedTaskAreDiscarded() {
        startAndExecuteRootTask();
        assertTrue(map(ROOT_TASK_ID, 11));
        report(ROOT_TASK_ID, TaskStatus.WORKER_PROCESS_SUCCESS, "");
        assertEquals(11, dispatchWaitingTasks().size());
        // Both submit sub tasks themselves.
        assertTrue(map("0.1", 2));
        assertTrue(map("0.10", 2));
        report("0.1", TaskStatus.WORKER_PROCESS_FAILED, "");

        assertEquals(Arrays.asList("0.1-r1", "0.10.0", "0.10.1"), dispatchWaitingTasks());

        assertTrue(map("0.1-r1", 3));
        assertEquals(3, database.countTasks(INSTANCE_ID, TaskStatus.WAITING_DISPATCH));
    }

    @Test
    void taskIsNotRetriedUntilItsSubTasksCanBeDeleted() {
        startAndExecuteRootTask();
        assertTrue(map(ROOT_TASK_ID, 1));
        report(ROOT_TASK_ID, TaskStatus.WORKER_PROCESS_FAILED, "");

        database.deletable = false;
        assertEquals(Collections.emptyList(), dispatchWaitingTasks());

        database.deletable = true;
        assertEquals(Collections.singletonList("0-r1"), dispatchWaitingTasks());
    }

    /**
     * If the user retries the instance, its ID stays the same. Sub tasks of the new execution must not be deleted.
     */
    @Test
    void instanceIsNotStoppedBeforeSubTasksHaveBeenDeleted() throws Exception {
        startAndExecuteRootTask();
        assertTrue(map(ROOT_TASK_ID, 1));
        report(ROOT_TASK_ID, TaskStatus.WORKER_PROCESS_FAILED, "");
        CompletableFuture<Void> stopped = new CompletableFuture<>();
        // At this point, the tasks to be executed again are being looked up.
        database.whileQueryingByCondition.set(() -> {
            CompletableFuture.runAsync(() -> tracker.join().stopTask()).thenRun(() -> stopped.complete(null));
            assertThrows(TimeoutException.class, () -> stopped.get(300, TimeUnit.MILLISECONDS));
        });

        dispatchWaitingTasks();

        stopped.get(5, TimeUnit.SECONDS);
        assertEquals(0, database.countTasks(INSTANCE_ID));
    }

    /**
     * The instance is stopped when a round has just begun, and the user retries it at once.
     */
    @Test
    void subTasksOfARetriedInstanceAreNotDeletedByTheStoppedOne() throws Exception {
        startAndExecuteRootTask();
        assertTrue(map(ROOT_TASK_ID, 1));
        report(ROOT_TASK_ID, TaskStatus.WORKER_PROCESS_FAILED, "");
        List<TaskDO> tasksOfTheRetry = tasks(INSTANCE_ID, 2);
        tasksOfTheRetry.get(1).setTaskId(ROOT_TASK_ID);
        AtomicBoolean retried = new AtomicBoolean();
        Field saveLock = HeavyTaskTracker.class.getDeclaredField("saveLock");
        saveLock.setAccessible(true);
        // At this point, the dispatcher has already checked that the instance hasn't ended.
        saveLock.set(tracker.join(), new ReentrantReadWriteLock() {
            @Override
            public ReadLock readLock() {
                if (retried.compareAndSet(false, true)) {
                    CompletableFuture.runAsync(() -> tracker.join().stopTask()).join();
                    database.batchSave(tasksOfTheRetry);
                }
                return super.readLock();
            }
        });

        dispatchWaitingTasks();

        assertEquals(2, database.countTasks(INSTANCE_ID));
    }

    /**
     * At most 100 tasks are dispatched at a time here, and they are looked up in the database without any order.
     */
    @Test
    void otherTasksAreDispatchedWhileManyWaitForTheirSubTasks() {
        startAndExecuteRootTask();
        assertTrue(map(ROOT_TASK_ID, 100));
        report(ROOT_TASK_ID, TaskStatus.WORKER_PROCESS_SUCCESS, "");
        List<String> parentTaskIds = dispatchWaitingTasks();
        parentTaskIds.forEach(taskId -> assertTrue(map(taskId, 1)));
        assertEquals(100, dispatchWaitingTasks().size());
        parentTaskIds.subList(0, 99).forEach(taskId -> report(taskId, TaskStatus.WORKER_PROCESS_FAILED, ""));

        assertTrue(mapMore(parentTaskIds.get(99), 100));

        assertEquals(100, dispatchWaitingTasks().size());
    }

    /**
     * It may be waiting for them. If they were deleted, it would never end, and the task would never be executed again.
     */
    @Test
    void subTasksOfRunningSubTasksAreKeptUntilTheseHaveEnded() {
        startAndExecuteRootTask();
        assertTrue(map(ROOT_TASK_ID, 1));
        assertEquals(Collections.singletonList("0.0"), dispatchWaitingTasks());
        assertTrue(map("0.0", 1));
        report(ROOT_TASK_ID, TaskStatus.WORKER_PROCESS_FAILED, "");

        assertEquals(Collections.singletonList("0.0.0"), dispatchWaitingTasks());

        report("0.0.0", TaskStatus.WORKER_PROCESS_SUCCESS, "");
        assertEquals(Collections.emptyList(), dispatchWaitingTasks());
        report("0.0", TaskStatus.WORKER_PROCESS_SUCCESS, "");
        assertEquals(Collections.singletonList("0-r1"), dispatchWaitingTasks());
        assertEquals(1, database.countTasks(INSTANCE_ID));
    }

    /**
     * Some locales have their own digits, which must not get into the SQL
     */
    @Test
    void subTasksAreDiscardedInEveryLocale() {
        Locale originalLocale = Locale.getDefault(Locale.Category.FORMAT);
        Locale.setDefault(Locale.Category.FORMAT, Locale.forLanguageTag("hi-IN-u-nu-deva"));
        try {
            subTasksOfRunningSubTasksAreKeptUntilTheseHaveEnded();
        } finally {
            Locale.setDefault(Locale.Category.FORMAT, originalLocale);
        }
    }

    /**
     * If a worker of a second-level job can't be reached, its tasks have failed. They don't report it themselves.
     */
    @Test
    void subTaskOfALostWorkerDoesNotBlockTheRetry() {
        startAndExecuteRootTask();
        assertTrue(map(ROOT_TASK_ID, 1));
        assertEquals(Collections.singletonList("0.0"), dispatchWaitingTasks());
        assertTrue(map("0.0", 1));
        report(ROOT_TASK_ID, TaskStatus.WORKER_PROCESS_FAILED, "");
        database.updateTaskStatus(INSTANCE_ID, "0.0", TaskStatus.WORKER_PROCESS_FAILED.getValue(), System.currentTimeMillis(), "maybe worker down");

        assertEquals(Collections.singletonList("0-r1"), dispatchWaitingTasks());
    }

    @Test
    void taskWhichFailsJustBeforeTheDispatchIsNotDispatchedWithItsOldId() {
        startAndExecuteRootTask();
        assertTrue(map(ROOT_TASK_ID, 1));
        assertEquals(Collections.singletonList("0.0"), dispatchWaitingTasks());
        // At this point, sub tasks have already been discarded, and the waiting tasks are being looked up.
        database.whileQuerying.set(() -> report(ROOT_TASK_ID, TaskStatus.WORKER_PROCESS_FAILED, ""));

        assertEquals(Collections.emptyList(), dispatchWaitingTasks());
    }

    /**
     * The exclusion list is looked up before the deletion. A sub task which is running can submit its own sub tasks in between.
     */
    @Test
    void subTasksWhichARunningSubTaskSubmitsDuringTheDeletionAreKept() {
        startAndExecuteRootTask();
        assertTrue(map(ROOT_TASK_ID, 1));
        assertEquals(Collections.singletonList("0.0"), dispatchWaitingTasks());
        report("0.0", TaskStatus.WORKER_PROCESSING, "");
        report(ROOT_TASK_ID, TaskStatus.WORKER_PROCESS_FAILED, "");
        // It submits sub tasks for the first time, after the round has looked up which sub tasks have to be kept. The request has passed its checks by then.
        database.whileDeletingSubTasks.set(() -> assertTrue(map("0.0", 2)));

        dispatchWaitingTasks();

        assertEquals(new HashSet<>(Arrays.asList("0.0.0", "0.0.1")), database.getTaskByQuery(INSTANCE_ID, "task_id like '0.0.%'").stream().map(TaskDO::getTaskId).collect(Collectors.toSet()), "0.0 may be waiting for them");
    }

    /**
     * They could be dispatched before they are deleted.
     */
    @Test
    void subTasksOfAnAbandonedExecutionAreNotSaved() {
        startAndExecuteRootTask();
        assertTrue(map(ROOT_TASK_ID, 1));
        report(ROOT_TASK_ID, TaskStatus.WORKER_PROCESS_FAILED, "");
        assertEquals(Collections.singletonList("0-r1"), dispatchWaitingTasks());
        AtomicBoolean saved = new AtomicBoolean();
        database.whileSaving.set(() -> saved.set(true));

        assertFalse(mapMore(ROOT_TASK_ID, 1));

        assertFalse(saved.get());
    }

    /**
     * The request was accepted before, but it takes so long to save the sub tasks that map has timed out meanwhile, and so the root task has failed.
     */
    @Test
    void subTasksWhichAreSavedTooLateAreDeleted() {
        startAndExecuteRootTask();
        assertTrue(map(ROOT_TASK_ID, 1));
        database.whileSaving.set(() -> {
            report(ROOT_TASK_ID, TaskStatus.WORKER_PROCESS_FAILED, "");
            assertEquals(Collections.singletonList("0-r1"), dispatchWaitingTasks());
        });

        assertFalse(mapMore(ROOT_TASK_ID, 1));

        assertEquals(1, database.countTasks(INSTANCE_ID), "the root task");
    }

    /**
     * If the user retries the instance, its ID stays the same. Sub tasks of the new execution must not be deleted.
     */
    @Test
    void instanceIsNotStoppedBeforeLateSubTasksHaveBeenDeleted() throws Exception {
        startAndExecuteRootTask();
        assertTrue(map(ROOT_TASK_ID, 1));
        CompletableFuture<Void> stopped = new CompletableFuture<>();
        database.whileSaving.set(() -> {
            report(ROOT_TASK_ID, TaskStatus.WORKER_PROCESS_FAILED, "");
            dispatchWaitingTasks();
        });
        database.whileDeletingByIds.set(() -> {
            CompletableFuture.runAsync(() -> tracker.join().stopTask()).thenRun(() -> stopped.complete(null));
            assertThrows(TimeoutException.class, () -> stopped.get(300, TimeUnit.MILLISECONDS));
        });

        assertFalse(mapMore(ROOT_TASK_ID, 1));

        stopped.get(5, TimeUnit.SECONDS);
    }

    /**
     * A worker reports a failure once more if it hasn't got an answer.
     */
    @Test
    void failureWhichIsReportedTwiceDoesNotCountForTheRetry() {
        taskRetryNum = 2;
        startAndExecuteRootTask();
        assertTrue(map(ROOT_TASK_ID, 1));
        report(ROOT_TASK_ID, TaskStatus.WORKER_PROCESS_FAILED, "");
        assertEquals(Collections.singletonList("0-r1"), dispatchWaitingTasks());
        assertTrue(map("0-r1", 1));

        report(ROOT_TASK_ID, TaskStatus.WORKER_PROCESS_FAILED, "");

        assertEquals(Collections.singletonList("0-r1.0"), dispatchWaitingTasks());
    }

    @Test
    void runningSubTaskCanSubmitSubTasksUntilItHasEnded() {
        startAndExecuteRootTask();
        assertTrue(map(ROOT_TASK_ID, 1));
        assertEquals(Collections.singletonList("0.0"), dispatchWaitingTasks());
        report(ROOT_TASK_ID, TaskStatus.WORKER_PROCESS_FAILED, "");
        assertEquals(Collections.emptyList(), dispatchWaitingTasks());

        assertTrue(map("0.0", 1));

        assertEquals(Collections.singletonList("0.0.0"), dispatchWaitingTasks());
    }

    /**
     * It is executed by a worker which can't be reached any more, so nobody waits for it.
     */
    @Test
    void discardedSubTaskCanNotSubmitSubTasks() {
        startAndExecuteRootTask();
        assertTrue(map(ROOT_TASK_ID, 1));
        assertEquals(Collections.singletonList("0.0"), dispatchWaitingTasks());
        database.updateLostTasks(INSTANCE_ID, Collections.singletonList(WORKER), true);
        assertEquals(Collections.singletonList("0-r1"), dispatchWaitingTasks());

        assertFalse(map("0.0", 1));
    }

    /**
     * It hasn't failed, but another worker has to execute it.
     */
    @Test
    void taskOfALostWorkerSubmitsAllSubTasksAgain() {
        startAndExecuteRootTask();
        assertTrue(map(ROOT_TASK_ID, 1));
        report(ROOT_TASK_ID, TaskStatus.WORKER_PROCESS_SUCCESS, "");
        assertEquals(Collections.singletonList("0.0"), dispatchWaitingTasks());
        assertTrue(map("0.0", 2));

        database.updateLostTasks(INSTANCE_ID, Collections.singletonList(WORKER), true);

        assertEquals(Collections.singletonList("0.0-r1"), dispatchWaitingTasks());
        assertTrue(map("0.0-r1", 3));
        assertEquals(3, database.countTasks(INSTANCE_ID, TaskStatus.WAITING_DISPATCH));
    }

    /**
     * If a worker can't be reached for 60 s, its tasks are executed again. When it comes back, it reports that it has executed them.
     */
    @Test
    void lateSuccessOfALostWorkerIsIgnoredAfterItsSubTasksHaveBeenDiscarded() {
        startAndExecuteRootTask();
        assertTrue(map(ROOT_TASK_ID, 3));
        database.updateLostTasks(INSTANCE_ID, Collections.singletonList(WORKER), true);
        String restarted = dispatchWaitingTasks().get(0);

        assertFalse(mapMore(ROOT_TASK_ID, 1));
        report(ROOT_TASK_ID, TaskStatus.WORKER_PROCESS_SUCCESS, "");

        assertTrue(map(restarted, 3));
        assertEquals(1, database.countTasks(INSTANCE_ID, TaskStatus.DISPATCH_SUCCESS_WORKER_UNCHECK), "the root task is still being executed");
        assertEquals(3, database.countTasks(INSTANCE_ID, TaskStatus.WAITING_DISPATCH));
    }

    /**
     * A worker which has been idle for 2 minutes says so. If it still has tasks, it has never received them, or their results are lost.
     */
    @Test
    void unfinishedTasksOfAnIdleWorkerAreExecutedAgain() {
        startAndExecuteRootTask();
        assertTrue(map(ROOT_TASK_ID, 2));
        report(ROOT_TASK_ID, TaskStatus.WORKER_PROCESS_SUCCESS, "");
        assertEquals(Arrays.asList("0.0", "0.1"), dispatchWaitingTasks());
        report("0.0", TaskStatus.WORKER_PROCESS_SUCCESS, "");

        ProcessorTrackerStatusReportReq idle = ProcessorTrackerStatusReportReq.buildIdleReport(INSTANCE_ID);
        idle.setAddress(WORKER);
        tracker.join().receiveProcessorTrackerHeartbeat(idle);

        assertEquals(Collections.singletonList("0.1"), dispatchWaitingTasks());
    }

    @Test
    void successOfALostWorkerCountsIfItsTaskHasNotBeenRestartedYet() {
        startAndExecuteRootTask();
        assertTrue(map(ROOT_TASK_ID, 1));
        database.updateLostTasks(INSTANCE_ID, Collections.singletonList(WORKER), true);
        // At this point, it has already been looked up in order to be executed again.
        database.whileChangingTaskId.set(() -> report(ROOT_TASK_ID, TaskStatus.WORKER_PROCESS_SUCCESS, ""));

        assertEquals(Collections.singletonList("0.0"), dispatchWaitingTasks());
    }

    /**
     * If the worker doesn't confirm that it has received a task, it is dispatched again after 15 s. That has to be done even if the task has submitted sub tasks: they may come from a previous execution which has already been given up.
     */
    @Test
    void taskIsExecutedAgainIfItsConfirmationIsMissing() throws Exception {
        start(ExecuteType.MAP_REDUCE, TimeExpressionType.API, null);
        awaitRootTask();
        assertTrue(map(ROOT_TASK_ID, 1));

        database.ageTasks();

        assertTimeoutPreemptively(Duration.ofSeconds(20), () -> {
            while (!dispatched.contains("0-r1")) {
                Thread.sleep(20);
                sendHeartbeat();
            }
        });
    }

    /**
     * The files contain sub tasks of all parents, so only those of the root task can be deleted.
     */
    @Test
    void subTasksAreKeptIfSomeOfThemAreInFiles() {
        System.setProperty(PowerJobDKey.WORKER_RUNTIME_SWAP_MAX_ACTIVE_TASK_NUM, "100");
        System.setProperty(PowerJobDKey.WORKER_RUNTIME_SWAP_TASK_SCHEDULE_INTERVAL_MS, "20");
        startAndExecuteRootTask();
        assertTrue(map(ROOT_TASK_ID, 1));
        report(ROOT_TASK_ID, TaskStatus.WORKER_PROCESS_SUCCESS, "");
        assertEquals(Collections.singletonList("0.0"), dispatchWaitingTasks());
        assertTrue(map("0.0", 100));
        assertTrue(mapMore("0.0", 100));
        report("0.0", TaskStatus.WORKER_PROCESS_FAILED, "");

        assertTrue(dispatchWaitingTasks().containsAll(Arrays.asList("0.0", "0.0.0")));
    }

    /**
     * They are created after the root task has succeeded, and no worker should execute its own one twice.
     */
    @Test
    void subTasksOfABroadcastAreNotDiscarded() {
        start(ExecuteType.BROADCAST, TimeExpressionType.API, null);
        awaitRootTask();
        tracker.join().broadcast(true, INSTANCE_ID, ROOT_TASK_ID, "");
        // This happens if the success couldn't be saved.
        report(ROOT_TASK_ID, TaskStatus.WORKER_PROCESS_FAILED, "");

        assertEquals(Arrays.asList(ROOT_TASK_ID, "0.0"), dispatchWaitingTasks());
    }

    /**
     * Otherwise it would take longer and longer to look up those which have to be executed again.
     */
    @Test
    void parentTasksAreForgottenWhenTheyHaveEnded() {
        startAndExecuteRootTask();
        assertTrue(map(ROOT_TASK_ID, 2));
        report(ROOT_TASK_ID, TaskStatus.WORKER_PROCESS_SUCCESS, "");
        dispatchWaitingTasks();
        assertTrue(map("0.0", 1));
        assertTrue(map("0.1", 1));

        report("0.0", TaskStatus.WORKER_PROCESS_SUCCESS, "");

        assertFalse(tracker.join().parentTaskHolder.isPostponed("0.0"));
        assertTrue(tracker.join().parentTaskHolder.isPostponed("0.1"));
    }

    /**
     * A second-level task can run for months, and some of its rounds time out while tasks are still being submitted.
     */
    @Test
    void parentTasksAreForgottenAfterTheirRoundHasTimedOut() {
        instanceTimeoutMS = 1;
        start(ExecuteType.MAP_REDUCE, TimeExpressionType.FIXED_RATE, "60000");
        awaitRootTask();
        String rootTaskId = dispatched.get(0);
        assertTrue(map(rootTaskId, 1));
        assertTrue(map(rootTaskId + ".0", 1));

        // It times out at the first check, which is after 5 s.
        assertTimeoutPreemptively(Duration.ofSeconds(20), () -> {
            while (tracker.join().parentTaskHolder.isPostponed(rootTaskId) || tracker.join().parentTaskHolder.isPostponed(rootTaskId + ".0")) {
                Thread.sleep(20);
            }
        });
    }

    /**
     * Even while it waits for running sub tasks: its old execution must not submit anything any more.
     */
    @Test
    void subTasksOfAnAbandonedTaskAreRefusedWhileItWaitsForRunningOnes() {
        ParentTaskHolder holder = new ParentTaskHolder(INSTANCE_ID, database);
        // A sub task which is waiting to be dispatched again, and one of its sub tasks which is running.
        tasks(INSTANCE_ID, 1).forEach(task -> database.batchSave(Collections.singletonList(task)));
        TaskDO running = tasks(INSTANCE_ID, 1).get(0);
        running.setTaskId("0.0.0");
        running.setStatus(TaskStatus.WORKER_PROCESSING.getValue());
        database.batchSave(Collections.singletonList(running));
        holder.register("0.0.0");
        holder.register("0.0.0.0");

        holder.discardSubTasks();

        assertTrue(holder.belongsToAbandonedTask("0.0.9"));
        assertFalse(holder.belongsToAbandonedTask("0.0.0.9"), "its parent is running and may be waiting for it");
    }

    @Test
    void onlyTasksOfTheEndedRoundAreForgotten() {
        ParentTaskHolder holder = new ParentTaskHolder(INSTANCE_ID, database);
        holder.register("1.0");
        holder.register("12.0");

        holder.removeAll(1);

        assertFalse(holder.isPostponed("1"));
        assertTrue(holder.isPostponed("12"));
    }

    private void startAndExecuteRootTask() {
        startAndExecuteRootTask(ExecuteType.MAP_REDUCE, TimeExpressionType.API, null);
    }

    private void startAndExecuteRootTask(ExecuteType executeType, TimeExpressionType timeExpressionType, String timeExpression) {
        start(executeType, timeExpressionType, timeExpression);
        awaitRootTask();
        // From now on, only the test dispatches tasks, and the status isn't checked any more. Both would happen every few seconds otherwise.
        tracker.join().scheduledPool.shutdown();
    }

    /**
     * Waits until the processor has started to execute it.
     */
    private void awaitRootTask() {
        assertTimeoutPreemptively(Duration.ofSeconds(5), () -> {
            while (dispatched.isEmpty()) {
                Thread.sleep(5);
            }
        });
    }

    /**
     * @return IDs of the tasks which have been dispatched
     */
    private List<String> dispatchWaitingTasks() {
        awaitNextMillisecond();
        sendHeartbeat();
        dispatched.clear();
        tracker.join().new Dispatcher().run();
        return dispatched.stream().sorted().collect(Collectors.toList());
    }

    /**
     * Sub tasks which were created in the same millisecond in which a round starts are only discarded in the next round.
     */
    private static void awaitNextMillisecond() {
        long now = System.currentTimeMillis();
        while (System.currentTimeMillis() == now) {
            Thread.yield();
        }
    }

    private void assertResult(InstanceStatus status, String result) throws Exception {
        TaskTrackerReportInstanceStatusReq report = null;
        for (int i = 0; i < 400 && report == null; i++) {
            dispatchWaitingTasks();
            report = results.poll(50, TimeUnit.MILLISECONDS);
        }
        assertNotNull(report);
        assertEquals(status.getV(), report.getInstanceStatus());
        assertEquals(result, report.getResult());
    }

    private InstanceDetail.SubInstanceDetail firstRound() {
        return tracker.join().fetchRunningStatus(new ServerQueryInstanceStatusReq()).getSubInstanceDetails().get(0);
    }

    /**
     * The same as MapProcessor#map in a processor which has just started to execute the parent task.
     */
    private boolean map(String parentTaskId, int count) {
        ThreadLocalStore.clear();
        return mapMore(parentTaskId, count);
    }

    private boolean mapMore(String parentTaskId, int count) {
        TaskDO parentTask = new TaskDO();
        parentTask.setInstanceId(INSTANCE_ID);
        parentTask.setSubInstanceId(INSTANCE_ID);
        parentTask.setTaskId(parentTaskId);
        return actor.onReceiveProcessorMapTaskRequest(new ProcessorMapTaskRequest(parentTask, Collections.nCopies(count, "content"), "SUB_TASK")).isSuccess();
    }

    private void report(String taskId, TaskStatus status, String result) {
        tracker.join().updateTaskStatus(INSTANCE_ID, taskId, status.getValue(), System.currentTimeMillis(), result);
    }

    /**
     * Without it, the worker doesn't get any more tasks.
     */
    private void sendHeartbeat() {
        ProcessorTrackerStatusReportReq heartbeat = ProcessorTrackerStatusReportReq.buildLoadReport(INSTANCE_ID, 0L);
        heartbeat.setAddress(WORKER);
        tracker.join().receiveProcessorTrackerHeartbeat(heartbeat);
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
        req.setInstanceTimeoutMS(instanceTimeoutMS);
        req.setTaskRetryNum(taskRetryNum);
        actor = new TaskTrackerActor(workerRuntime());
        actor.onReceiveServerScheduleJobReq(req);
        tracker.complete(HeavyTaskTrackerManager.getTaskTracker(INSTANCE_ID));
    }

    private WorkerRuntime workerRuntime() {
        WorkerAppInfo appInfo = new WorkerAppInfo();
        appInfo.setAppId(1L);
        WorkerRuntime runtime = new WorkerRuntime();
        runtime.setAppInfo(appInfo);
        runtime.setWorkerAddress(WORKER);
        runtime.setWorkerConfig(new PowerJobWorkerConfig());
        runtime.setTaskPersistenceService(database);
        runtime.setTransporter(new RecordingTransporter());
        runtime.setServerDiscoveryService(new ServerDiscoveryService() {
            @Override
            public WorkerAppInfo assertApp() {
                return appInfo;
            }

            @Override
            public String getCurrentServerAddress() {
                return "127.0.0.1:10010";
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
            if (request instanceof TaskTrackerStartTaskReq) {
                dispatched.add(((TaskTrackerStartTaskReq) request).getTaskId());
                // Processors run in other threads. The tracker may still be being created.
                CompletableFuture.runAsync(() -> {
                    onDispatch.accept((TaskTrackerStartTaskReq) request);
                    sendHeartbeat();
                });
            }
        }

        @Override
        public <T> CompletionStage<T> ask(URL url, PowerSerializable request, Class<T> clz) {
            results.add((TaskTrackerReportInstanceStatusReq) request);
            return CompletableFuture.completedFuture(clz.cast(AskResponse.succeed(null)));
        }
    }
}

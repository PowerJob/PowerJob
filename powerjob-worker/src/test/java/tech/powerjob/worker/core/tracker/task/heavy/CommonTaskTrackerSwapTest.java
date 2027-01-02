package tech.powerjob.worker.core.tracker.task.heavy;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tech.powerjob.common.PowerJobDKey;
import tech.powerjob.common.PowerSerializable;
import tech.powerjob.common.enums.ExecuteType;
import tech.powerjob.common.enums.InstanceStatus;
import tech.powerjob.common.enums.TimeExpressionType;
import tech.powerjob.common.exception.PowerJobException;
import tech.powerjob.common.model.WorkerAppInfo;
import tech.powerjob.common.request.ServerScheduleJobReq;
import tech.powerjob.common.request.TaskTrackerReportInstanceStatusReq;
import tech.powerjob.common.response.AskResponse;
import tech.powerjob.remote.framework.base.URL;
import tech.powerjob.remote.framework.transporter.Protocol;
import tech.powerjob.remote.framework.transporter.Transporter;
import tech.powerjob.worker.background.discovery.ServerDiscoveryService;
import tech.powerjob.worker.common.WorkerRuntime;
import tech.powerjob.worker.common.constants.StoreStrategy;
import tech.powerjob.worker.common.constants.TaskConstant;
import tech.powerjob.worker.common.constants.TaskStatus;
import tech.powerjob.worker.persistence.InterceptedDatabase;
import tech.powerjob.worker.persistence.TaskDO;
import tech.powerjob.worker.pojo.request.TaskTrackerStartTaskReq;

import java.io.File;
import java.io.RandomAccessFile;
import java.lang.reflect.Field;
import java.time.Duration;
import java.util.AbstractMap.SimpleEntry;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.*;
import static tech.powerjob.worker.persistence.InterceptedDatabase.tasks;

/**
 * If there are too many sub tasks, some of them are kept in files.
 *
 * @author Echo009
 * @since 2026/12/27
 */
class CommonTaskTrackerSwapTest {

    private static final long INSTANCE_ID = 1227L;
    private static final String WORKER = "127.0.0.1:27777";
    private static final String LOST = "300 sub tasks were not executed, because they can't be read from the file: the file has no more content";

    private final BlockingQueue<TaskTrackerReportInstanceStatusReq> results = new LinkedBlockingQueue<>();
    private final CountDownLatch rootTask = new CountDownLatch(1);
    private final AtomicBoolean lastTaskDispatched = new AtomicBoolean();
    private InterceptedDatabase database;
    private HeavyTaskTracker tracker;

    @BeforeEach
    void setUp() throws Exception {
        System.setProperty(PowerJobDKey.WORKER_RUNTIME_SWAP_MAX_ACTIVE_TASK_NUM, "200");
        System.setProperty(PowerJobDKey.WORKER_RUNTIME_SWAP_TASK_SCHEDULE_INTERVAL_MS, "20");
        database = new InterceptedDatabase(StoreStrategy.MEMORY);
    }

    @AfterEach
    void tearDown() {
        tracker.stopTask();
        System.clearProperty(PowerJobDKey.WORKER_RUNTIME_SWAP_MAX_ACTIVE_TASK_NUM);
        System.clearProperty(PowerJobDKey.WORKER_RUNTIME_SWAP_TASK_SCHEDULE_INTERVAL_MS);
        System.clearProperty(PowerJobDKey.WORKER_STATUS_CHECK_PERIOD);
    }

    @Test
    void taskFailsIfTheDatabaseBreaksDownBeforeAllSubTasksAreExecuted() throws Exception {
        List<TaskDO> subTasks = submitSubTasks(ExecuteType.MAP, 250);
        subTasks.subList(0, 150).forEach(task -> succeed(task.getTaskId()));
        // All finished ones are in the file now, except for the root task. The other 100 are in the database.
        await(() -> database.countTasks(INSTANCE_ID) == 101 && database.countTasks(INSTANCE_ID, TaskStatus.WAITING_DISPATCH) == 100);

        database.breakDown();

        assertEquals(InstanceStatus.FAILED, getResult().getKey());
    }

    /**
     * Before, the sub tasks were ignored after ten minutes, and the instance succeeded.
     */
    @Test
    void mapFailsIfTheFileHasLostItsContent() throws Exception {
        List<TaskDO> subTasks = submitSubTasks(ExecuteType.MAP, 500);

        loseContent(subTasks);

        assertEquals(new SimpleEntry<>(InstanceStatus.FAILED, LOST), getResult());
    }

    @Test
    void reduceIsNotExecutedIfTheFileHasLostItsContent() throws Exception {
        List<TaskDO> subTasks = submitSubTasks(ExecuteType.MAP_REDUCE, 500);

        loseContent(subTasks);

        assertEquals(new SimpleEntry<>(InstanceStatus.FAILED, LOST), getResult());
        assertFalse(lastTaskDispatched.get());
    }

    /**
     * The results will not come back, so the tracker doesn't wait for the last task.
     */
    @Test
    void instanceFailsIfTheFileHasLostResults() throws Exception {
        System.setProperty(PowerJobDKey.WORKER_STATUS_CHECK_PERIOD, "1");
        submitSubTasks(ExecuteType.MAP_REDUCE, 200).forEach(task -> succeed(task.getTaskId()));
        // From now on, tasks are moved. As soon as these ones are in the database, there is so much room that no more results are written to the file.
        List<TaskDO> subTasks = tasks(INSTANCE_ID, 250).subList(200, 250);
        assertTrue(tracker.submitTask(subTasks));
        await(() -> database.countTasks(INSTANCE_ID, TaskStatus.WAITING_DISPATCH) == 50);
        emptyFile("resultFsService");
        long lost = 201 - database.countTasks(INSTANCE_ID, TaskStatus.WORKER_PROCESS_SUCCESS);

        subTasks.forEach(task -> succeed(task.getTaskId()));
        await(() -> tracker.taskPersistenceService.getLastTask(INSTANCE_ID, INSTANCE_ID).isPresent());
        assertThrows(PowerJobException.class, () -> tracker.taskPersistenceService.getAllTaskResult(INSTANCE_ID, INSTANCE_ID));

        assertEquals(new SimpleEntry<>(InstanceStatus.FAILED, lost + " results of sub tasks were not reduced, because they can't be read from the file: the file has no more content"), getResult());
    }

    private void emptyFile(String name) throws Exception {
        Object files = read(tracker.taskPersistenceService, "externalTaskPersistenceService");
        try (RandomAccessFile file = new RandomAccessFile((File) read(read(files, name), "file"), "rw")) {
            file.setLength(0);
        }
    }

    /**
     * Somebody empties the file, all sub tasks in the database are executed, and ten minutes pass.
     */
    private void loseContent(List<TaskDO> subTasks) throws Exception {
        emptyFile("pendingFsService");
        subTasks.subList(0, 200).forEach(task -> succeed(task.getTaskId()));
        Field emptySince = field(tracker.taskPersistenceService, "lastExternalPendingEmptyTime");
        await(() -> {
            try {
                return emptySince.getLong(tracker.taskPersistenceService) > 0;
            } catch (IllegalAccessException e) {
                throw new IllegalStateException(e);
            }
        });
        emptySince.setLong(tracker.taskPersistenceService, System.currentTimeMillis() - 600_001);
    }

    private List<TaskDO> submitSubTasks(ExecuteType executeType, int count) throws Exception {
        tracker = HeavyTaskTracker.create(job(executeType), workerRuntime());
        assertTrue(rootTask.await(10, TimeUnit.SECONDS));
        List<TaskDO> subTasks = tasks(INSTANCE_ID, count);
        for (int i = 0; i < count; i += 50) {
            assertTrue(tracker.submitTask(subTasks.subList(i, i + 50)));
        }
        succeed(CommonTaskTracker.ROOT_TASK_ID);
        return subTasks;
    }

    private Map.Entry<InstanceStatus, String> getResult() throws InterruptedException {
        TaskTrackerReportInstanceStatusReq req = results.poll(20, TimeUnit.SECONDS);
        assertNotNull(req, "the instance is still running");
        return new SimpleEntry<>(InstanceStatus.of(req.getInstanceStatus()), req.getResult());
    }

    private static Object read(Object target, String name) throws Exception {
        return field(target, name).get(target);
    }

    private static Field field(Object target, String name) throws Exception {
        Field field = target.getClass().getDeclaredField(name);
        field.setAccessible(true);
        return field;
    }

    private void succeed(String taskId) {
        tracker.updateTaskStatus(INSTANCE_ID, taskId, TaskStatus.WORKER_PROCESS_SUCCESS.getValue(), System.currentTimeMillis(), "");
    }

    private static void await(BooleanSupplier condition) {
        assertTimeoutPreemptively(Duration.ofSeconds(10), () -> {
            while (!condition.getAsBoolean()) {
                Thread.sleep(5);
            }
        });
    }

    private static ServerScheduleJobReq job(ExecuteType executeType) {
        ServerScheduleJobReq req = new ServerScheduleJobReq();
        req.setInstanceId(INSTANCE_ID);
        req.setJobId(1L);
        req.setExecuteType(executeType.name());
        req.setTimeExpressionType(TimeExpressionType.API.name());
        req.setThreadConcurrency(50);
        req.setAllWorkerAddress(Collections.singletonList(WORKER));
        return req;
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
                rootTask.countDown();
                if (TaskConstant.LAST_TASK_NAME.equals(((TaskTrackerStartTaskReq) request).getTaskName())) {
                    lastTaskDispatched.set(true);
                }
            }
        }

        @Override
        public <T> CompletionStage<T> ask(URL url, PowerSerializable request, Class<T> clz) {
            results.add((TaskTrackerReportInstanceStatusReq) request);
            return CompletableFuture.completedFuture(clz.cast(AskResponse.succeed(null)));
        }
    }
}

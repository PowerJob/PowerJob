package tech.powerjob.worker.core.tracker.task.heavy;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tech.powerjob.common.PowerJobDKey;
import tech.powerjob.common.PowerSerializable;
import tech.powerjob.common.enums.ExecuteType;
import tech.powerjob.common.enums.InstanceStatus;
import tech.powerjob.common.enums.TimeExpressionType;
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
import tech.powerjob.worker.common.constants.TaskStatus;
import tech.powerjob.worker.persistence.InterceptedDatabase;
import tech.powerjob.worker.persistence.TaskDO;
import tech.powerjob.worker.pojo.request.TaskTrackerStartTaskReq;

import java.time.Duration;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.*;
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

    private final BlockingQueue<InstanceStatus> results = new LinkedBlockingQueue<>();
    private final CountDownLatch rootTask = new CountDownLatch(1);
    private InterceptedDatabase database;
    private HeavyTaskTracker tracker;

    @BeforeEach
    void setUp() throws Exception {
        System.setProperty(PowerJobDKey.WORKER_RUNTIME_SWAP_MAX_ACTIVE_TASK_NUM, "200");
        System.setProperty(PowerJobDKey.WORKER_RUNTIME_SWAP_TASK_SCHEDULE_INTERVAL_MS, "20");
        database = new InterceptedDatabase(StoreStrategy.MEMORY);
        tracker = HeavyTaskTracker.create(mapJob(), workerRuntime());
    }

    @AfterEach
    void tearDown() {
        tracker.stopTask();
        System.clearProperty(PowerJobDKey.WORKER_RUNTIME_SWAP_MAX_ACTIVE_TASK_NUM);
        System.clearProperty(PowerJobDKey.WORKER_RUNTIME_SWAP_TASK_SCHEDULE_INTERVAL_MS);
    }

    @Test
    void taskFailsIfTheDatabaseBreaksDownBeforeAllSubTasksAreExecuted() throws Exception {
        assertTrue(rootTask.await(10, TimeUnit.SECONDS));
        List<TaskDO> subTasks = tasks(INSTANCE_ID, 250);
        for (int i = 0; i < 250; i += 50) {
            assertTrue(tracker.submitTask(subTasks.subList(i, i + 50)));
        }
        succeed(CommonTaskTracker.ROOT_TASK_ID);
        subTasks.subList(0, 150).forEach(task -> succeed(task.getTaskId()));
        // All finished ones are in the file now, except for the root task. The other 100 are in the database.
        await(() -> database.countTasks(INSTANCE_ID) == 101 && database.countTasks(INSTANCE_ID, TaskStatus.WAITING_DISPATCH) == 100);

        database.breakDown();

        assertEquals(InstanceStatus.FAILED, results.poll(30, TimeUnit.SECONDS));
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

    private static ServerScheduleJobReq mapJob() {
        ServerScheduleJobReq req = new ServerScheduleJobReq();
        req.setInstanceId(INSTANCE_ID);
        req.setJobId(1L);
        req.setExecuteType(ExecuteType.MAP.name());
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
            }
        }

        @Override
        public <T> CompletionStage<T> ask(URL url, PowerSerializable request, Class<T> clz) {
            results.add(InstanceStatus.of(((TaskTrackerReportInstanceStatusReq) request).getInstanceStatus()));
            return CompletableFuture.completedFuture(clz.cast(AskResponse.succeed(null)));
        }
    }
}

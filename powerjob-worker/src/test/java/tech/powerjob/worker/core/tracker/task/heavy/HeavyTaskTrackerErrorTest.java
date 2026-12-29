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
import tech.powerjob.worker.core.tracker.manager.HeavyTaskTrackerManager;
import tech.powerjob.worker.persistence.InterceptedDatabase;
import tech.powerjob.worker.pojo.request.TaskTrackerStartTaskReq;

import java.util.Collections;
import java.util.Optional;
import java.util.concurrent.*;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The threads of a heavy task have to go on after an error, otherwise it is neither executed nor reported any more. GitHub#1075
 *
 * @author Echo009
 * @since 2026/12/29
 */
class HeavyTaskTrackerErrorTest {

    private static final long INSTANCE_ID = 1075L;
    private static final String WORKER = "127.0.0.1:27777";

    private final CompletableFuture<HeavyTaskTracker> tracker = new CompletableFuture<>();
    private final BlockingQueue<TaskTrackerReportInstanceStatusReq> reports = new LinkedBlockingQueue<>();
    private final CountDownLatch thrown = new CountDownLatch(1);
    private final Runnable error = () -> {
        thrown.countDown();
        throw new NoClassDefFoundError("com/example/Missing");
    };
    private InterceptedDatabase database;

    @BeforeEach
    void setUp() throws Exception {
        System.setProperty(PowerJobDKey.WORKER_STATUS_CHECK_PERIOD, "1");
        database = new InterceptedDatabase(StoreStrategy.MEMORY);
    }

    @AfterEach
    void tearDown() {
        System.clearProperty(PowerJobDKey.WORKER_STATUS_CHECK_PERIOD);
        Optional.ofNullable(HeavyTaskTrackerManager.getTaskTracker(INSTANCE_ID)).ifPresent(HeavyTaskTracker::stopTask);
    }

    @Test
    void finishedInstanceIsReportedAfterAnErrorOfTheStatusCheck() throws Exception {
        database.whileCounting.set(error);

        start(TimeExpressionType.API, null);

        TaskTrackerReportInstanceStatusReq report = reports.poll(10, TimeUnit.SECONDS);
        assertEquals(0, thrown.getCount());
        assertNotNull(report);
        assertEquals(InstanceStatus.SUCCEED.getV(), report.getInstanceStatus());
    }

    @Test
    void secondLevelTaskIsCheckedAfterAnErrorOfTheStatusCheck() throws Exception {
        database.whileCounting.set(error);

        start(TimeExpressionType.FIXED_RATE, "1000");

        // The status is checked every 5 seconds.
        TaskTrackerReportInstanceStatusReq report = reports.poll(15, TimeUnit.SECONDS);
        assertEquals(0, thrown.getCount());
        assertNotNull(report);
        assertTrue(report.getSucceedTaskNum() > 0);
    }

    @Test
    void secondLevelTaskIsLaunchedAgainAfterAnErrorOfTheLauncher() throws Exception {
        database.whileSaving.set(error);

        start(TimeExpressionType.FIXED_RATE, "1000");

        TaskTrackerReportInstanceStatusReq report = reports.poll(10, TimeUnit.SECONDS);
        assertEquals(0, thrown.getCount());
        assertNotNull(report);
        assertTrue(report.getTotalTaskNum() > 1, "launched " + report.getTotalTaskNum() + " times");
        assertTrue(report.getSucceedTaskNum() > 0);
    }

    /**
     * The next launch is scheduled when the previous one ends. The server can't notice that it's missing, because the status is still reported.
     */
    @Test
    void fixedDelayTaskIsLaunchedAgainAfterAnErrorAtTheEndOfTheLastLaunch() throws Exception {
        database.whileDeletingSubInstance.set(error);

        start(TimeExpressionType.FIXED_DELAY, "1000");

        // The error is thrown when the first launch ends, and the status is reported after 5 seconds.
        TaskTrackerReportInstanceStatusReq report = reports.poll(15, TimeUnit.SECONDS);
        assertEquals(0, thrown.getCount());
        assertNotNull(report);
        assertTrue(report.getTotalTaskNum() > 1, "launched " + report.getTotalTaskNum() + " times");
        assertTrue(report.getSucceedTaskNum() > 1);
    }

    private void start(TimeExpressionType timeExpressionType, String timeExpression) {
        ServerScheduleJobReq req = new ServerScheduleJobReq();
        req.setInstanceId(INSTANCE_ID);
        req.setJobId(1L);
        req.setExecuteType(ExecuteType.STANDALONE.name());
        req.setTimeExpressionType(timeExpressionType.name());
        req.setTimeExpression(timeExpression);
        req.setMaxInstanceNum(0);
        req.setThreadConcurrency(5);
        req.setAllWorkerAddress(Collections.singletonList(WORKER));
        HeavyTaskTrackerManager.atomicCreateTaskTracker(INSTANCE_ID, ignore -> HeavyTaskTracker.create(req, workerRuntime()));
        tracker.complete(HeavyTaskTrackerManager.getTaskTracker(INSTANCE_ID));
    }

    private WorkerRuntime workerRuntime() {
        WorkerAppInfo appInfo = new WorkerAppInfo();
        appInfo.setAppId(1L);
        WorkerRuntime runtime = new WorkerRuntime();
        runtime.setAppInfo(appInfo);
        runtime.setWorkerAddress(WORKER);
        runtime.setTaskPersistenceService(database);
        runtime.setTransporter(new SucceedingTransporter());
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

    /**
     * Every dispatched task succeeds at once.
     */
    private class SucceedingTransporter implements Transporter {

        @Override
        public Protocol getProtocol() {
            throw new UnsupportedOperationException();
        }

        @Override
        public void tell(URL url, PowerSerializable request) {
            if (request instanceof TaskTrackerStartTaskReq) {
                TaskTrackerStartTaskReq task = (TaskTrackerStartTaskReq) request;
                tracker.join().updateTaskStatus(task.getSubInstanceId(), task.getTaskId(), TaskStatus.WORKER_PROCESS_SUCCESS.getValue(), System.currentTimeMillis(), "");
            } else if (request instanceof TaskTrackerReportInstanceStatusReq) {
                reports.add((TaskTrackerReportInstanceStatusReq) request);
            }
        }

        @Override
        public <T> CompletionStage<T> ask(URL url, PowerSerializable request, Class<T> clz) {
            if (request instanceof TaskTrackerReportInstanceStatusReq) {
                reports.add((TaskTrackerReportInstanceStatusReq) request);
            }
            return CompletableFuture.completedFuture(clz.cast(AskResponse.succeed(null)));
        }
    }
}

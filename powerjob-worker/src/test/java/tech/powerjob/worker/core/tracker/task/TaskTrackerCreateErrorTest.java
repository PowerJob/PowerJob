package tech.powerjob.worker.core.tracker.task;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tech.powerjob.common.PowerSerializable;
import tech.powerjob.common.enums.ExecuteType;
import tech.powerjob.common.enums.InstanceStatus;
import tech.powerjob.common.enums.TimeExpressionType;
import tech.powerjob.common.model.WorkerAppInfo;
import tech.powerjob.common.request.ServerScheduleJobReq;
import tech.powerjob.common.request.ServerStopInstanceReq;
import tech.powerjob.common.request.TaskTrackerReportInstanceStatusReq;
import tech.powerjob.common.response.AskResponse;
import tech.powerjob.remote.framework.base.URL;
import tech.powerjob.remote.framework.transporter.Protocol;
import tech.powerjob.remote.framework.transporter.Transporter;
import tech.powerjob.worker.actors.TaskTrackerActor;
import tech.powerjob.worker.background.discovery.ServerDiscoveryService;
import tech.powerjob.worker.common.PowerJobWorkerConfig;
import tech.powerjob.worker.common.WorkerRuntime;
import tech.powerjob.worker.common.constants.StoreStrategy;
import tech.powerjob.worker.core.executor.ExecutorManager;
import tech.powerjob.worker.core.processor.ProcessResult;
import tech.powerjob.worker.core.tracker.manager.HeavyTaskTrackerManager;
import tech.powerjob.worker.core.tracker.manager.LightTaskTrackerManager;
import tech.powerjob.worker.extension.processor.ProcessorBean;
import tech.powerjob.worker.persistence.InterceptedDatabase;

import java.util.Collections;
import java.util.List;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.*;

/**
 * If a TaskTracker can't be created because of an error, such as the lack of threads, the instance has to fail, and nothing may be left behind.
 * Otherwise it's reported as running forever although it isn't executed, and it can't be stopped. GitHub#1243
 *
 * @author Echo009
 * @since 2026/12/29
 */
class TaskTrackerCreateErrorTest {

    private static final AtomicInteger IDS = new AtomicInteger(1_000_000);
    private static final String WORKER = "127.0.0.1:27777";
    private static final String NO_THREAD = "unable to create new native thread";

    private final long instanceId = IDS.incrementAndGet();
    private final List<TaskTrackerReportInstanceStatusReq> reports = new CopyOnWriteArrayList<>();
    private final AtomicInteger executions = new AtomicInteger();

    private final LimitedThreads statusThreads = new LimitedThreads();
    private final LimitedThreads executeThreads = new LimitedThreads();
    /**
     * Checks the status every 10 milliseconds, whatever the period is. The first check has to wait until the creation has failed.
     */
    private final ScheduledThreadPoolExecutor statusPool = new ScheduledThreadPoolExecutor(3, statusThreads) {
        @Override
        public ScheduledFuture<?> scheduleWithFixedDelay(Runnable command, long initialDelay, long delay, TimeUnit unit) {
            return super.scheduleWithFixedDelay(command, 500, 10, TimeUnit.MILLISECONDS);
        }

        @Override
        public ScheduledFuture<?> scheduleAtFixedRate(Runnable command, long initialDelay, long period, TimeUnit unit) {
            return super.scheduleAtFixedRate(command, 500, 10, TimeUnit.MILLISECONDS);
        }
    };
    private final ThreadPoolExecutor executePool = new ThreadPoolExecutor(1, 1, 1, TimeUnit.MINUTES, new LinkedBlockingQueue<>(), executeThreads);
    private InterceptedDatabase database;
    private TaskTrackerActor actor;

    @BeforeEach
    void setUp() throws Exception {
        database = new InterceptedDatabase(StoreStrategy.MEMORY);
        actor = new TaskTrackerActor(workerRuntime());
        // The worker has already executed tasks, so there is a thread which executes whatever is left in the queue.
        statusPool.prestartCoreThread();
    }

    @AfterEach
    void tearDown() {
        stopInstance();
        statusPool.shutdownNow();
        executePool.shutdownNow();
    }

    @Test
    void lightTaskFailsWithoutAThreadForTheStatusReport() throws Exception {
        statusThreads.available.set(0);

        schedule(lightTask(0));

        assertLightTaskFailedAndIsGone();
    }

    @Test
    void lightTaskFailsWithoutAThreadForTheTimeoutCheck() throws Exception {
        statusThreads.available.set(1);

        schedule(lightTask(100));

        assertLightTaskFailedAndIsGone();
    }

    /**
     * The timeout is checked at another rate if it's at least 1 second.
     */
    @Test
    void lightTaskFailsWithoutAThreadForTheTimeoutCheckOfALongerTask() throws Exception {
        statusThreads.available.set(1);

        schedule(lightTask(60_000));

        assertLightTaskFailedAndIsGone();
    }

    @Test
    void lightTaskFailsWithoutAThreadToExecuteIt() throws Exception {
        executeThreads.available.set(0);

        schedule(lightTask(0));

        assertLightTaskFailedAndIsGone();
    }

    @Test
    void heavyTaskFailsAndCanBeDispatchedAgain() throws Exception {
        // The error is thrown after the root task has been saved and the first thread has been started.
        schedule(heavyTask(new ServerScheduleJobReq() {
            @Override
            public String getExecuteType() {
                if (database.countTasks(instanceId) > 0) {
                    throw new Error(NO_THREAD);
                }
                return super.getExecuteType();
            }
        }));

        assertFailed("java.lang.Error: " + NO_THREAD);
        assertNull(HeavyTaskTrackerManager.getTaskTracker(instanceId));
        assertEquals(0, database.countTasks(instanceId));
        await(() -> Thread.getAllStackTraces().keySet().stream().noneMatch(t -> t.getName().startsWith("ctttp-" + instanceId)), "threads are left");

        schedule(heavyTask(new ServerScheduleJobReq()));

        assertNotNull(HeavyTaskTrackerManager.getTaskTracker(instanceId));
        assertEquals(1, reports.size());
    }

    @Test
    void reasonIsReportedIfTheThreadPoolHasNotBeenCreatedYet() throws Exception {
        ServerScheduleJobReq req = heavyTask(new ServerScheduleJobReq());
        req.setTimeExpressionType(TimeExpressionType.FIXED_RATE.name());
        req.setTimeExpression("invalid");

        schedule(req);

        assertFailed("java.lang.NumberFormatException: For input string: \"invalid\"");
    }

    private void assertLightTaskFailedAndIsGone() throws Exception {
        assertFailed("java.lang.Error: " + NO_THREAD);
        assertNull(LightTaskTrackerManager.getTaskTracker(instanceId));
        await(() -> statusPool.getQueue().isEmpty() && statusPool.getActiveCount() == 0, "the status is still checked");
        assertEquals(1, reports.size());
        assertEquals(0, executions.get());
    }

    private void assertFailed(String reason) {
        assertEquals(1, reports.size());
        assertEquals(InstanceStatus.FAILED.getV(), reports.get(0).getInstanceStatus());
        assertEquals("init TaskTracker failed, reason: " + reason, reports.get(0).getResult());
    }

    private static void await(BooleanSupplier condition, String message) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (!condition.getAsBoolean()) {
            assertTrue(System.nanoTime() < deadline, message);
            Thread.sleep(10);
        }
    }

    /**
     * In another thread, because the map of TaskTrackers would block it forever if one were removed while it's created.
     */
    private void schedule(ServerScheduleJobReq req) throws Exception {
        CompletableFuture.runAsync(() -> actor.onReceiveServerScheduleJobReq(req)).get(5, TimeUnit.SECONDS);
    }

    private void stopInstance() {
        ServerStopInstanceReq req = new ServerStopInstanceReq();
        req.setInstanceId(instanceId);
        actor.onReceiveServerStopInstanceReq(req);
    }

    private ServerScheduleJobReq lightTask(long timeoutMs) {
        ServerScheduleJobReq req = new ServerScheduleJobReq();
        req.setInstanceId(instanceId);
        req.setJobId(1L);
        req.setExecuteType(ExecuteType.STANDALONE.name());
        req.setTimeExpressionType(TimeExpressionType.API.name());
        req.setInstanceTimeoutMS(timeoutMs);
        req.setMeta("{}");
        return req;
    }

    private ServerScheduleJobReq heavyTask(ServerScheduleJobReq req) {
        req.setInstanceId(instanceId);
        req.setJobId(1L);
        req.setExecuteType(ExecuteType.MAP.name());
        req.setTimeExpressionType(TimeExpressionType.API.name());
        req.setAllWorkerAddress(Collections.singletonList(WORKER));
        return req;
    }

    private WorkerRuntime workerRuntime() {
        PowerJobWorkerConfig config = new PowerJobWorkerConfig();
        WorkerAppInfo appInfo = new WorkerAppInfo();
        appInfo.setAppId(1L);
        WorkerRuntime runtime = new WorkerRuntime();
        runtime.setAppInfo(appInfo);
        runtime.setWorkerConfig(config);
        runtime.setWorkerAddress(WORKER);
        runtime.setTaskPersistenceService(database);
        runtime.setTransporter(new ReportCollector());
        runtime.setExecutorManager(new ExecutorManager(config) {
            @Override
            public ScheduledExecutorService getLightweightTaskStatusCheckExecutor() {
                return statusPool;
            }

            @Override
            public ExecutorService getLightweightTaskExecutorService() {
                return executePool;
            }
        });
        runtime.setProcessorLoader(definition -> new ProcessorBean().setProcessor(context -> {
            executions.incrementAndGet();
            return new ProcessResult(true);
        }));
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
     * Not an OutOfMemoryError, because JUnit doesn't handle it as a failure of the test.
     */
    private static class LimitedThreads implements ThreadFactory {

        private final AtomicInteger available = new AtomicInteger(Integer.MAX_VALUE);

        @Override
        public Thread newThread(Runnable r) {
            if (available.getAndDecrement() <= 0) {
                throw new Error(NO_THREAD);
            }
            return new Thread(r);
        }
    }

    private class ReportCollector implements Transporter {

        @Override
        public Protocol getProtocol() {
            throw new UnsupportedOperationException();
        }

        @Override
        public void tell(URL url, PowerSerializable request) {
            if (request instanceof TaskTrackerReportInstanceStatusReq) {
                reports.add((TaskTrackerReportInstanceStatusReq) request);
            }
        }

        @Override
        public <T> CompletionStage<T> ask(URL url, PowerSerializable request, Class<T> clz) {
            tell(url, request);
            return CompletableFuture.completedFuture(clz.cast(AskResponse.succeed(null)));
        }
    }
}

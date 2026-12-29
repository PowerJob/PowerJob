package tech.powerjob.worker.core.tracker.task.light;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledForJreRange;
import org.junit.jupiter.api.condition.JRE;
import org.slf4j.LoggerFactory;
import tech.powerjob.common.PowerJobDKey;
import tech.powerjob.common.SystemInstanceResult;
import tech.powerjob.common.enums.ExecuteType;
import tech.powerjob.common.enums.InstanceStatus;
import tech.powerjob.common.model.WorkerAppInfo;
import tech.powerjob.common.request.ServerScheduleJobReq;
import tech.powerjob.common.request.TaskTrackerReportInstanceStatusReq;
import tech.powerjob.worker.common.PowerJobWorkerConfig;
import tech.powerjob.worker.common.WorkerRuntime;
import tech.powerjob.worker.core.executor.ExecutorManager;
import tech.powerjob.worker.core.processor.ProcessResult;
import tech.powerjob.worker.core.processor.sdk.BasicProcessor;
import tech.powerjob.worker.extension.processor.ProcessorBean;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * An error of a processor has to fail the task like an exception, otherwise the instance is running forever. GitHub#1075
 *
 * @author Echo009
 * @since 2026/12/29
 */
class LightTaskTrackerErrorTest {

    private final Logger logger = (Logger) LoggerFactory.getLogger(LightTaskTracker.class);
    private final ListAppender<ILoggingEvent> logs = new ListAppender<>();
    private final AtomicInteger executions = new AtomicInteger();
    private final CompletableFuture<TaskTrackerReportInstanceStatusReq> report = new CompletableFuture<>();
    private volatile boolean spinning = true;
    private ExecutorManager executors;
    private LightTaskTracker tracker;

    @BeforeEach
    void setUp() {
        logs.start();
        logger.addAppender(logs);
    }

    @AfterEach
    void tearDown() {
        logger.detachAppender(logs);
        spinning = false;
        tracker.destroy();
        executors.getLightweightTaskExecutorService().shutdownNow();
        executors.getLightweightTaskStatusCheckExecutor().shutdownNow();
        executors.shutdown();
    }

    @Test
    void errorFailsTheTaskAndIsLogged() throws Exception {
        start(0, 0, context -> {
            throw new NoClassDefFoundError("com/example/Missing");
        });

        assertReported(InstanceStatus.FAILED, "java.lang.NoClassDefFoundError: com/example/Missing", 5);
        assertEquals(1, executions.get());
        assertEquals(1, loggedErrors());
    }

    @Test
    void errorIsRetried() throws Exception {
        start(2, 0, context -> {
            if (executions.get() == 1) {
                throw new StackOverflowError();
            }
            return new ProcessResult(true, "retry " + context.getCurrentRetryTimes());
        });

        assertReported(InstanceStatus.SUCCEED, "retry 1", 5);
        assertEquals(2, executions.get());
    }

    @Test
    void taskFailsWhenRetriesAreUsedUp() throws Exception {
        start(2, 0, context -> {
            throw new OutOfMemoryError("execution " + executions.get());
        });

        assertReported(InstanceStatus.FAILED, "java.lang.OutOfMemoryError: execution 3", 5);
        assertEquals(3, executions.get());
        assertEquals(3, loggedErrors());
    }

    /**
     * A thread is stopped by a ThreadDeath, which is an error as well. It's neither the result of the task nor a reason to retry it.
     */
    @Test
    @EnabledForJreRange(max = JRE.JAVA_19, disabledReason = "Thread.stop() isn't supported any more")
    @SuppressWarnings("StatementWithEmptyBody")
    void forceStoppedTaskIsReportedAsSuch() throws Exception {
        System.setProperty(PowerJobDKey.WORKER_ALLOWED_FORCE_STOP_THREAD, "true");
        try {
            start(2, 100, context -> {
                while (spinning) {
                    // Ignores the interrupt.
                }
                return new ProcessResult(true);
            });

            // The status is reported for the first time after 5 to 10 seconds.
            assertReported(InstanceStatus.FAILED, SystemInstanceResult.INSTANCE_EXECUTE_TIMEOUT_FORCE_STOP, 15);
        } finally {
            System.clearProperty(PowerJobDKey.WORKER_ALLOWED_FORCE_STOP_THREAD);
        }
        assertEquals(1, executions.get());
        assertEquals(0, loggedErrors());
    }

    private long loggedErrors() {
        return logs.list.stream().filter(e -> e.getThrowableProxy() != null).count();
    }

    private void assertReported(InstanceStatus status, String result, int seconds) throws Exception {
        TaskTrackerReportInstanceStatusReq req = report.get(seconds, TimeUnit.SECONDS);
        assertEquals(result, req.getResult());
        assertEquals(status.getV(), req.getInstanceStatus());
    }

    private void start(int retryTimes, long timeoutMs, BasicProcessor processor) {
        PowerJobWorkerConfig config = new PowerJobWorkerConfig();
        executors = new ExecutorManager(config);
        WorkerAppInfo appInfo = new WorkerAppInfo();
        appInfo.setAppId(1L);
        WorkerRuntime runtime = new WorkerRuntime();
        runtime.setAppInfo(appInfo);
        runtime.setWorkerConfig(config);
        runtime.setExecutorManager(executors);
        runtime.setWorkerAddress("127.0.0.1:27777");
        CountDownLatch constructed = new CountDownLatch(1);
        runtime.setProcessorLoader(definition -> new ProcessorBean().setProcessor(context -> {
            assertTrue(constructed.await(5, TimeUnit.SECONDS));
            executions.incrementAndGet();
            return processor.process(context);
        }));

        ServerScheduleJobReq req = new ServerScheduleJobReq();
        req.setJobId(1L);
        req.setInstanceId(2L);
        req.setExecuteType(ExecuteType.STANDALONE.name());
        req.setTaskRetryNum(retryTimes);
        req.setInstanceTimeoutMS(timeoutMs);
        req.setMeta("{}");
        tracker = new LightTaskTracker(req, runtime) {
            @Override
            protected void reportFinalStatusThenDestroy(WorkerRuntime worker, TaskTrackerReportInstanceStatusReq result) {
                report.complete(result);
            }
        };
        constructed.countDown();
    }
}

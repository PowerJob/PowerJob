package tech.powerjob.worker.core.tracker.task.heavy;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import tech.powerjob.common.PowerSerializable;
import tech.powerjob.common.enums.ExecuteType;
import tech.powerjob.common.enums.InstanceStatus;
import tech.powerjob.common.enums.TimeExpressionType;
import tech.powerjob.common.model.InstanceDetail;
import tech.powerjob.common.model.WorkerAppInfo;
import tech.powerjob.common.request.ServerQueryInstanceStatusReq;
import tech.powerjob.common.request.ServerScheduleJobReq;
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

import java.lang.reflect.Field;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The status is only checked every 5 seconds, which must not limit how often a second-level job is executed. GitHub#751, GitHub#1180
 *
 * @author Echo009
 * @since 2026/12/29
 */
class FrequentTaskTrackerIntervalTest {

    private static final long INSTANCE_ID = 751L;
    private static final String WORKER = "127.0.0.1:27777";
    /**
     * Far less than the interval of the status check.
     */
    private static final long DEADLINE_MS = 3000;

    private final CompletableFuture<HeavyTaskTracker> tracker = new CompletableFuture<>();
    private final List<TaskTrackerStartTaskReq> dispatched = new CopyOnWriteArrayList<>();
    private volatile boolean answer = true;
    private InterceptedDatabase database;

    @AfterEach
    void tearDown() {
        Optional.ofNullable(HeavyTaskTrackerManager.getTaskTracker(INSTANCE_ID)).ifPresent(HeavyTaskTracker::stopTask);
    }

    @Test
    void fixedDelayStartsWhenTheTaskIsFinished() throws Exception {
        start(TimeExpressionType.FIXED_DELAY, "100", 0, 0);

        await(() -> dispatched.size() >= 5);
        assertSucceeded(4);
    }

    /**
     * The status check used to hide it if the unit of the delay was mistaken.
     */
    @Test
    void fixedDelayIsAtLeast50Milliseconds() throws Exception {
        long begin = System.nanoTime();
        start(TimeExpressionType.FIXED_DELAY, "1", 0, 0);

        await(() -> dispatched.size() >= 5);
        assertTrue(System.nanoTime() - begin >= TimeUnit.MILLISECONDS.toNanos(4 * 50));
    }

    @Test
    void finishedTaskDoesNotCountAsARunningOne() throws Exception {
        start(TimeExpressionType.FIXED_RATE, "200", 1, 0);

        await(() -> dispatched.size() >= 5);
        assertSucceeded(4);
        assertTrue(history().stream().noneMatch(x -> "TOO_MUCH_INSTANCE".equals(x.getResult())), history().toString());
    }

    @Test
    void failedTaskIsRetriedBeforeItsSubInstanceEnds() throws Exception {
        answer = false;
        start(TimeExpressionType.FIXED_DELAY, "100", 0, 1);
        await(() -> dispatched.size() == 1);

        report(dispatched.get(0), TaskStatus.WORKER_PROCESS_FAILED);
        assertEquals(1, database.countTasks(INSTANCE_ID, TaskStatus.WAITING_DISPATCH));
        report(dispatched.get(0), TaskStatus.WORKER_PROCESS_SUCCESS);

        await(() -> dispatched.size() == 2);
        assertSucceeded(1);
    }

    @Test
    void runningTaskStillCountsAsARunningOne() throws Exception {
        answer = false;
        start(TimeExpressionType.FIXED_RATE, "100", 1, 0);

        await(() -> history().stream().filter(x -> "TOO_MUCH_INSTANCE".equals(x.getResult())).count() >= 3);
        assertEquals(1, dispatched.size());
    }

    /**
     * A task may be reported several times.
     */
    @Test
    void subInstanceEndsOnlyOnce() throws Exception {
        answer = false;
        start(TimeExpressionType.FIXED_DELAY, "60000", 0, 0);
        await(() -> dispatched.size() == 1);
        TaskTrackerStartTaskReq task = dispatched.get(0);

        ExecutorService pool = Executors.newFixedThreadPool(4);
        try {
            List<Callable<Object>> calls = Collections.nCopies(8, () -> {
                report(task, TaskStatus.WORKER_PROCESS_SUCCESS);
                return null;
            });
            for (Future<Object> call : pool.invokeAll(calls)) {
                call.get();
            }
        } finally {
            pool.shutdownNow();
        }
        await(() -> database.countTasks(INSTANCE_ID) == 0);

        // The other checks may still be running.
        Thread.sleep(100);
        assertEquals(1, count("succeedTimes"));
        assertEquals(0, count("failedTimes"));
    }

    /**
     * The other types may have more tasks, so they still wait for the status check.
     */
    @Test
    void onlyStandaloneJobEndsAtOnce() throws Exception {
        answer = false;
        start(ExecuteType.MAP, TimeExpressionType.FIXED_DELAY, "60000", 0, 0);
        await(() -> dispatched.size() == 1);

        report(dispatched.get(0), TaskStatus.WORKER_PROCESS_SUCCESS);

        // The first status check is 5 seconds after the start.
        Thread.sleep(200);
        assertEquals(1, database.countTasks(INSTANCE_ID, TaskStatus.WORKER_PROCESS_SUCCESS));
        assertEquals(0, count("succeedTimes"));
    }

    private long count(String field) throws Exception {
        Field counter = FrequentTaskTracker.class.getDeclaredField(field);
        counter.setAccessible(true);
        return ((AtomicLong) counter.get(tracker.join())).get();
    }

    private void assertSucceeded(int count) throws Exception {
        await(() -> history().stream().filter(x -> x.getStatus() == InstanceStatus.SUCCEED.getV()).count() >= count);
        assertTrue(history().stream().noneMatch(x -> x.getStatus() == InstanceStatus.FAILED.getV()), history().toString());
    }

    private List<InstanceDetail.SubInstanceDetail> history() {
        return tracker.join().fetchRunningStatus(new ServerQueryInstanceStatusReq()).getSubInstanceDetails().stream().map(x -> (InstanceDetail.SubInstanceDetail) x).collect(Collectors.toList());
    }

    private static void await(Callable<Boolean> condition) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(DEADLINE_MS);
        while (!condition.call()) {
            assertTrue(System.nanoTime() < deadline, "timeout");
            Thread.sleep(10);
        }
    }

    private void report(TaskTrackerStartTaskReq task, TaskStatus status) {
        tracker.join().updateTaskStatus(task.getSubInstanceId(), task.getTaskId(), status.getValue(), System.currentTimeMillis(), "");
    }

    private void start(TimeExpressionType timeExpressionType, String timeExpression, int maxInstanceNum, int taskRetryNum) throws Exception {
        start(ExecuteType.STANDALONE, timeExpressionType, timeExpression, maxInstanceNum, taskRetryNum);
    }

    private void start(ExecuteType executeType, TimeExpressionType timeExpressionType, String timeExpression, int maxInstanceNum, int taskRetryNum) throws Exception {
        database = new InterceptedDatabase(StoreStrategy.MEMORY);
        ServerScheduleJobReq req = new ServerScheduleJobReq();
        req.setInstanceId(INSTANCE_ID);
        req.setJobId(1L);
        req.setExecuteType(executeType.name());
        req.setTimeExpressionType(timeExpressionType.name());
        req.setTimeExpression(timeExpression);
        req.setMaxInstanceNum(maxInstanceNum);
        req.setTaskRetryNum(taskRetryNum);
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
        runtime.setTransporter(new AnsweringTransporter());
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
     * Every dispatched task ends at once, unless a test reports its status itself.
     */
    private class AnsweringTransporter implements Transporter {

        @Override
        public Protocol getProtocol() {
            throw new UnsupportedOperationException();
        }

        @Override
        public void tell(URL url, PowerSerializable request) {
            if (request instanceof TaskTrackerStartTaskReq) {
                dispatched.add((TaskTrackerStartTaskReq) request);
                if (answer) {
                    report((TaskTrackerStartTaskReq) request, TaskStatus.WORKER_PROCESS_SUCCESS);
                }
            }
        }

        @Override
        public <T> CompletionStage<T> ask(URL url, PowerSerializable request, Class<T> clz) {
            return CompletableFuture.completedFuture(clz.cast(AskResponse.succeed(null)));
        }
    }
}

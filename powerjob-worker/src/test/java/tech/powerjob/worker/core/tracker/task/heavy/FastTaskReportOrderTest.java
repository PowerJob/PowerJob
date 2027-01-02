package tech.powerjob.worker.core.tracker.task.heavy;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tech.powerjob.common.PowerSerializable;
import tech.powerjob.common.enums.ExecuteType;
import tech.powerjob.common.enums.ProcessorType;
import tech.powerjob.common.enums.TimeExpressionType;
import tech.powerjob.common.model.InstanceDetail;
import tech.powerjob.common.request.ServerQueryInstanceStatusReq;
import tech.powerjob.common.request.ServerScheduleJobReq;
import tech.powerjob.common.response.AskResponse;
import tech.powerjob.remote.framework.base.URL;
import tech.powerjob.remote.framework.transporter.Protocol;
import tech.powerjob.remote.framework.transporter.Transporter;
import tech.powerjob.worker.common.PowerJobWorkerConfig;
import tech.powerjob.worker.common.WorkerRuntime;
import tech.powerjob.worker.common.constants.StoreStrategy;
import tech.powerjob.worker.common.constants.TaskStatus;
import tech.powerjob.worker.core.processor.ProcessResult;
import tech.powerjob.worker.core.processor.sdk.BasicProcessor;
import tech.powerjob.worker.core.tracker.processor.ProcessorTracker;
import tech.powerjob.worker.extension.processor.ProcessorBean;
import tech.powerjob.worker.persistence.InterceptedDatabase;
import tech.powerjob.worker.persistence.TaskDO;
import tech.powerjob.worker.pojo.request.ProcessorReportTaskStatusReq;
import tech.powerjob.worker.pojo.request.TaskTrackerStartTaskReq;

import java.lang.reflect.Field;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.*;

import static org.junit.jupiter.api.Assertions.*;

/**
 * A task can be finished before the ProcessorTracker reports that it has received it. The reports can arrive in any order, and the result must not be dropped, otherwise the instance never ends.
 *
 * @author Echo009
 * @since 2027/01/01
 */
class FastTaskReportOrderTest {

    private static final long INSTANCE_ID = 1L;
    private static final String WORKER = "127.0.0.1:27777";
    private static final int RECEIVED = TaskStatus.WORKER_RECEIVED.getValue();
    private static final int PROCESSING = TaskStatus.WORKER_PROCESSING.getValue();
    private static final int SUCCESS = TaskStatus.WORKER_PROCESS_SUCCESS.getValue();
    private static final int FAILED = TaskStatus.WORKER_PROCESS_FAILED.getValue();

    private final BlockingQueue<TaskTrackerStartTaskReq> dispatched = new LinkedBlockingQueue<>();
    private final Map<Integer, ProcessorReportTaskStatusReq> reports = new ConcurrentHashMap<>();
    private volatile boolean processorSucceeds = true;

    private InterceptedDatabase database;
    private WorkerRuntime runtime;
    private HeavyTaskTracker taskTracker;
    private ProcessorTracker processorTracker;

    @BeforeEach
    void setUp() throws Exception {
        database = new InterceptedDatabase(StoreStrategy.MEMORY);
        BasicProcessor processor = context -> new ProcessResult(processorSucceeds, "result");
        runtime = new WorkerRuntime();
        runtime.setWorkerAddress(WORKER);
        runtime.setWorkerConfig(new PowerJobWorkerConfig());
        runtime.setTaskPersistenceService(database);
        runtime.setTransporter(new RecordingTransporter());
        runtime.setProcessorLoader(definition -> new ProcessorBean().setProcessor(processor).setClassLoader(getClass().getClassLoader()));
        taskTracker = taskTracker();
    }

    @AfterEach
    void tearDown() {
        taskTracker.destroy();
        if (processorTracker != null) {
            processorTracker.destroy();
        }
    }

    @Test
    void resultIsKeptInWhateverOrderTheReportsArrive() throws Exception {
        int[][] orders = {
                {RECEIVED, PROCESSING, SUCCESS}, {RECEIVED, SUCCESS, PROCESSING},
                {PROCESSING, RECEIVED, SUCCESS}, {PROCESSING, SUCCESS, RECEIVED},
                {SUCCESS, RECEIVED, PROCESSING}, {SUCCESS, PROCESSING, RECEIVED}};
        List<TaskDO> tasks = InterceptedDatabase.tasks(INSTANCE_ID, orders.length);
        assertTrue(database.batchSave(tasks));

        for (int i = 0; i < orders.length; i++) {
            String taskId = tasks.get(i).getTaskId();
            executeBeforeItIsReportedAsReceived(tasks.get(i));
            for (int status : orders[i]) {
                deliver(status);
            }
            TaskDO task = database.getTask(INSTANCE_ID, taskId).orElseThrow(AssertionError::new);
            assertEquals(SUCCESS, task.getStatus(), "order " + i);
            assertEquals("result", task.getResult(), "order " + i);
        }
    }

    @Test
    void failureIsKeptIfItArrivesAfterReceived() throws Exception {
        processorSucceeds = false;
        List<TaskDO> tasks = InterceptedDatabase.tasks(INSTANCE_ID, 1);
        assertTrue(database.batchSave(tasks));

        executeBeforeItIsReportedAsReceived(tasks.get(0));
        deliver(RECEIVED);
        deliver(FAILED);

        assertEquals(1, database.countTasks(INSTANCE_ID, TaskStatus.WORKER_PROCESS_FAILED));
    }

    private void executeBeforeItIsReportedAsReceived(TaskDO task) throws Exception {
        reports.clear();
        assertTrue(taskTracker.dispatchTask(task, WORKER));
        TaskTrackerStartTaskReq req = dispatched.remove();
        if (processorTracker == null) {
            processorTracker = new ProcessorTracker(req, runtime);
            Field threadPool = ProcessorTracker.class.getDeclaredField("threadPool");
            threadPool.setAccessible(true);
            ((ExecutorService) threadPool.get(processorTracker)).shutdown();
            threadPool.set(processorTracker, new OvertakingThreadPool());
        }
        TaskDO received = new TaskDO();
        received.setTaskId(req.getTaskId());
        received.setTaskName(req.getTaskName());
        received.setSubInstanceId(req.getSubInstanceId());
        received.setFailedCnt(req.getTaskCurrentRetryNums());
        processorTracker.submitTask(received);
        assertEquals(3, reports.size());
    }

    private void deliver(int status) {
        ProcessorReportTaskStatusReq report = reports.get(status);
        taskTracker.updateTaskStatus(report.getSubInstanceId(), report.getTaskId(), report.getStatus(), report.getReportTime(), report.getResult());
    }

    private HeavyTaskTracker taskTracker() {
        ServerScheduleJobReq req = new ServerScheduleJobReq();
        req.setInstanceId(INSTANCE_ID);
        req.setJobId(1L);
        req.setExecuteType(ExecuteType.MAP_REDUCE.name());
        req.setProcessorType(ProcessorType.BUILT_IN.name());
        req.setTimeExpressionType(TimeExpressionType.API.name());
        req.setThreadConcurrency(1);
        req.setTaskRetryNum(0);
        req.setAllWorkerAddress(Collections.singletonList(WORKER));
        return new HeavyTaskTracker(req, runtime) {
            @Override
            protected void initTaskTracker(ServerScheduleJobReq req) {
                // The test dispatches the tasks.
            }

            @Override
            public InstanceDetail fetchRunningStatus(ServerQueryInstanceStatusReq req) {
                throw new UnsupportedOperationException();
            }
        };
    }

    /**
     * The submitting thread goes on after the task has ended and the clock has advanced.
     */
    private static class OvertakingThreadPool extends ThreadPoolExecutor {

        OvertakingThreadPool() {
            super(1, 1, 1, TimeUnit.MINUTES, new LinkedBlockingQueue<>());
        }

        @Override
        public Future<?> submit(Runnable task) {
            Future<?> future = super.submit(task);
            try {
                future.get(10, TimeUnit.SECONDS);
            } catch (Exception e) {
                throw new AssertionError(e);
            }
            long end = System.currentTimeMillis();
            while (System.currentTimeMillis() <= end) {
                Thread.yield();
            }
            return future;
        }
    }

    private class RecordingTransporter implements Transporter {

        @Override
        public Protocol getProtocol() {
            throw new UnsupportedOperationException();
        }

        @Override
        public void tell(URL url, PowerSerializable request) {
            if (request instanceof TaskTrackerStartTaskReq) {
                dispatched.add((TaskTrackerStartTaskReq) request);
            } else if (request instanceof ProcessorReportTaskStatusReq) {
                record((ProcessorReportTaskStatusReq) request);
            }
        }

        @Override
        public <T> CompletionStage<T> ask(URL url, PowerSerializable request, Class<T> clz) {
            record((ProcessorReportTaskStatusReq) request);
            return CompletableFuture.completedFuture(clz.cast(AskResponse.succeed(null)));
        }

        private void record(ProcessorReportTaskStatusReq report) {
            reports.put(report.getStatus(), report);
        }
    }
}

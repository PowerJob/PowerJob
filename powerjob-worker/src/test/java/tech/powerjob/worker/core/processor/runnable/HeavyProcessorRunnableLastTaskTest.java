package tech.powerjob.worker.core.processor.runnable;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import tech.powerjob.common.PowerSerializable;
import tech.powerjob.common.enums.ExecuteType;
import tech.powerjob.common.response.AskResponse;
import tech.powerjob.remote.framework.base.URL;
import tech.powerjob.remote.framework.transporter.Protocol;
import tech.powerjob.remote.framework.transporter.Transporter;
import tech.powerjob.worker.common.PowerJobWorkerConfig;
import tech.powerjob.worker.common.WorkerRuntime;
import tech.powerjob.worker.common.constants.StoreStrategy;
import tech.powerjob.worker.common.constants.TaskConstant;
import tech.powerjob.worker.common.constants.TaskStatus;
import tech.powerjob.worker.core.processor.ProcessResult;
import tech.powerjob.worker.core.processor.TaskContext;
import tech.powerjob.worker.core.processor.TaskResult;
import tech.powerjob.worker.core.processor.sdk.MapReduceProcessor;
import tech.powerjob.worker.extension.processor.ProcessorBean;
import tech.powerjob.worker.persistence.InterceptedDatabase;
import tech.powerjob.worker.persistence.TaskDO;
import tech.powerjob.worker.pojo.model.InstanceInfo;
import tech.powerjob.worker.pojo.request.ProcessorReportTaskStatusReq;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.*;

import static org.junit.jupiter.api.Assertions.*;
import static tech.powerjob.worker.persistence.InterceptedDatabase.tasks;

/**
 * The last task loads the results of all sub tasks from the database. Its thread is interrupted if the user stops the instance.
 *
 * @author Echo009
 * @since 2026/12/27
 */
class HeavyProcessorRunnableLastTaskTest {

    private static final long INSTANCE_ID = 1179L;
    private static final long OTHER_INSTANCE_ID = 1180L;

    private final ExecutorService processors = Executors.newSingleThreadExecutor();
    private final List<Integer> reportedStatus = new CopyOnWriteArrayList<>();
    private volatile List<TaskResult> reduced;
    private InterceptedDatabase database;

    @AfterEach
    void tearDown() {
        stop();
    }

    @Test
    void reduceReceivesTheResultsOfAllSubTasks() throws Exception {
        useDatabase(StoreStrategy.MEMORY);

        runLastTask();

        assertEquals(20, reduced.size());
        assertEquals(TaskStatus.WORKER_PROCESS_SUCCESS.getValue(), reportedStatus.get(1));
    }

    @Test
    void reduceIsNotCalledIfTheResultsCannotBeLoaded() throws Exception {
        useDatabase(StoreStrategy.MEMORY);
        database.breakDown();

        runLastTask();

        assertNull(reduced, "reduce would mistake them for no results");
        assertEquals(TaskStatus.WORKER_PROCESS_FAILED.getValue(), reportedStatus.get(1));
    }

    @Test
    void stoppingDoesNotInterruptTheThreadWhichLoadsTheResults() throws Exception {
        useDatabase(StoreStrategy.MEMORY);
        CompletableFuture<Boolean> interrupted = new CompletableFuture<>();
        database.whileLoadingResults.set(() -> {
            stop();
            interrupted.complete(Thread.currentThread().isInterrupted());
        });

        runLastTask();

        assertFalse(interrupted.get(5, TimeUnit.SECONDS));
        assertNull(reduced, "a stopped instance must not be reduced");
    }

    @Test
    void otherTasksCanStillUseTheDatabaseFileAfterTheInstanceIsStopped() throws Exception {
        useDatabase(StoreStrategy.DISK);
        database.batchSave(tasks(OTHER_INSTANCE_ID, 5000));
        database.disableCache();
        CompletableFuture<Integer> loaded = new CompletableFuture<>();
        database.whileLoadingResults.set(() -> {
            stop();
            loaded.complete(database.getAllTaskResult(INSTANCE_ID, INSTANCE_ID).size());
        });

        runLastTask();

        assertEquals(20, loaded.get(5, TimeUnit.SECONDS));
        assertEquals(5000, database.countTasks(OTHER_INSTANCE_ID));
        assertTrue(database.batchSave(tasks(OTHER_INSTANCE_ID + 1, 1)));
    }

    private void useDatabase(StoreStrategy strategy) throws Exception {
        database = new InterceptedDatabase(strategy);
        List<TaskDO> finished = tasks(INSTANCE_ID, 20);
        finished.forEach(task -> task.setStatus(TaskStatus.WORKER_PROCESS_SUCCESS.getValue()));
        database.batchSave(finished);
    }

    /**
     * This is what the ProcessorTracker does.
     */
    private void stop() {
        processors.shutdownNow();
    }

    private void runLastTask() throws Exception {
        InstanceInfo instanceInfo = new InstanceInfo();
        instanceInfo.setInstanceId(INSTANCE_ID);
        instanceInfo.setExecuteType(ExecuteType.MAP_REDUCE.name());
        TaskDO task = new TaskDO();
        task.setInstanceId(INSTANCE_ID);
        task.setSubInstanceId(INSTANCE_ID);
        task.setTaskId("9999");
        task.setTaskName(TaskConstant.LAST_TASK_NAME);
        task.setFailedCnt(0);
        WorkerRuntime runtime = new WorkerRuntime();
        runtime.setWorkerConfig(new PowerJobWorkerConfig());
        runtime.setTaskPersistenceService(database);
        runtime.setTransporter(new RecordingTransporter());

        processors.execute(new HeavyProcessorRunnable(instanceInfo, "127.0.0.1:27777", task,
                new ProcessorBean().setProcessor(new Reducer()), null, new ConcurrentLinkedQueue<>(), runtime));

        assertTimeoutPreemptively(Duration.ofSeconds(10), () -> {
            while (reportedStatus.size() < 2) {
                Thread.sleep(10);
            }
        });
    }

    private class Reducer implements MapReduceProcessor {

        @Override
        public ProcessResult process(TaskContext context) {
            throw new UnsupportedOperationException();
        }

        @Override
        public ProcessResult reduce(TaskContext context, List<TaskResult> taskResults) {
            reduced = taskResults;
            return new ProcessResult(true);
        }
    }

    private class RecordingTransporter implements Transporter {

        @Override
        public Protocol getProtocol() {
            throw new UnsupportedOperationException();
        }

        @Override
        public void tell(URL url, PowerSerializable request) {
            reportedStatus.add(((ProcessorReportTaskStatusReq) request).getStatus());
        }

        @Override
        public <T> CompletionStage<T> ask(URL url, PowerSerializable request, Class<T> clz) {
            reportedStatus.add(((ProcessorReportTaskStatusReq) request).getStatus());
            return CompletableFuture.completedFuture(clz.cast(AskResponse.succeed(null)));
        }
    }
}

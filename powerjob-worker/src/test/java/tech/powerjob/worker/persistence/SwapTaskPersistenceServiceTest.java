package tech.powerjob.worker.persistence;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tech.powerjob.common.PowerJobDKey;
import tech.powerjob.common.enums.ExecuteType;
import tech.powerjob.common.exception.PowerJobException;
import tech.powerjob.common.utils.CommonUtils;
import tech.powerjob.worker.common.constants.StoreStrategy;
import tech.powerjob.worker.common.constants.TaskConstant;
import tech.powerjob.worker.common.constants.TaskStatus;
import tech.powerjob.worker.core.processor.TaskResult;
import tech.powerjob.worker.persistence.fs.FsService;
import tech.powerjob.worker.persistence.fs.impl.ExternalTaskFileSystemPersistenceService;
import tech.powerjob.worker.pojo.model.InstanceInfo;

import java.io.IOException;
import java.lang.reflect.Field;
import java.time.Duration;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.*;
import static tech.powerjob.worker.persistence.InterceptedDatabase.tasks;

/**
 * If there are too many sub tasks, some of them are kept in files. A thread moves them between the files and the database, and none may get lost on the way.
 *
 * @author Echo009
 * @since 2026/12/27
 */
class SwapTaskPersistenceServiceTest {

    private static final long INSTANCE_ID = 1227L;
    /**
     * This is checked before each batch of 50 is saved, so there can be 250.
     */
    private static final int MAX_TASKS_IN_DATABASE = 200;
    private static final TaskDO ROOT_TASK = task("0", TaskConstant.ROOT_TASK_NAME);

    private InterceptedDatabase database;
    private SwapTaskPersistenceService service;

    @BeforeEach
    void setUp() throws Exception {
        System.setProperty(PowerJobDKey.WORKER_RUNTIME_SWAP_MAX_ACTIVE_TASK_NUM, String.valueOf(MAX_TASKS_IN_DATABASE));
        database = new InterceptedDatabase(StoreStrategy.MEMORY);
        service = newService(20);
    }

    @AfterEach
    void tearDown() {
        service.deleteAllTasks(INSTANCE_ID);
        System.clearProperty(PowerJobDKey.WORKER_RUNTIME_SWAP_MAX_ACTIVE_TASK_NUM);
        System.clearProperty(PowerJobDKey.WORKER_RUNTIME_SWAP_TASK_SCHEDULE_INTERVAL_MS);
    }

    @Test
    void retriedReduceReceivesAllResultsAgain() {
        map(0, 500);
        executeAll();

        assertResultsAreComplete(500);
        assertResultsAreComplete(500);
    }

    @Test
    void resultsStayInTheDatabaseWhileTheDiskIsFull() throws Exception {
        map(0, 500);
        FullDisk disk = fillDisk();

        // The others are still in the file, because there is no room for them in the database.
        assertEquals(250, executeSavedTasks());
        await(() -> disk.failedWrites.get() >= 2);
        assertResultsAreComplete(250);

        disk.full = false;
        executeAll();
        assertResultsAreComplete(500);
    }

    @Test
    void subTasksAreNotLostIfTheDatabaseRefusesThem() {
        map(0, 500);
        database.writable = false;

        executeSavedTasks();
        await(() -> database.refusedSaves.get() >= 2);
        assertEquals(500, countAll());

        database.writable = true;
        executeAll();
        assertResultsAreComplete(500);
    }

    /**
     * If the sub tasks of a retried task can't be deleted, it submits the same ones once more, but not necessarily in the same batches.
     */
    @Test
    void newSubTasksAreSavedEvenIfOthersOfTheirBatchExist() {
        map(0, 250);
        tasks(INSTANCE_ID, 200).forEach(this::finish);

        map(225, 325);
        await(() -> database.countTasks(INSTANCE_ID, TaskStatus.WAITING_DISPATCH) == count(TaskStatus.WAITING_DISPATCH));

        executeAll();
        assertResultsAreComplete(325);
    }

    /**
     * Otherwise the task would end without executing them.
     */
    @Test
    void subTasksAreCountedWhileTheyAreBeingMoved() {
        service = newService(300);
        map(0, 300);
        executeSavedTasks();

        // Without the lock, the last 50 would be saved now: after the database has been queried, but before the ones in the file are added.
        database.afterCounting.set(() -> waitFor(() -> database.countTasks(INSTANCE_ID, TaskStatus.WAITING_DISPATCH) == 50, 600));

        assertEquals(50, count(TaskStatus.WAITING_DISPATCH));
    }

    @Test
    void subTasksAreCountedWhileTheFirstOnesAreWrittenToTheFile() {
        service = newService(300);
        map(0, 250);
        executeSavedTasks();

        database.whileCounting.set(() -> map(250, 300));

        assertEquals(50, count(TaskStatus.WAITING_DISPATCH));
    }

    @Test
    void reduceReceivesResultsOnlyOnceWhileTheyAreBeingMoved() {
        service = newService(300);
        map(0, 450);
        executeAll();

        database.afterLoadingResults.set(() -> waitFor(() -> database.countTasks(INSTANCE_ID) < 200, 600));

        assertResultsAreComplete(450);
    }

    /**
     * They are written to the file again in every round.
     */
    @Test
    void reduceReceivesResultsOnlyOnceIfTheyCannotBeDeletedFromTheDatabase() {
        map(0, 300);
        database.deletable = false;
        executeSavedTasks();
        await(() -> database.refusedDeletions.get() >= 2);

        database.deletable = true;
        executeAll();

        assertResultsAreComplete(300);
    }

    /**
     * The status is reported in time, no matter how many batches are left.
     */
    @Test
    void trackerWaitsForOneBatchAtMost() {
        map(0, 250);
        tasks(INSTANCE_ID, 250).forEach(this::finish);
        CompletableFuture<Long> before = new CompletableFuture<>();
        CompletableFuture<Long> after = new CompletableFuture<>();
        database.whileQuerying.set(() -> {
            Thread tracker = new Thread(this::countAll);
            tracker.start();
            waitFor(() -> tracker.getState() == Thread.State.WAITING, 5000);
            before.complete(database.countTasks(INSTANCE_ID));
            database.afterCounting.set(() -> after.complete(database.countTasks(INSTANCE_ID)));
        });

        // From now on, tasks are moved.
        map(250, 300);

        await(after::isDone);
        assertEquals(100, before.join() - after.join());
    }

    /**
     * This may take long if there are millions of results. If the status wasn't reported meanwhile, the server would take the worker for dead.
     */
    @Test
    void subTasksCanBeCountedWhileResultsAreBeingLoaded() {
        map(0, 300);
        executeAll();
        CompletableFuture<Long> counted = new CompletableFuture<>();
        AtomicBoolean blocked = new AtomicBoolean();
        database.afterLoadingResults.set(() -> {
            new Thread(() -> counted.complete(count(TaskStatus.WORKER_PROCESS_SUCCESS))).start();
            blocked.set(!waitFor(counted::isDone, 5000));
        });

        assertResultsAreComplete(300);

        assertFalse(blocked.get());
        assertEquals(300, counted.join());
    }

    @Test
    void nothingIsLeftIfTheInstanceIsStoppedWhileSubTasksAreBeingMoved() {
        map(0, 300);
        CompletableFuture<Void> stopped = new CompletableFuture<>();
        database.whileSaving.set(() -> {
            new Thread(() -> {
                service.deleteAllTasks(INSTANCE_ID);
                stopped.complete(null);
            }).start();
            waitFor(stopped::isDone, 600);
        });

        executeSavedTasks();

        await(stopped::isDone);
        awaitExit();
        assertEquals(0, database.countTasks(INSTANCE_ID));
    }

    @Test
    void nothingIsSavedAfterTheInstanceIsStopped() {
        service = newService(300);
        map(0, 300);
        database.writable = false;
        executeSavedTasks();
        await(() -> database.refusedSaves.get() > 0);

        service.deleteAllTasks(INSTANCE_ID);
        database.writable = true;

        awaitExit();
        assertEquals(0, database.countTasks(INSTANCE_ID));
    }

    /**
     * A retry has the same instance ID.
     */
    @Test
    void subTasksOfARetryAreNotMovedByTheStoppedInstance() {
        service = newService(300);
        map(0, 300);
        service.deleteAllTasks(INSTANCE_ID);

        service = newService(300);
        map(0, 250);
        executeSavedTasks();
        awaitExit();

        assertResultsAreComplete(250);
    }

    /**
     * Successful tasks are moved first, and here the last task is the only one. If the tracker did not find it, it would create another one, and reduce would be executed again.
     */
    @Test
    void lastTaskStaysInTheDatabase() {
        map(0, 200);
        tasks(INSTANCE_ID, 200).forEach(task -> finish(task, TaskStatus.WORKER_PROCESS_FAILED));

        TaskDO lastTask = tasks(INSTANCE_ID, 1).get(0);
        lastTask.setTaskId("9999");
        lastTask.setTaskName(TaskConstant.LAST_TASK_NAME);
        assertTrue(service.batchSave(Collections.singletonList(lastTask)));
        finish(lastTask);

        // From now on, tasks are moved. These ones are saved after others have made room for them.
        map(200, 250);
        await(() -> database.countTasks(INSTANCE_ID, TaskStatus.WAITING_DISPATCH) == 50);

        assertTrue(service.getLastTask(INSTANCE_ID, INSTANCE_ID).isPresent());
    }

    @Test
    void deletedSubTasksAreNeitherExecutedNorReduced() {
        map(0, 500);
        List<TaskDO> executed = tasks(INSTANCE_ID, 250);
        executed.subList(0, 100).forEach(this::finish);
        executed.subList(100, 250).forEach(task -> finish(task, TaskStatus.WORKER_PROCESS_FAILED));
        // Results of both kinds are in the file, and 250 sub tasks are still waiting in the other one.
        await(() -> database.countTasks(INSTANCE_ID, TaskStatus.WORKER_PROCESS_SUCCESS) == 0 && count(TaskStatus.WORKER_PROCESS_FAILED) > database.countTasks(INSTANCE_ID, TaskStatus.WORKER_PROCESS_FAILED));

        service.deleteSubTasks(ROOT_TASK, Collections.emptySet(), System.currentTimeMillis());

        assertEquals(0, countAll());
        mapAgain(500);
        executeAll();
        assertOnlyNewResults(500);
    }

    @Test
    void subTasksWhichCouldNotBeMovedYetAreDeletedAsWell() {
        map(0, 500);
        database.writable = false;
        executeSavedTasks();
        // They have already been read from the file.
        await(() -> database.refusedSaves.get() >= 2);

        service.deleteSubTasks(ROOT_TASK, Collections.emptySet(), System.currentTimeMillis());
        database.writable = true;

        mapAgain(500);
        executeAll();
        assertOnlyNewResults(500);
    }

    /**
     * Otherwise a batch which has just been read from the file would be saved after the others have been deleted.
     */
    @Test
    void subTasksAreNotDeletedWhileOthersAreBeingMoved() {
        CompletableFuture<Integer> deleted = new CompletableFuture<>();
        AtomicBoolean waited = new AtomicBoolean();
        map(0, 300);
        database.whileSaving.set(() -> {
            CompletableFuture.runAsync(() -> deleted.complete(service.deleteSubTasks(ROOT_TASK, Collections.emptySet(), System.currentTimeMillis())));
            waited.set(!waitFor(deleted::isDone, 300));
        });

        executeSavedTasks();

        await(deleted::isDone);
        assertTrue(waited.get());
        assertEquals(0, countAll());
    }

    /**
     * Otherwise they would still be dispatched, or their parent task would be executed again while they are running.
     */
    @Test
    void deletingSubTasksFailsIfTheDatabaseIsBroken() throws Exception {
        map(0, 50);
        assertTrue(service.hasSubTasks(ROOT_TASK));

        database.breakDown();

        assertThrows(PowerJobException.class, () -> service.deleteSubTasks(ROOT_TASK, Collections.emptySet(), System.currentTimeMillis()));
        assertThrows(PowerJobException.class, () -> service.hasSubTasks(ROOT_TASK));
    }

    /**
     * If the parent task isn't the root task, the files can't be emptied. Sub tasks which have ended can already be there, if there are suddenly too many.
     */
    @Test
    void resultsOfDeletedSubTasksAreNotReduced() {
        map(0, 300);
        executeAll();
        await(() -> count(TaskStatus.WORKER_PROCESS_SUCCESS) > database.countTasks(INSTANCE_ID));

        service.deleteSubTasks(task("0", "SUB_TASK"), Collections.emptySet(), System.currentTimeMillis());

        assertEquals(Collections.emptyList(), service.getAllTaskResult(INSTANCE_ID, INSTANCE_ID));
    }

    /**
     * A running sub task may be waiting for them, and some could be in the file.
     */
    @Test
    void filesAreNotEmptiedWhileSubTasksOfRunningOnesAreNeeded() {
        map(0, 300);

        service.deleteSubTasks(ROOT_TASK, Collections.singleton("0.1"), System.currentTimeMillis());

        assertEquals(50, countAll());
    }

    @Test
    void deletedSubTasksMakeRoomInTheDatabase() {
        map(0, 250);
        // Some may have been created in this millisecond.
        service.deleteSubTasks(ROOT_TASK, Collections.emptySet(), System.currentTimeMillis() + 1);

        mapAgain(250);

        assertEquals(250, database.countTasks(INSTANCE_ID));
    }

    /**
     * The files contain sub tasks of all parents.
     */
    @Test
    void onlySubTasksOfTheRootTaskCanBeDeletedFromTheFiles() {
        TaskDO subTask = task("0.1", "SUB_TASK");
        assertTrue(service.canDeleteSubTasks(subTask));

        map(0, 300);

        assertFalse(service.canDeleteSubTasks(subTask));
        assertFalse(service.canDeleteSubTasks(task("9999", TaskConstant.LAST_TASK_NAME)), "reduce needs the results which are in the files");
        assertTrue(service.canDeleteSubTasks(ROOT_TASK));
    }

    @Test
    void subTasksInFilesAreCountedIfTheDatabaseIsEmpty() {
        System.setProperty(PowerJobDKey.WORKER_RUNTIME_SWAP_MAX_ACTIVE_TASK_NUM, "1");
        service = newService(20);
        map(0, 250);
        executeAll();

        await(() -> database.countTasks(INSTANCE_ID) == 0);
        assertEquals(250, count(TaskStatus.WORKER_PROCESS_SUCCESS));
    }

    /**
     * @param scheduleInterval 300 ms are enough to do something before the first sub tasks are moved
     */
    private SwapTaskPersistenceService newService(long scheduleInterval) {
        System.setProperty(PowerJobDKey.WORKER_RUNTIME_SWAP_TASK_SCHEDULE_INTERVAL_MS, String.valueOf(scheduleInterval));
        InstanceInfo instanceInfo = new InstanceInfo();
        instanceInfo.setInstanceId(INSTANCE_ID);
        instanceInfo.setExecuteType(ExecuteType.MAP_REDUCE.name());
        return new SwapTaskPersistenceService(instanceInfo, database);
    }

    /**
     * The root task submits its sub tasks in batches.
     */
    private void map(int from, int to) {
        saveInBatches(tasks(INSTANCE_ID, to).subList(from, to));
    }

    /**
     * The retried root task has a new ID, and submits all of them once more.
     */
    private void mapAgain(int count) {
        List<TaskDO> tasks = tasks(INSTANCE_ID, count);
        tasks.forEach(task -> task.setTaskId(task.getTaskId().replace("0.", "0-r1.")));
        saveInBatches(tasks);
    }

    private void saveInBatches(List<TaskDO> tasks) {
        for (int i = 0; i < tasks.size(); i += 50) {
            assertTrue(service.batchSave(tasks.subList(i, i + 50)));
        }
    }

    private static TaskDO task(String taskId, String taskName) {
        TaskDO task = new TaskDO();
        task.setInstanceId(INSTANCE_ID);
        task.setTaskId(taskId);
        task.setTaskName(taskName);
        return task;
    }

    private void executeAll() {
        await(() -> {
            executeSavedTasks();
            return count(TaskStatus.WAITING_DISPATCH) == 0;
        });
    }

    /**
     * The tracker dispatches the sub tasks which are in the database, and the processors report their results.
     */
    private int executeSavedTasks() {
        List<TaskDO> tasks = service.getTaskByStatus(INSTANCE_ID, TaskStatus.WAITING_DISPATCH, 1000);
        tasks.forEach(this::finish);
        return tasks.size();
    }

    private void finish(TaskDO task) {
        finish(task, TaskStatus.WORKER_PROCESS_SUCCESS);
    }

    private void finish(TaskDO task, TaskStatus status) {
        service.updateTaskStatus(INSTANCE_ID, task.getTaskId(), status.getValue(), System.currentTimeMillis(), "result of " + task.getTaskId());
    }

    private long count(TaskStatus status) {
        return service.getTaskStatusStatistics(INSTANCE_ID, INSTANCE_ID).getOrDefault(status, 0L);
    }

    private long countAll() {
        return service.getTaskStatusStatistics(INSTANCE_ID, INSTANCE_ID).values().stream().mapToLong(Long::longValue).sum();
    }

    private void assertResultsAreComplete(int count) {
        List<TaskResult> results = service.getAllTaskResult(INSTANCE_ID, INSTANCE_ID);
        assertEquals(count, results.size());
        assertEquals(count, results.stream().map(TaskResult::getTaskId).distinct().count());
        assertTrue(results.stream().allMatch(e -> e.isSuccess() && ("result of " + e.getTaskId()).equals(e.getResult())));
    }

    /**
     * All sub tasks have been executed, and those which were deleted before are neither reduced nor counted.
     */
    private void assertOnlyNewResults(int count) {
        assertResultsAreComplete(count);
        assertTrue(service.getAllTaskResult(INSTANCE_ID, INSTANCE_ID).stream().allMatch(e -> e.getTaskId().startsWith("0-r1.")));
        assertEquals(count, countAll());
        assertEquals(count, count(TaskStatus.WORKER_PROCESS_SUCCESS));
    }

    /**
     * From now on, results can't be written to the file.
     */
    private FullDisk fillDisk() throws Exception {
        Object files = field(SwapTaskPersistenceService.class, "externalTaskPersistenceService").get(service);
        Field file = field(ExternalTaskFileSystemPersistenceService.class, "resultFsService");
        FullDisk disk = new FullDisk((FsService) file.get(files));
        file.set(files, disk);
        return disk;
    }

    private static Field field(Class<?> owner, String name) throws Exception {
        Field field = owner.getDeclaredField(name);
        field.setAccessible(true);
        return field;
    }

    /**
     * The thread which moves the sub tasks exits after the instance has ended.
     */
    private static void awaitExit() {
        await(() -> Thread.getAllStackTraces().keySet().stream().noneMatch(e -> e.getName().equals("PJ-YuGong-" + INSTANCE_ID)));
    }

    /**
     * Gives another thread the chance to interfere.
     */
    private static boolean waitFor(BooleanSupplier condition, long maxMillis) {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(maxMillis);
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() > deadline) {
                return false;
            }
            CommonUtils.easySleep(5);
        }
        return true;
    }

    private static void await(BooleanSupplier condition) {
        assertTimeoutPreemptively(Duration.ofSeconds(10), () -> {
            while (!condition.getAsBoolean()) {
                Thread.sleep(5);
            }
        });
    }

    private static class FullDisk implements FsService {

        private final FsService file;
        private final AtomicInteger failedWrites = new AtomicInteger();
        private volatile boolean full = true;

        private FullDisk(FsService file) {
            this.file = file;
        }

        @Override
        public void writeLine(String content) throws IOException {
            if (full) {
                failedWrites.incrementAndGet();
                throw new IOException("No space left on device");
            }
            file.writeLine(content);
        }

        @Override
        public String readLine() throws IOException {
            return file.readLine();
        }

        @Override
        public void readAllLines(Consumer<String> consumer) throws IOException {
            file.readAllLines(consumer);
        }

        @Override
        public void close() throws IOException {
            file.close();
        }
    }
}

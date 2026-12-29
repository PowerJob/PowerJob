package tech.powerjob.worker.persistence;

import tech.powerjob.common.RemoteConstant;
import tech.powerjob.common.exception.PowerJobException;
import tech.powerjob.worker.common.constants.StoreStrategy;
import tech.powerjob.worker.common.constants.TaskStatus;
import tech.powerjob.worker.core.processor.TaskResult;
import tech.powerjob.worker.persistence.db.ConnectionFactory;
import tech.powerjob.worker.persistence.db.TaskDAOImpl;

import java.lang.reflect.Field;
import java.sql.Connection;
import java.sql.Statement;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

/**
 * A real database which lets a test act while a thread is using it. Every action is executed only once.
 *
 * @author Echo009
 * @since 2026/12/27
 */
public class InterceptedDatabase extends DbTaskPersistenceService {

    public final AtomicReference<Runnable> whileQuerying = new AtomicReference<>();
    public final AtomicReference<Runnable> whileQueryingByCondition = new AtomicReference<>();
    public final AtomicReference<Runnable> whileCounting = new AtomicReference<>();
    public final AtomicReference<Runnable> afterCounting = new AtomicReference<>();
    public final AtomicReference<Runnable> whileSaving = new AtomicReference<>();
    public final AtomicReference<Runnable> whileUpdating = new AtomicReference<>();
    public final AtomicReference<Runnable> whileChangingTaskId = new AtomicReference<>();
    public final AtomicReference<Runnable> whileDeletingSubTasks = new AtomicReference<>();
    public final AtomicReference<Runnable> whileDeleting = new AtomicReference<>();
    public final AtomicReference<Runnable> whileDeletingSubInstance = new AtomicReference<>();
    public final AtomicReference<Runnable> whileDeletingByIds = new AtomicReference<>();
    public final AtomicReference<Runnable> whileLoadingResults = new AtomicReference<>();
    public final AtomicReference<Runnable> afterLoadingResults = new AtomicReference<>();
    public volatile boolean writable = true;
    public final AtomicInteger refusedSaves = new AtomicInteger();
    public volatile boolean rootTaskReadable = true;
    public volatile boolean deletable = true;
    public final AtomicInteger refusedDeletions = new AtomicInteger();

    public InterceptedDatabase(StoreStrategy strategy) throws Exception {
        super(strategy);
        init();
    }

    public static List<TaskDO> tasks(long instanceId, int count) {
        return IntStream.range(0, count).mapToObj(i -> {
            TaskDO task = new TaskDO();
            task.setInstanceId(instanceId);
            task.setSubInstanceId(instanceId);
            task.setTaskId("0." + i);
            task.setTaskName("SUB_TASK");
            task.setTaskContent(new byte[2048]);
            task.setAddress(RemoteConstant.EMPTY_ADDRESS);
            task.setStatus(TaskStatus.WAITING_DISPATCH.getValue());
            task.setFailedCnt(0);
            task.setCreatedTime(System.currentTimeMillis());
            task.setLastModifiedTime(System.currentTimeMillis());
            task.setLastReportTime(-1L);
            return task;
        }).collect(Collectors.toList());
    }

    /**
     * Counts the tasks of all sub instances.
     */
    public long countTasks(long instanceId) {
        return getTaskStatusStatistics(instanceId, null).values().stream().mapToLong(Long::longValue).sum();
    }

    public long countTasks(long instanceId, TaskStatus status) {
        return getTaskStatusStatistics(instanceId, null).getOrDefault(status, 0L);
    }

    /**
     * Every query has to read the file, as if there were far more tasks than memory.
     */
    public void disableCache() throws Exception {
        execute("CHECKPOINT SYNC");
        execute("SET CACHE_SIZE 0");
    }

    /**
     * As if all tasks had been dispatched long ago.
     */
    public void ageTasks() throws Exception {
        execute("UPDATE task_info SET last_modified_time = 0");
    }

    /**
     * No query succeeds any more. The same happens if the disk is full, because H2 closes the database then.
     */
    public void breakDown() throws Exception {
        execute("DROP TABLE task_info");
    }

    private void execute(String sql) throws Exception {
        ConnectionFactory connectionFactory = (ConnectionFactory) read(TaskDAOImpl.class, "connectionFactory", read(DbTaskPersistenceService.class, "taskDAO", this));
        try (Connection connection = connectionFactory.getConnection(); Statement statement = connection.createStatement()) {
            statement.execute(sql);
        }
    }

    private static Object read(Class<?> owner, String name, Object target) throws Exception {
        Field field = owner.getDeclaredField(name);
        field.setAccessible(true);
        return field.get(target);
    }

    @Override
    public boolean batchSave(List<TaskDO> tasks) {
        runOnce(whileSaving);
        if (!writable) {
            refusedSaves.incrementAndGet();
            return false;
        }
        return super.batchSave(tasks);
    }

    @Override
    public boolean deleteAllTasks(Long instanceId) {
        runOnce(whileDeleting);
        return super.deleteAllTasks(instanceId);
    }

    @Override
    public boolean deleteAllSubInstanceTasks(Long instanceId, Long subInstanceId) {
        runOnce(whileDeletingSubInstance);
        return super.deleteAllSubInstanceTasks(instanceId, subInstanceId);
    }

    @Override
    public boolean deleteTasksByTaskIds(Long instanceId, Collection<String> taskIds) {
        runOnce(whileDeletingByIds);
        if (!deletable) {
            refusedDeletions.incrementAndGet();
            return false;
        }
        return super.deleteTasksByTaskIds(instanceId, taskIds);
    }

    @Override
    public boolean changeWaitingTaskId(Long instanceId, String taskId, String newTaskId) {
        runOnce(whileChangingTaskId);
        return super.changeWaitingTaskId(instanceId, taskId, newTaskId);
    }

    @Override
    public int deleteSubTasks(TaskDO parentTask, Collection<String> excludedParentTaskIds, long createdBefore) {
        if (!deletable) {
            throw new PowerJobException("delete sub tasks failed for instance: " + parentTask.getInstanceId());
        }
        runOnce(whileDeletingSubTasks);
        return super.deleteSubTasks(parentTask, excludedParentTaskIds, createdBefore);
    }

    @Override
    public Optional<TaskDO> getRootTask(Long instanceId, Long subInstanceId) {
        return rootTaskReadable ? super.getRootTask(instanceId, subInstanceId) : Optional.empty();
    }

    @Override
    public boolean updateTask(Long instanceId, String taskId, TaskDO updateEntity) {
        runOnce(whileUpdating);
        return super.updateTask(instanceId, taskId, updateEntity);
    }

    @Override
    public List<TaskDO> getTaskByStatus(Long instanceId, TaskStatus status, int limit) {
        runOnce(whileQuerying);
        return super.getTaskByStatus(instanceId, status, limit);
    }

    @Override
    public List<TaskDO> getTaskByQuery(Long instanceId, String customQuery) {
        runOnce(whileQueryingByCondition);
        return super.getTaskByQuery(instanceId, customQuery);
    }

    @Override
    public Map<TaskStatus, Long> getTaskStatusStatistics(Long instanceId, Long subInstanceId) {
        runOnce(whileCounting);
        Map<TaskStatus, Long> statistics = super.getTaskStatusStatistics(instanceId, subInstanceId);
        runOnce(afterCounting);
        return statistics;
    }

    @Override
    public List<TaskResult> getAllTaskResult(Long instanceId, Long subInstanceId) {
        runOnce(whileLoadingResults);
        List<TaskResult> results = super.getAllTaskResult(instanceId, subInstanceId);
        runOnce(afterLoadingResults);
        return results;
    }

    private static void runOnce(AtomicReference<Runnable> action) {
        Optional.ofNullable(action.getAndSet(null)).ifPresent(Runnable::run);
    }
}

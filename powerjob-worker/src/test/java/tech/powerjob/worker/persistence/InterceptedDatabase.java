package tech.powerjob.worker.persistence;

import tech.powerjob.common.RemoteConstant;
import tech.powerjob.worker.common.constants.StoreStrategy;
import tech.powerjob.worker.common.constants.TaskStatus;
import tech.powerjob.worker.core.processor.TaskResult;
import tech.powerjob.worker.persistence.db.ConnectionFactory;
import tech.powerjob.worker.persistence.db.TaskDAOImpl;

import java.lang.reflect.Field;
import java.sql.Connection;
import java.sql.Statement;
import java.util.List;
import java.util.Map;
import java.util.Optional;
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
    public final AtomicReference<Runnable> whileCounting = new AtomicReference<>();
    public final AtomicReference<Runnable> whileSaving = new AtomicReference<>();
    public final AtomicReference<Runnable> whileUpdating = new AtomicReference<>();
    public final AtomicReference<Runnable> whileLoadingResults = new AtomicReference<>();
    public volatile boolean writable = true;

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

    /**
     * Every query has to read the file, as if there were far more tasks than memory.
     */
    public void disableCache() throws Exception {
        ConnectionFactory connectionFactory = (ConnectionFactory) read(TaskDAOImpl.class, "connectionFactory", read(DbTaskPersistenceService.class, "taskDAO", this));
        try (Connection connection = connectionFactory.getConnection(); Statement statement = connection.createStatement()) {
            statement.execute("CHECKPOINT SYNC");
            statement.execute("SET CACHE_SIZE 0");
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
        return writable && super.batchSave(tasks);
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
    public Map<TaskStatus, Long> getTaskStatusStatistics(Long instanceId, Long subInstanceId) {
        runOnce(whileCounting);
        return super.getTaskStatusStatistics(instanceId, subInstanceId);
    }

    @Override
    public List<TaskResult> getAllTaskResult(Long instanceId, Long subInstanceId) {
        runOnce(whileLoadingResults);
        return super.getAllTaskResult(instanceId, subInstanceId);
    }

    private static void runOnce(AtomicReference<Runnable> action) {
        Optional.ofNullable(action.getAndSet(null)).ifPresent(Runnable::run);
    }
}

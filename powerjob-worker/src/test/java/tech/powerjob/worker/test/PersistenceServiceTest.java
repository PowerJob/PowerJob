package tech.powerjob.worker.test;

import com.google.common.collect.Lists;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tech.powerjob.common.RemoteConstant;
import tech.powerjob.worker.common.constants.StoreStrategy;
import tech.powerjob.worker.common.constants.TaskStatus;
import tech.powerjob.worker.persistence.DbTaskPersistenceService;
import tech.powerjob.worker.persistence.TaskDO;
import tech.powerjob.worker.persistence.TaskPersistenceService;

import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.*;

/**
 * H2 数据库持久化测试
 *
 * @author tjq
 * @since 2020/3/23
 */
public class PersistenceServiceTest {

    private static final TaskPersistenceService taskPersistenceService = new DbTaskPersistenceService(StoreStrategy.DISK);

    private static final String WORKER = "127.0.0.1:27777";
    private static final String OTHER_WORKER = "127.0.0.1:27778";

    private static final AtomicLong INSTANCE_ID = new AtomicLong(10086);

    /**
     * 每个用例使用自己的两个实例，otherInstanceId 的数据不能受影响
     */
    private long instanceId;
    private long otherInstanceId;

    @BeforeAll
    public static void initTable() throws Exception {
        taskPersistenceService.init();
    }

    @BeforeEach
    public void initData() {
        instanceId = INSTANCE_ID.incrementAndGet();
        otherInstanceId = INSTANCE_ID.incrementAndGet();
        for (long id : new long[]{instanceId, otherInstanceId}) {
            assertTrue(taskPersistenceService.batchSave(Lists.newArrayList(
                    buildTask(id, "received", WORKER, TaskStatus.WORKER_RECEIVED),
                    buildTask(id, "processing", WORKER, TaskStatus.WORKER_PROCESSING),
                    buildTask(id, "succeed", WORKER, TaskStatus.WORKER_PROCESS_SUCCESS),
                    buildTask(id, "failed", WORKER, TaskStatus.WORKER_PROCESS_FAILED),
                    buildTask(id, "other", OTHER_WORKER, TaskStatus.WORKER_RECEIVED))));
        }
    }

    @Test
    public void testBatchSave() {
        List<TaskDO> taskList = Lists.newLinkedList();
        for (int i = 0; i < 100; i++) {
            taskList.add(buildTask(instanceId, "0." + i, WORKER, TaskStatus.WAITING_DISPATCH));
        }
        assertTrue(taskPersistenceService.batchSave(taskList));
        assertEquals(100, taskPersistenceService.getTaskByStatus(instanceId, TaskStatus.WAITING_DISPATCH, 1000).size());
    }

    /**
     * 任意一个任务保存失败，整批都不能保存
     */
    @Test
    public void testBatchSaveWithDuplicateTask() {
        assertFalse(taskPersistenceService.batchSave(Lists.newArrayList(
                buildTask(instanceId, "new", WORKER, TaskStatus.WAITING_DISPATCH),
                buildTask(instanceId, "received", WORKER, TaskStatus.WAITING_DISPATCH))));
        assertFalse(taskPersistenceService.getTask(instanceId, "new").isPresent());
        assertStatus(instanceId, "received", TaskStatus.WORKER_RECEIVED, WORKER);
    }

    @Test
    public void testDeleteAllTasks() {
        assertTrue(taskPersistenceService.deleteAllTasks(instanceId));
        assertTrue(taskPersistenceService.getTaskStatusStatistics(instanceId, instanceId).isEmpty());
        assertOtherInstanceNotChanged();
    }

    @Test
    public void testUpdateLostTasks() {
        assertTrue(taskPersistenceService.updateLostTasks(instanceId, Collections.singletonList(WORKER), true));

        assertStatus(instanceId, "received", TaskStatus.WAITING_DISPATCH, RemoteConstant.EMPTY_ADDRESS);
        assertStatus(instanceId, "processing", TaskStatus.WAITING_DISPATCH, RemoteConstant.EMPTY_ADDRESS);
        assertFinishedAndOtherTasksNotChanged();
    }

    @Test
    public void testUpdateLostTasksWithoutRetry() {
        assertTrue(taskPersistenceService.updateLostTasks(instanceId, Collections.singletonList(WORKER), false));

        assertStatus(instanceId, "received", TaskStatus.WORKER_PROCESS_FAILED, WORKER);
        assertStatus(instanceId, "processing", TaskStatus.WORKER_PROCESS_FAILED, WORKER);
        assertFinishedAndOtherTasksNotChanged();
    }

    @Test
    public void testGetAllUnFinishedTaskByAddress() {
        List<String> taskIds = taskPersistenceService.getAllUnFinishedTaskByAddress(instanceId, WORKER).stream()
                .map(TaskDO::getTaskId).sorted().collect(Collectors.toList());
        assertEquals(Lists.newArrayList("processing", "received"), taskIds);
    }

    /**
     * 印地语等语言环境使用自己的数字，不能写进 SQL
     */
    @Test
    public void testQueryConditionsDoNotDependOnLocale() {
        Locale originalLocale = Locale.getDefault(Locale.Category.FORMAT);
        Locale.setDefault(Locale.Category.FORMAT, Locale.forLanguageTag("hi-IN-u-nu-deva"));
        try {
            testGetAllUnFinishedTaskByAddress();
            testUpdateLostTasks();
        } finally {
            Locale.setDefault(Locale.Category.FORMAT, originalLocale);
        }
    }

    private void assertFinishedAndOtherTasksNotChanged() {
        assertStatus(instanceId, "succeed", TaskStatus.WORKER_PROCESS_SUCCESS, WORKER);
        assertStatus(instanceId, "failed", TaskStatus.WORKER_PROCESS_FAILED, WORKER);
        assertStatus(instanceId, "other", TaskStatus.WORKER_RECEIVED, OTHER_WORKER);
        assertOtherInstanceNotChanged();
    }

    private void assertOtherInstanceNotChanged() {
        assertStatus(otherInstanceId, "received", TaskStatus.WORKER_RECEIVED, WORKER);
        assertStatus(otherInstanceId, "processing", TaskStatus.WORKER_PROCESSING, WORKER);
    }

    private static void assertStatus(long instanceId, String taskId, TaskStatus status, String address) {
        TaskDO task = taskPersistenceService.getTask(instanceId, taskId).orElseThrow(AssertionError::new);
        assertEquals(status, TaskStatus.of(task.getStatus()), taskId);
        assertEquals(address, task.getAddress(), taskId);
    }

    private static TaskDO buildTask(long instanceId, String taskId, String address, TaskStatus status) {
        TaskDO task = new TaskDO();
        task.setSubInstanceId(instanceId);
        task.setInstanceId(instanceId);
        task.setTaskId(taskId);
        task.setFailedCnt(0);
        task.setStatus(status.getValue());
        task.setTaskName("TEST_TASK");
        task.setAddress(address);
        task.setLastModifiedTime(System.currentTimeMillis());
        task.setCreatedTime(System.currentTimeMillis());
        task.setLastReportTime(System.currentTimeMillis());
        task.setResult("");
        return task;
    }

}

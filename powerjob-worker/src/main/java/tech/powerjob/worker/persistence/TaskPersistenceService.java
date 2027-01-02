package tech.powerjob.worker.persistence;


import tech.powerjob.worker.common.constants.TaskStatus;
import tech.powerjob.worker.core.processor.TaskResult;

import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * 任务持久化服务
 *
 * @author tjq
 * @since 2020/3/17
 */
public interface TaskPersistenceService {

    void init() throws Exception;

    boolean batchSave(List<TaskDO> tasks);

    boolean updateTask(Long instanceId, String taskId, TaskDO updateEntity);

    boolean updateTaskStatus(Long instanceId, String taskId, int status, long lastReportTime, String result);

    boolean updateLostTasks(Long instanceId, List<String> addressList, boolean retry);

    Optional<TaskDO> getLastTask(Long instanceId, Long subInstanceId);

    Optional<TaskDO> getRootTask(Long instanceId, Long subInstanceId);

    List<TaskDO> getAllUnFinishedTaskByAddress(Long instanceId, String address);

    List<TaskDO> getTaskByStatus(Long instanceId, TaskStatus status, int limit);

    List<TaskDO> getTaskByQuery(Long instanceId, String customQuery);

    Map<TaskStatus, Long> getTaskStatusStatistics(Long instanceId, Long subInstanceId);

    List<TaskResult> getAllTaskResult(Long instanceId, Long subInstanceId);

    Optional<TaskDO> getTask(Long instanceId, String taskId);

    boolean deleteAllTasks(Long instanceId);

    boolean deleteAllSubInstanceTasks(Long instanceId, Long subInstanceId);

    boolean deleteTasksByTaskIds(Long instanceId, Collection<String> taskId);

    /**
     * 修改任务 ID，仅当任务仍在等待派发时有效
     *
     * @return 是否已经修改
     */
    boolean changeWaitingTaskId(Long instanceId, String taskId, String newTaskId);

    /**
     * 是否可以单独删除某个任务提交的子任务
     */
    boolean canDeleteSubTasks(TaskDO parentTask);

    /**
     * 删除某个任务提交的子任务，包括子任务再提交的。正在执行的不会删除
     *
     * @param excludedParentTaskIds 这些任务提交的子任务不会删除
     * @param createdBefore          只删除在这之前创建的
     * @return 删除的数量
     */
    int deleteSubTasks(TaskDO parentTask, Collection<String> excludedParentTaskIds, long createdBefore);

    /**
     * 某个任务提交的子任务是否还在
     */
    boolean hasSubTasks(TaskDO parentTask);

    /**
     * 任务或者它们的结果是否已经丢失，无法再执行或者汇总。此时实例只能失败
     *
     * @return 丢失的数量和原因，没有丢失时为空
     */
    default Optional<String> getLossReason() {
        return Optional.empty();
    }
}

package tech.powerjob.worker.persistence.db;

import tech.powerjob.worker.core.processor.TaskResult;
import tech.powerjob.worker.persistence.TaskDO;

import java.sql.SQLException;
import java.util.Collection;
import java.util.List;
import java.util.Map;

/**
 * 任务持久化接口
 *
 * @author tjq
 * @since 2020/3/17
 */
public interface TaskDAO {

    /**
     * 初始化任务表
     */
    void initTable() throws Exception;

    /**
     * 插入任务数据
     */
    boolean save(TaskDO task) throws SQLException;
    boolean batchSave(Collection<TaskDO> tasks) throws SQLException;

    boolean simpleDelete(SimpleTaskQuery condition) throws SQLException;

    /**
     * 修改任务 ID，仅当任务仍在等待派发时有效
     *
     * @return 是否已经修改
     */
    boolean changeWaitingTaskId(Long instanceId, String taskId, String newTaskId) throws SQLException;

    /**
     * 删除某个任务提交的子任务，包括子任务再提交的。正在执行的不会删除
     *
     * @param excludedParentTaskIds 这些任务提交的子任务不会删除
     * @param createdBefore          只删除在这之前创建的
     * @return 删除的数量
     */
    int deleteSubTasks(Long instanceId, String parentTaskId, Collection<String> excludedParentTaskIds, long createdBefore) throws SQLException;

    List<TaskDO> simpleQuery(SimpleTaskQuery query) throws SQLException;

    List<Map<String, Object>> simpleQueryPlus(SimpleTaskQuery query) throws SQLException;

    boolean simpleUpdate(SimpleTaskQuery condition, TaskDO updateField) throws SQLException;

    /**
     * 查询所有子任务的执行结果 (为了性能特殊定制，主要是内存占用，如果使用 simpleQueryPlus，内存中需要同时存在3份数据 ？是同时存在3份数据吗)
     */
    List<TaskResult> getAllTaskResult(Long instanceId, Long subInstanceId) throws SQLException;

    /**
     * 更新任务状态（result可能出现千奇百怪的字符，比如 ' ，只能特殊定制SQL直接写入）
     */
    boolean updateTaskStatus(Long instanceId, String taskId, int status, long lastReportTime, String result) throws SQLException;

}

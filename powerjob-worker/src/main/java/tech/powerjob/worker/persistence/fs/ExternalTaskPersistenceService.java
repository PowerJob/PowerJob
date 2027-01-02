package tech.powerjob.worker.persistence.fs;


import tech.powerjob.worker.persistence.TaskDO;

import java.io.Closeable;
import java.io.IOException;
import java.util.List;
import java.util.function.Consumer;

/**
 * 外部任务持久化服务
 *
 * @author tjq
 * @since 2024/2/22
 */
public interface ExternalTaskPersistenceService extends Closeable {

    boolean persistPendingTask(List<TaskDO> tasks);

    /**
     * 读取下一批等待执行的任务。抛出异常后可以再次调用，仍然读取同一批
     *
     * @return 没有更多任务时为空
     * @throws com.fasterxml.jackson.core.JsonProcessingException 内容已经损坏，重试也无法恢复
     * @throws IOException                                        读取失败，重试后可能恢复
     */
    List<TaskDO> readPendingTask() throws IOException;

    boolean persistFinishedTask(List<TaskDO> tasks);

    /**
     * 从头读取所有已完成的任务，可以重复调用（reduce 重试时会再次读取）
     *
     * @throws com.fasterxml.jackson.core.JsonProcessingException 内容已经损坏，重试也无法恢复
     * @throws IOException                                        读取失败，重试后可能恢复
     */
    void readAllFinishedTask(Consumer<TaskDO> consumer) throws IOException;
}

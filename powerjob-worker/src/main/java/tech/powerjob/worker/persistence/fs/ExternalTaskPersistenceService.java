package tech.powerjob.worker.persistence.fs;


import tech.powerjob.worker.persistence.TaskDO;

import java.io.Closeable;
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

    List<TaskDO> readPendingTask();

    boolean persistFinishedTask(List<TaskDO> tasks);

    /**
     * 从头读取所有已完成的任务，可以重复调用（reduce 重试时会再次读取）
     */
    void readAllFinishedTask(Consumer<TaskDO> consumer);
}

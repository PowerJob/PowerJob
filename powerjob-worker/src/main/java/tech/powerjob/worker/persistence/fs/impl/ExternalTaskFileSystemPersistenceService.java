package tech.powerjob.worker.persistence.fs.impl;

import com.google.common.collect.Lists;
import lombok.SneakyThrows;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import tech.powerjob.common.serialize.JsonUtils;
import tech.powerjob.common.utils.CollectionUtils;
import tech.powerjob.common.utils.CommonUtils;
import tech.powerjob.worker.persistence.TaskDO;
import tech.powerjob.worker.persistence.fs.ExternalTaskPersistenceService;
import tech.powerjob.worker.persistence.fs.FsService;

import java.io.IOException;
import java.util.Collections;
import java.util.List;
import java.util.function.Consumer;

/**
 * 外部文件存储服务
 *
 * @author tjq
 * @since 2024/2/22
 */
@Slf4j
public class ExternalTaskFileSystemPersistenceService implements ExternalTaskPersistenceService {
    private final Long instanceId;

    private final FsService pendingFsService;

    private final FsService resultFsService;

    /**
     * 已经从文件读出，但还没有解析成功的内容。解析时可能因为内存不足等原因失败，需要保留到下次
     */
    private String unparsedPendingTasks;

    private static final String PENDING_FILE_NAME = "%d-pending";
    private static final String RESULT_FILE_NAME = "%d-result";

    public ExternalTaskFileSystemPersistenceService(Long instanceId, boolean needResult) {
        this.instanceId = instanceId;

        this.pendingFsService = new LocalDiskFsService(String.format(PENDING_FILE_NAME, instanceId));
        if (needResult) {
            this.resultFsService = new LocalDiskFsService(String.format(RESULT_FILE_NAME, instanceId));
        } else {
            this.resultFsService = new FsService() {
                @Override
                public void writeLine(String content) throws IOException {
                }

                @Override
                public String readLine() throws IOException {
                    return null;
                }

                @Override
                public void readAllLines(Consumer<String> consumer) {
                }

                @Override
                public void close() {
                }
            };
        }
    }

    @Override
    public boolean persistPendingTask(List<TaskDO> tasks) {
        if (CollectionUtils.isEmpty(tasks)) {
            return true;
        }
        try {
            String content = JsonUtils.toJSONString(tasks);
            pendingFsService.writeLine(content);
            return true;
        } catch (Exception e) {
            log.error("[ExternalTaskPersistenceService] [{}] persistPendingTask failed: {}", instanceId, tasks, e);
        }
        return false;
    }

    @Override
    public List<TaskDO> readPendingTask() throws IOException {
        if (unparsedPendingTasks == null) {
            unparsedPendingTasks = pendingFsService.readLine();
        }
        List<TaskDO> tasks = str2TaskDoList(unparsedPendingTasks);
        unparsedPendingTasks = null;
        return tasks;
    }

    @Override
    public boolean persistFinishedTask(List<TaskDO> tasks) {

        if (CollectionUtils.isEmpty(tasks)) {
            return true;
        }

        // 移除无用的参数列
        tasks.forEach(t -> t.setTaskContent(null));

        try {
            String content = JsonUtils.toJSONString(tasks);
            resultFsService.writeLine(content);
            return true;
        } catch (Exception e) {
            log.error("[ExternalTaskPersistenceService] [{}] persistFinishedTask failed: {}", instanceId, tasks, e);
        }
        return false;
    }

    @Override
    public void readAllFinishedTask(Consumer<TaskDO> consumer) throws IOException {
        resultFsService.readAllLines(finishedStr -> str2TaskDoList(finishedStr).forEach(consumer));
    }


    @SneakyThrows
    private static List<TaskDO> str2TaskDoList(String finishedStr) {
        if (StringUtils.isEmpty(finishedStr)) {
            return Collections.emptyList();
        }
        TaskDO[] taskDOS = JsonUtils.parseObject(finishedStr, TaskDO[].class);
        if (taskDOS != null) {
            return Lists.newArrayList(taskDOS);
        }
        return Collections.emptyList();
    }

    @Override
    public void close()  {
        CommonUtils.executeIgnoreException(() -> {
            if (pendingFsService != null) {
                pendingFsService.close();
            }
        });

        CommonUtils.executeIgnoreException(() -> {
            if (resultFsService != null) {
                resultFsService.close();
            }
        });
    }
}

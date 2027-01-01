package tech.powerjob.worker.core.tracker.task.heavy;

import com.google.common.collect.Maps;
import com.google.common.collect.Sets;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import tech.powerjob.common.utils.CommonUtils;
import tech.powerjob.worker.common.constants.TaskStatus;
import tech.powerjob.worker.persistence.TaskDO;
import tech.powerjob.worker.persistence.TaskPersistenceService;

import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Predicate;
import java.util.stream.Collectors;

/**
 * 管理提交过子任务的任务。它们重新执行时（失败后重试，或者所在的 worker 失联），之前提交的子任务全部作废，然后从头提交 GitHub#1233
 * 重新执行的任务会换一个新的 ID，因此能与之前的执行区分开。之前的执行可能还没有停止，比如失联的 worker 恢复后，会继续提交子任务，或者上报执行成功
 * 广播任务不需要作废子任务。启用 SWAP 后，除了根任务，其他任务的子任务无法作废，重新执行时 ID 不变
 *
 * @author Echo009
 * @since 2026/12/28
 */
@Slf4j
@RequiredArgsConstructor
class ParentTaskHolder {

    private final Long instanceId;
    private final TaskPersistenceService taskPersistenceService;

    /**
     * 提交过子任务的任务，重新执行之前需要先作废这些子任务
     */
    private final Set<String> parentTaskIds = Sets.newConcurrentHashSet();
    /**
     * 重新执行的任务原来的 ID
     */
    private final Set<String> abandonedTaskIds = Sets.newConcurrentHashSet();
    /**
     * 将要重新执行的任务的新 ID -> 原来的任务。原来的子任务还没有全部结束，因此暂时不能派发
     */
    private final Map<String, TaskDO> newTaskId2AbandonedTask = Maps.newConcurrentMap();

    /**
     * 用于生成新的 ID，所有任务共用
     */
    private final AtomicInteger restartTimes = new AtomicInteger();

    /**
     * 登记提交子任务的任务
     */
    void register(String subTaskId) {
        int index = subTaskId.lastIndexOf('.');
        // 最终任务不是由其他任务提交的
        if (index > 0) {
            parentTaskIds.add(subTaskId.substring(0, index));
        }
    }

    /**
     * 提交它的任务是否已经重新执行。这样的子任务已经作废，不能再写入
     */
    boolean belongsToAbandonedTask(String subTaskId) {
        if (abandonedTaskIds.isEmpty()) {
            return false;
        }
        int parentIndex = subTaskId.lastIndexOf('.');
        for (int index = parentIndex; index > 0; index = subTaskId.lastIndexOf('.', index - 1)) {
            String ancestorTaskId = subTaskId.substring(0, index);
            // 上级任务重新执行之前，会等正在执行的子任务结束。在这期间，它们仍然可以提交自己的子任务
            if (abandonedTaskIds.contains(ancestorTaskId) && (index == parentIndex || !isWaitingForSubTasks(ancestorTaskId))) {
                return true;
            }
        }
        return false;
    }

    private boolean isWaitingForSubTasks(String abandonedTaskId) {
        return newTaskId2AbandonedTask.values().stream().anyMatch(task -> task.getTaskId().equals(abandonedTaskId));
    }

    /**
     * 任务已经结束，不会再重新执行
     */
    void remove(String taskId) {
        parentTaskIds.remove(taskId);
    }

    /**
     * 秒级任务的一轮执行已经结束，其中的任务不会再重新执行
     */
    void removeAll(long subInstanceId) {
        Predicate<String> inSubInstance = taskId -> taskId.matches(subInstanceId + "([.-].*)?");
        parentTaskIds.removeIf(inSubInstance);
        abandonedTaskIds.removeIf(inSubInstance);
        newTaskId2AbandonedTask.keySet().removeIf(inSubInstance);
    }

    /**
     * 提交过子任务的任务又在等待派发，说明将要重新执行，作废它之前提交的子任务
     */
    void discardSubTasks() {
        if (!parentTaskIds.isEmpty()) {
            String condition = String.format(Locale.ROOT, "status = %d and task_id in %s", TaskStatus.WAITING_DISPATCH.getValue(), CommonUtils.getInStringCondition(parentTaskIds));
            taskPersistenceService.getTaskByQuery(instanceId, condition).forEach(this::abandon);
        }
        newTaskId2AbandonedTask.forEach((newTaskId, task) -> {
            // 在查排除名单之前取。正在执行的任务可能随时提交子任务，它可能在等待这些子任务：在这之后才创建的留给下一轮处理，届时父任务的状态已经确定。
            // 登记先于创建，因此在这之前创建并登记的，一定会被查到；在这之后创建的，一定晚于它
            long createdBefore = System.currentTimeMillis();
            List<String> runningParentTaskIds = getRunningParentTaskIds(task);
            taskPersistenceService.deleteSubTasks(task, runningParentTaskIds, createdBefore);
            // 正在执行的无法撤回，等它们结束后再派发，否则同一份数据可能同时被处理两次
            if (!taskPersistenceService.hasSubTasks(task)) {
                newTaskId2AbandonedTask.remove(newTaskId);
                log.warn("[TaskTracker-{}] task(taskId={}) will be executed again as {}, all sub tasks which it has submitted are discarded.", instanceId, task.getTaskId(), newTaskId);
            }
        });
    }

    /**
     * 任务提交的子任务中，正在执行、并且自己也提交过子任务的。它们可能在等待自己的子任务，删掉那些子任务，它们就永远结束不了
     */
    private List<String> getRunningParentTaskIds(TaskDO abandonedTask) {
        List<String> subParentTaskIds = parentTaskIds.stream().filter(taskId -> taskId.startsWith(abandonedTask.getTaskId() + ".")).collect(Collectors.toList());
        if (subParentTaskIds.isEmpty()) {
            return subParentTaskIds;
        }
        String condition = String.format(Locale.ROOT, "status in (%d, %d, %d) and task_id in %s", TaskStatus.DISPATCH_SUCCESS_WORKER_UNCHECK.getValue(), TaskStatus.WORKER_RECEIVED.getValue(), TaskStatus.WORKER_PROCESSING.getValue(), CommonUtils.getInStringCondition(subParentTaskIds));
        return taskPersistenceService.getTaskByQuery(instanceId, condition).stream().map(TaskDO::getTaskId).collect(Collectors.toList());
    }

    private void abandon(TaskDO task) {
        String taskId = task.getTaskId();
        if (!taskPersistenceService.canDeleteSubTasks(task)) {
            parentTaskIds.remove(taskId);
            log.warn("[TaskTracker-{}] task(taskId={}) will be executed again, but its sub tasks can't be discarded, because there are too many sub tasks.", instanceId, taskId);
            return;
        }
        String newTaskId = taskId.replaceFirst("-r\\d+$", "") + "-r" + restartTimes.incrementAndGet();
        // 必须先换 ID，再删除子任务。否则之前的执行如果在这期间上报成功，任务就结束了，不会重新提交已经删除的子任务
        if (taskPersistenceService.changeWaitingTaskId(instanceId, taskId, newTaskId)) {
            newTaskId2AbandonedTask.put(newTaskId, task);
            abandonedTaskIds.add(taskId);
            parentTaskIds.remove(taskId);
        }
    }

    /**
     * 将要重新执行，但之前提交的子任务还没有全部作废，暂时不能派发
     */
    boolean isPostponed(String taskId) {
        return newTaskId2AbandonedTask.containsKey(taskId) || parentTaskIds.contains(taskId);
    }

    /**
     * 正在等待之前的子任务结束，暂时不能派发的任务数量
     */
    int getPostponedNum() {
        return newTaskId2AbandonedTask.size();
    }
}

package tech.powerjob.worker.persistence;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.google.common.collect.Lists;
import com.google.common.collect.Sets;
import lombok.extern.slf4j.Slf4j;
import tech.powerjob.common.PowerJobDKey;
import tech.powerjob.common.SystemInstanceResult;
import tech.powerjob.common.enhance.SafeRunnable;
import tech.powerjob.common.enums.ExecuteType;
import tech.powerjob.common.exception.PowerJobException;
import tech.powerjob.common.utils.CollectionUtils;
import tech.powerjob.common.utils.CommonUtils;
import tech.powerjob.common.utils.MapUtils;
import tech.powerjob.worker.common.constants.TaskConstant;
import tech.powerjob.worker.common.constants.TaskStatus;
import tech.powerjob.worker.core.processor.TaskResult;
import tech.powerjob.worker.persistence.fs.ExternalTaskPersistenceService;
import tech.powerjob.worker.persistence.fs.impl.ExternalTaskFileSystemPersistenceService;
import tech.powerjob.worker.pojo.model.InstanceInfo;

import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.LongAdder;
import java.util.concurrent.locks.Lock;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.BooleanSupplier;
import java.util.stream.Collectors;

/**
 * SWAP：换入换出降低运行时开销
 *
 * @author tjq
 * @since 2024/2/23
 */
@Slf4j
public class SwapTaskPersistenceService implements TaskPersistenceService {

    private final Long instanceId;
    private final long maxActiveTaskNum;
    private final long scheduleRateMs;
    /**
     * 数据库记录数量，用于控制存哪里（有一定容忍度），以及判断统计查询是否失败。只能在写入成功后增加，偏大会导致实例被误判为失败
     */
    private final LongAdder dbRecordNum = new LongAdder();
    /**
     * 外部存储的任务数量，必须精确，否则会导致任务卡住
     */
    private final LongAdder externalPendingRecordNum = new LongAdder();
    private final LongAdder externalSucceedRecordNum = new LongAdder();
    private final LongAdder externalFailedRecordNum = new LongAdder();

    /**
     * 子任务已经作废的任务。有些结果在作废之前就移到了外部存储，汇总时需要排除
     */
    private final Set<String> discardedParentTaskIds = Sets.newConcurrentHashSet();

    private final boolean needResult;
    private final boolean canUseSwap;
    private final TaskPersistenceService dbTaskPersistenceService;

    private volatile boolean swapEnabled;
    private volatile boolean finished = false;
    private volatile ExternalTaskPersistenceService externalTaskPersistenceService;
    /**
     * 已经从文件读出，但还没有写入数据库的任务
     */
    private List<TaskDO> movingInTasks = Lists.newArrayList();

    /**
     * 搬运一批任务时，它们会短暂地同时在数据库和文件里。统计、销毁和删除子任务时不能看到这种中间状态，因此与搬运互斥
     * 搬运线程会连续搬运很多批，使用公平锁，其他线程最多等待一批
     */
    private final Lock moveLock = new ReentrantLock(true);

    /**
     * 从什么时候开始，一直无法从外部存储读出任务（读取失败，或者没有更多内容）。超过最大时间后视为丢失，让实例失败，而不是一直卡着
     */
    private long lastExternalPendingEmptyTime = -1;
    private static final long MAX_EXTERNAL_PENDING_WAIT_TIME = 600000;
    /**
     * 不为空时，外部存储中的任务或者结果已经丢失，实例只能失败
     */
    private volatile String lossReason;

    /**
     * 默认最大活跃任务数量
     */
    private static final long DEFAULT_RUNTIME_MAX_ACTIVE_TASK_NUM = 100000;

    /**
     * 默认工作频率
     */
    private static final long DEFAULT_SCHEDULE_TIME = 60000;

    public SwapTaskPersistenceService(InstanceInfo instanceInfo, TaskPersistenceService dbTaskPersistenceService) {
        this.instanceId = instanceInfo.getInstanceId();
        this.needResult = ExecuteType.MAP_REDUCE.name().equalsIgnoreCase(instanceInfo.getExecuteType());
        this.canUseSwap = ExecuteType.MAP.name().equalsIgnoreCase(instanceInfo.getExecuteType()) || ExecuteType.MAP_REDUCE.name().equalsIgnoreCase(instanceInfo.getExecuteType());
        this.dbTaskPersistenceService = dbTaskPersistenceService;
        this.maxActiveTaskNum = Long.parseLong(System.getProperty(PowerJobDKey.WORKER_RUNTIME_SWAP_MAX_ACTIVE_TASK_NUM, String.valueOf(DEFAULT_RUNTIME_MAX_ACTIVE_TASK_NUM)));
        this.scheduleRateMs = Long.parseLong(System.getProperty(PowerJobDKey.WORKER_RUNTIME_SWAP_TASK_SCHEDULE_INTERVAL_MS, String.valueOf(DEFAULT_SCHEDULE_TIME)));
        PersistenceServiceManager.register(this.instanceId, this);
        log.info("[SwapTaskPersistenceService-{}] initialized SwapTaskPersistenceService, canUseSwap: {}, needResult: {}, maxActiveTaskNum: {}, scheduleRateMs: {}", instanceId, canUseSwap, needResult, maxActiveTaskNum, scheduleRateMs);
    }

    @Override
    public void init() throws Exception {
    }

    @Override
    public boolean updateTask(Long instanceId, String taskId, TaskDO updateEntity) {
        return dbTaskPersistenceService.updateTask(instanceId, taskId, updateEntity);
    }

    @Override
    public boolean updateTaskStatus(Long instanceId, String taskId, int status, long lastReportTime, String result) {
        return dbTaskPersistenceService.updateTaskStatus(instanceId, taskId, status, lastReportTime, result);
    }

    @Override
    public boolean updateLostTasks(Long instanceId, List<String> addressList, boolean retry) {
        return dbTaskPersistenceService.updateLostTasks(instanceId, addressList, retry);
    }

    @Override
    public Optional<TaskDO> getLastTask(Long instanceId, Long subInstanceId) {
        return dbTaskPersistenceService.getLastTask(instanceId, subInstanceId);
    }

    @Override
    public List<TaskDO> getAllUnFinishedTaskByAddress(Long instanceId, String address) {
        return dbTaskPersistenceService.getAllUnFinishedTaskByAddress(instanceId, address);
    }

    @Override
    public List<TaskDO> getTaskByStatus(Long instanceId, TaskStatus status, int limit) {
        return dbTaskPersistenceService.getTaskByStatus(instanceId, status, limit);
    }

    @Override
    public List<TaskDO> getTaskByQuery(Long instanceId, String customQuery) {
        return dbTaskPersistenceService.getTaskByQuery(instanceId, customQuery);
    }

    @Override
    public Optional<TaskDO> getTask(Long instanceId, String taskId) {
        return dbTaskPersistenceService.getTask(instanceId, taskId);
    }

    @Override
    public boolean deleteAllSubInstanceTasks(Long instanceId, Long subInstanceId) {
        return dbTaskPersistenceService.deleteAllSubInstanceTasks(instanceId, subInstanceId);
    }

    @Override
    public boolean deleteTasksByTaskIds(Long instanceId, Collection<String> taskId) {
        return dbTaskPersistenceService.deleteTasksByTaskIds(instanceId, taskId);
    }

    @Override
    public Optional<TaskDO> getRootTask(Long instanceId, Long subInstanceId) {
        return dbTaskPersistenceService.getRootTask(instanceId, subInstanceId);
    }

    @Override
    public boolean changeWaitingTaskId(Long instanceId, String taskId, String newTaskId) {
        return dbTaskPersistenceService.changeWaitingTaskId(instanceId, taskId, newTaskId);
    }

    @Override
    public boolean hasSubTasks(TaskDO parentTask) {
        return dbTaskPersistenceService.hasSubTasks(parentTask);
    }

    /* 重写区 */

    @Override
    public boolean batchSave(List<TaskDO> tasks) {

        long dbNum = dbRecordNum.sum();

        if (canUseSwap && dbNum > maxActiveTaskNum) {

            // 上层保证启用 SWAP 的任务，batchSave 的都是等待调度的任务，不会参与真正的运行
            boolean persistPendingTaskRes;
            // 写入和计数之间不能清空外部存储，否则文件里没有任务，数量却不为 0，会被误认为丢失
            synchronized (this) {
                // 等待期间可能刚清空。这一批也已经作废，不能写入新的文件
                if (isSubmittedByDiscardedTask(tasks.get(0))) {
                    return false;
                }
                persistPendingTaskRes = getExternalTaskPersistenceService().persistPendingTask(tasks);

                // 仅成功情况累加（按严格模式累加），防止出现任务无法停止的问题。文件系统实际应该比较稳定，此处出错概率不高
                if (persistPendingTaskRes) {
                    externalPendingRecordNum.add(tasks.size());
                }
            }

            log.debug("[SwapTaskPersistenceService-{}] too many tasks at runtime(dbRecordNum: {}), SWAP enabled, persistence result: {}, externalPendingRecordNum: {}", instanceId, dbNum, persistPendingTaskRes, externalPendingRecordNum);
            return persistPendingTaskRes;
        } else {
            return persistTask2Db(tasks);
        }
    }

    @Override
    public boolean deleteAllTasks(Long instanceId) {
        // 重试的实例 ID 不变，结束后不能再搬运，否则会误伤重试的任务
        moveLock.lock();
        try {
            finished = true;
            CommonUtils.executeIgnoreException(() -> {
                if (swapEnabled) {
                    externalTaskPersistenceService.close();
                }
            });
        } finally {
            moveLock.unlock();
        }
        PersistenceServiceManager.unregister(instanceId);
        return dbTaskPersistenceService.deleteAllTasks(instanceId);
    }

    /**
     * 外部存储中混有各个任务提交的子任务，只能整个清空，因此启用 SWAP 后仅支持根任务
     */
    @Override
    public boolean canDeleteSubTasks(TaskDO parentTask) {
        return !swapEnabled || isRootTask(parentTask);
    }

    @Override
    public int deleteSubTasks(TaskDO parentTask, Collection<String> excludedParentTaskIds, long createdBefore) {
        discardedParentTaskIds.add(parentTask.getTaskId());
        moveLock.lock();
        try {
            // 只能整个清空，因此要等到没有需要保留的
            if (swapEnabled && isRootTask(parentTask) && excludedParentTaskIds.isEmpty()) {
                clearExternalTasks();
            }
            int deletedNum = dbTaskPersistenceService.deleteSubTasks(parentTask, excludedParentTaskIds, createdBefore);
            dbRecordNum.add(-deletedNum);
            return deletedNum;
        } finally {
            moveLock.unlock();
        }
    }

    private boolean isDiscarded(String taskId) {
        return discardedParentTaskIds.stream().anyMatch(parentTaskId -> taskId.startsWith(parentTaskId + "."));
    }

    /**
     * 只看直接提交它的任务，因为上级任务作废后，正在执行的下级任务仍然可以提交
     */
    private boolean isSubmittedByDiscardedTask(TaskDO task) {
        int index = task.getTaskId().lastIndexOf('.');
        return index > 0 && discardedParentTaskIds.contains(task.getTaskId().substring(0, index));
    }

    private static boolean isRootTask(TaskDO task) {
        return TaskConstant.ROOT_TASK_NAME.equals(task.getTaskName());
    }

    private synchronized void clearExternalTasks() {
        lossReason = null;
        // 先清空计数，这样即使新文件创建失败，搬运线程也不会读取已经关闭的文件
        movingInTasks.clear();
        externalPendingRecordNum.reset();
        externalSucceedRecordNum.reset();
        externalFailedRecordNum.reset();
        // 关闭时会删除文件
        CommonUtils.executeIgnoreException(() -> externalTaskPersistenceService.close());
        externalTaskPersistenceService = new ExternalTaskFileSystemPersistenceService(instanceId, needResult);
    }

    @Override
    public Optional<String> getLossReason() {
        return Optional.ofNullable(lossReason);
    }

    @Override
    public Map<TaskStatus, Long> getTaskStatusStatistics(Long instanceId, Long subInstanceId) {
        if (!swapEnabled) {
            Map<TaskStatus, Long> taskStatusStatistics = dbTaskPersistenceService.getTaskStatusStatistics(instanceId, subInstanceId);
            // 查询期间可能刚启用 SWAP，此时已有任务写入外部存储，需要重新统计
            if (!swapEnabled) {
                return taskStatusStatistics;
            }
        }

        moveLock.lock();
        try {
            Map<TaskStatus, Long> taskStatusStatistics = dbTaskPersistenceService.getTaskStatusStatistics(instanceId, subInstanceId);
            // 查询失败时返回的也是空，此时不能只统计外部存储，否则会漏掉数据库中未完成的任务，导致实例提前成功
            if (taskStatusStatistics.isEmpty() && dbRecordNum.sum() > 0) {
                return taskStatusStatistics;
            }

            long waitingNum = MapUtils.getLongValue(taskStatusStatistics, TaskStatus.WAITING_DISPATCH) + externalPendingRecordNum.sum();
            long succeedNum = MapUtils.getLongValue(taskStatusStatistics, TaskStatus.WORKER_PROCESS_SUCCESS) + externalSucceedRecordNum.sum();
            long failedNum = MapUtils.getLongValue(taskStatusStatistics, TaskStatus.WORKER_PROCESS_FAILED) + externalFailedRecordNum.sum();

            taskStatusStatistics.put(TaskStatus.WAITING_DISPATCH, waitingNum);
            taskStatusStatistics.put(TaskStatus.WORKER_PROCESS_SUCCESS, succeedNum);
            taskStatusStatistics.put(TaskStatus.WORKER_PROCESS_FAILED, failedNum);

            return taskStatusStatistics;
        } finally {
            moveLock.unlock();
        }
    }

    @Override
    public List<TaskResult> getAllTaskResult(Long instanceId, Long subInstanceId) {

        // 结果很多时耗时较长，不能与搬运互斥，否则会间接阻塞状态上报
        List<TaskResult> dbTaskResult = dbTaskPersistenceService.getAllTaskResult(instanceId, subInstanceId);
        if (!swapEnabled) {
            return dbTaskResult;
        }

        List<TaskResult> allTaskResult = Lists.newLinkedList(dbTaskResult);
        // 移出时先写文件再删数据库，因此先查数据库再读文件不会遗漏。但期间移出的任务两边都有，重复移出或执行的任务在文件中有多份，需要去重
        Set<String> taskIds = dbTaskResult.stream().map(TaskResult::getTaskId).collect(Collectors.toSet());
        // 必须在读文件之前统计。移出时先写文件再计数，因此只要文件完好，读出的数量就不会比它少。两边都包括重复的和已经作废的
        long writtenNum = externalSucceedRecordNum.sum() + externalFailedRecordNum.sum();
        LongAdder readNum = new LongAdder();
        Exception failure = null;
        try {
            externalTaskPersistenceService.readAllFinishedTask(t -> {
                readNum.increment();
                if (isDiscarded(t.getTaskId()) || !taskIds.add(t.getTaskId())) {
                    return;
                }
                TaskResult taskResult = new TaskResult();
                taskResult.setTaskId(t.getTaskId());
                taskResult.setSuccess(TaskStatus.WORKER_PROCESS_SUCCESS.getValue() == t.getStatus());
                taskResult.setResult(t.getResult());

                allTaskResult.add(taskResult);
            });
        } catch (Exception e) {
            failure = e;
        }
        checkResultsAreComplete(writtenNum - readNum.sum(), failure);

        return allTaskResult;

        // TODO: 后续支持 stream 流式 reduce
    }

    /**
     * 结果不全时需要抛出异常，否则 reduce 仍会照常执行，实例显示成功
     */
    private void checkResultsAreComplete(long missingNum, Exception failure) {
        if (missingNum <= 0) {
            // 需要的结果已经全部读出。之后的是查询数据库以后才移出的，数据库的查询结果中已经有了
            if (failure != null) {
                log.warn("[SwapTaskPersistenceService-{}] read finished tasks failed, but all results have been loaded", instanceId, failure);
            }
            return;
        }
        // 读取失败可能是暂时的，由最终任务重试。文件已经截断或者损坏时，重试也无法恢复
        boolean canRetry = failure != null && !(failure instanceof JsonProcessingException);
        String reason = failure == null ? "the file has no more content" : canRetry ? failure.toString() : "the file is damaged";
        String message = String.format(Locale.ROOT, SystemInstanceResult.SUB_TASK_RESULTS_LOST, missingNum, reason);
        if (!canRetry) {
            lossReason = message;
        }
        throw new PowerJobException(message, failure);
    }

    private class YuGong extends SafeRunnable {

        /**
         * 提前创建，避免在循环的 try 之外分配内存，内存不足时更容易恢复
         */
        private final BooleanSupplier moveOut = this::moveOutFinishedTask;
        private final BooleanSupplier moveIn = this::moveInPendingTask;

        @Override
        protected void run0() {
            while (true) {

                if (finished) {
                    return;
                }

                CommonUtils.easySleep(scheduleRateMs);

                // 顺序很关键，先移出才有空间移入
                moveBatchByBatch(moveOut);
                moveBatchByBatch(moveIn);
            }
        }

        /**
         * 逐批搬运，直到不需要继续，或实例已经结束
         * 搬运线程没有替补，出错后不能退出，等待下次扫描时重试
         *
         * @param moveOneBatch 搬运一批，返回是否需要继续
         */
        private void moveBatchByBatch(BooleanSupplier moveOneBatch) {
            try {
                boolean goOn = true;
                while (goOn) {
                    moveLock.lock();
                    try {
                        goOn = !finished && moveOneBatch.getAsBoolean();
                    } finally {
                        moveLock.unlock();
                    }
                }
            } catch (Throwable t) {
                logError("move tasks failed, will try again later", t);
            }
        }

        /**
         * 内存不足时，写日志也可能抛出 Error
         */
        private void logError(String message, Throwable t) {
            try {
                log.error("[SwapTaskPersistenceService-{}] {}", instanceId, message, t);
            } catch (Throwable ignore) {
            }
        }

        private boolean moveInPendingTask() {

            // 外部存储无数据，无需扫描
            if (externalPendingRecordNum.sum() <= 0) {
                lastExternalPendingEmptyTime = -1;
                if (externalPendingRecordNum.sum() < 0) {
                    log.warn("[SwapTaskPersistenceService-{}] externalPendingRecordNum({}) < 0, maybe there's a bug!", instanceId, externalPendingRecordNum);
                }
                return false;
            }

            // 到达 DB 最大数量后跳出扫描
            if (dbRecordNum.sum() > maxActiveTaskNum) {
                // DB为最大数量时，说明此时任务依然满载，不需要进行空超时统计
                lastExternalPendingEmptyTime = -1;
                return false;
            }

            String reason = "the file has no more content";
            if (movingInTasks.isEmpty()) {
                try {
                    movingInTasks = getExternalTaskPersistenceService().readPendingTask();
                } catch (JsonProcessingException e) {
                    logError("the file of pending tasks is damaged", e);
                    markAsLost("the file is damaged");
                    return false;
                } catch (Throwable t) {
                    logError("read pending tasks failed, will try again later", t);
                    reason = t.toString();
                }
            }

            // 队列空则跳出循环，等待下一次扫描
            if (CollectionUtils.isEmpty(movingInTasks)) {

                // 走到此处，会满足 DB有可用空间，文件里应该还有任务，但读不出来。如果这个过程长期维持，则说明任务已经丢失，需要及时止损
                if (lastExternalPendingEmptyTime < 0) {
                    lastExternalPendingEmptyTime = System.currentTimeMillis();
                }

                // 超时机制，处理：DB 存在可导入空间但长期无法拉到数据，同时 externalPendingRecordNum 一直非0导致任务无法判定结束的情况。不能清零，否则没有执行的任务会被忽略，实例显示成功
                long offset = System.currentTimeMillis() - lastExternalPendingEmptyTime;
                if (offset > MAX_EXTERNAL_PENDING_WAIT_TIME) {
                    markAsLost(reason);
                    return false;
                }

                log.debug("[SwapTaskPersistenceService-{}] [moveInPendingTask] readPendingTask from external is empty, finished this loop!", instanceId);
                return false;
            }

            // 一旦读取到数据就重置计时器
            lastExternalPendingEmptyTime = -1;

            int taskNum = movingInTasks.size();
            if (persistTask2Db(movingInTasks)) {
                movingInTasks.clear();
            } else {
                // 非根任务重试时会重复提交子任务，已经在数据库里的不需要再写入，否则这一批永远写不进去
                skipSavedTasks(movingInTasks);
            }

            int movedNum = taskNum - movingInTasks.size();
            externalPendingRecordNum.add(-movedNum);
            log.debug("[SwapTaskPersistenceService-{}] [moveInPendingTask] readPendingTask size: {}, movedNum: {}, currentDbRecordNum: {}, remainExternalPendingRecordNum: {}", instanceId, taskNum, movedNum, dbRecordNum, externalPendingRecordNum);

            // 持久化失败的情况，及时跳出本次循环，等待下次扫描时重试
            if (movedNum == 0) {
                log.error("[SwapTaskPersistenceService-{}] [moveInPendingTask] moveIn task failed, will try again later: {}", instanceId, movingInTasks);
                return false;
            }
            return true;
        }

        private void markAsLost(String reason) {
            lossReason = String.format(Locale.ROOT, SystemInstanceResult.SUB_TASKS_LOST, externalPendingRecordNum.sum(), reason);
            log.error("[SwapTaskPersistenceService-{}] [moveInPendingTask] the instance will fail: {}", instanceId, lossReason);
        }

        private void skipSavedTasks(List<TaskDO> tasks) {
            List<String> taskIds = tasks.stream().map(TaskDO::getTaskId).collect(Collectors.toList());
            Set<String> savedTaskIds = dbTaskPersistenceService.getTaskByQuery(instanceId, "task_id in" + CommonUtils.getInStringCondition(taskIds))
                    .stream().map(TaskDO::getTaskId).collect(Collectors.toSet());
            tasks.removeIf(task -> savedTaskIds.contains(task.getTaskId()));
        }

        private boolean moveOutFinishedTask() {

            // 一旦启动 SWAP，需要移出更多的数据来灌入
            long maxRemainNum = maxActiveTaskNum / 2;
            if (dbRecordNum.sum() <= maxRemainNum) {
                return false;
            }

            List<TaskDO> succeedTasks = queryFinishedTask(TaskStatus.WORKER_PROCESS_SUCCESS);
            if (!CollectionUtils.isEmpty(succeedTasks)) {
                // 优先搬运成功数据，100% 已固化（失败任务可能还夜长梦多）
                return moveOutDetailFinishedTask(succeedTasks, true);
            }

            List<TaskDO> failedTask = queryFinishedTask(TaskStatus.WORKER_PROCESS_FAILED);

            // 还没有已完成任务产生 or 移完了，先整体 finished 跳出循环，等待下个调度周期
            if (CollectionUtils.isEmpty(failedTask)) {
                return false;
            }

            return moveOutDetailFinishedTask(failedTask, false);
        }

        private List<TaskDO> queryFinishedTask(TaskStatus status) {
            List<TaskDO> tasks = dbTaskPersistenceService.getTaskByStatus(instanceId, status, 100);
            // 最终任务需要留在数据库，否则 TaskTracker 会认为还没有创建，导致 reduce 重复执行。根任务也需要，TaskTracker 要根据它判断实例的结果
            tasks.removeIf(task -> TaskConstant.LAST_TASK_NAME.equals(task.getTaskName()) || isRootTask(task));
            return tasks;
        }

        private boolean moveOutDetailFinishedTask(List<TaskDO> tasks, boolean success) {

            String logKey = String.format("[SwapTaskPersistenceService-%d] [moveOut%sTask] ", instanceId, success ? "Success" : "Failed");

            boolean persistFinishedTask2ExternalResult = getExternalTaskPersistenceService().persistFinishedTask(tasks);

            if (!persistFinishedTask2ExternalResult) {
                // 结果只存在于数据库，不能删除，等下个调度周期再搬
                log.warn("{} persistFinishedTask to external failed, skip this stage!", logKey);
                return false;
            }

            LongAdder externalRecord = success ? externalSucceedRecordNum : externalFailedRecordNum;

            // 持久化成功，直接记录数量，无论 DB 是否删除，外部数据已存在，100% 会被并入统计
            int moveOutNum = tasks.size();
            externalRecord.add(moveOutNum);

            List<String> deleteTaskIds = tasks.stream().map(TaskDO::getTaskId).collect(Collectors.toList());
            boolean deleteTasksByTaskIdsResult = dbTaskPersistenceService.deleteTasksByTaskIds(instanceId, deleteTaskIds);

            if (deleteTasksByTaskIdsResult) {
                dbRecordNum.add(-moveOutNum);
                log.debug("{} move task to external successfully(movedNum: {}, currentExternalSucceedNum: {}, currentExternalFailedNum: {}, currentDbRecordNum: {})", logKey, moveOutNum, externalSucceedRecordNum, externalFailedRecordNum, dbRecordNum);
            } else {
                // DB 删除失败影响不大，下个调度周期会再次移出，reduce 时会去重
                log.warn("{} persistFinishedTask to external successfully but delete in runtime failed(movedNum: {}, currentExternalSucceedNum: {}, currentExternalFailedNum: {}, currentDbRecordNum: {}), these taskIds will be moved out again: {}", logKey, moveOutNum, externalSucceedRecordNum, externalFailedRecordNum, dbRecordNum, deleteTaskIds);
            }
            return deleteTasksByTaskIdsResult;
        }
    }

    private boolean persistTask2Db(List<TaskDO> taskDOS) {
        boolean success = dbTaskPersistenceService.batchSave(taskDOS);
        if (success) {
            dbRecordNum.add(taskDOS.size());
        }
        return success;
    }

    private ExternalTaskPersistenceService getExternalTaskPersistenceService() {
        if (externalTaskPersistenceService != null) {
            return externalTaskPersistenceService;
        }
        synchronized (this) {
            if (externalTaskPersistenceService != null) {
                return externalTaskPersistenceService;
            }

            // 初始化 SWAP 相关内容
            ExternalTaskPersistenceService newService = new ExternalTaskFileSystemPersistenceService(instanceId, needResult);
            try {
                new Thread(new YuGong(), "PJ-YuGong-" + instanceId).start();
            } catch (Throwable t) {
                // 无法创建线程时不能启用，否则写入文件的任务不会再搬运。下次写入时重新初始化
                CommonUtils.executeIgnoreException(newService::close);
                throw t;
            }
            this.externalTaskPersistenceService = newService;
            this.swapEnabled = true;

            return externalTaskPersistenceService;
        }
    }
}

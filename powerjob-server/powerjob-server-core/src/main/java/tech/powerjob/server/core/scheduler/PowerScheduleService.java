package tech.powerjob.server.core.scheduler;

import com.google.common.collect.Lists;
import com.google.common.collect.Sets;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.util.CollectionUtils;
import tech.powerjob.common.enums.InstanceStatus;
import tech.powerjob.common.enums.TimeExpressionType;
import tech.powerjob.common.model.LifeCycle;
import tech.powerjob.common.enums.SwitchableStatus;
import tech.powerjob.common.request.http.RunJobRequest;
import tech.powerjob.server.common.timewheel.holder.InstanceTimeWheelService;
import tech.powerjob.server.core.DispatchService;
import tech.powerjob.server.core.instance.InstanceService;
import tech.powerjob.server.core.service.JobService;
import tech.powerjob.server.core.workflow.WorkflowInstanceManager;
import tech.powerjob.server.core.workflow.WorkflowInstanceUpdater;
import tech.powerjob.server.persistence.remote.model.JobInfoDO;
import tech.powerjob.server.persistence.remote.model.WorkflowInfoDO;
import tech.powerjob.server.persistence.remote.repository.AppInfoRepository;
import tech.powerjob.server.persistence.remote.repository.InstanceInfoRepository;
import tech.powerjob.server.persistence.remote.repository.JobInfoRepository;
import tech.powerjob.server.persistence.remote.repository.WorkflowInfoRepository;
import tech.powerjob.server.remote.transporter.TransportService;
import tech.powerjob.server.remote.worker.WorkerClusterManagerService;

import java.util.*;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.IntSupplier;
import java.util.function.Supplier;

/**
 * 任务调度执行服务（调度 CRON 表达式的任务进行执行）
 * 原：FIX_RATE和FIX_DELAY任务不需要被调度，创建后直接被派发到Worker执行，只需要失败重试机制（在InstanceStatusCheckService中完成）
 * 先：那样写不太优雅，东一坨代码西一坨代码的，还是牺牲点性能统一调度算了 （优雅，永不过时～ BY：青钢影）
 *
 * @author tjq
 * @since 2020/4/5
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class PowerScheduleService {

    /**
     * 每次并发调度的应用数量
     */
    private static final int MAX_APP_NUM = 10;

    private final TransportService transportService;
    private final DispatchService dispatchService;

    private final InstanceService instanceService;

    private final WorkflowInstanceManager workflowInstanceManager;

    private final AppInfoRepository appInfoRepository;

    private final JobInfoRepository jobInfoRepository;

    private final WorkflowInfoRepository workflowInfoRepository;

    private final InstanceInfoRepository instanceInfoRepository;

    private final JobService jobService;

    private final TimingStrategyService timingStrategyService;

    private final WorkflowInstanceUpdater workflowInstanceUpdater;

    public static final long SCHEDULE_RATE = 15000;

    /**
     * 每日固定间隔任务每轮最多调度的次数，满足间隔 1 秒的任务
     */
    private static final int MAX_TRIGGERS_PER_ROUND = (int) (2 * SCHEDULE_RATE / 1000);


    public void scheduleNormalJob(TimeExpressionType timeExpressionType) {
        long start = System.currentTimeMillis();
        // 调度 CRON 表达式 JOB
        try {
            final List<Long> allAppIds = appInfoRepository.listAppIdByCurrentServer(transportService.defaultProtocol().getAddress());
            if (CollectionUtils.isEmpty(allAppIds)) {
                log.info("[NormalScheduler] current server has no app's job to schedule.");
                return;
            }
            scheduleNormalJob0(timeExpressionType, allAppIds);
        } catch (Exception e) {
            log.error("[NormalScheduler] schedule cron job failed.", e);
        }
        long cost = System.currentTimeMillis() - start;
        log.info("[NormalScheduler] {} job schedule use {} ms.", timeExpressionType, cost);
        if (cost > SCHEDULE_RATE) {
            log.warn("[NormalScheduler] The database query is using too much time({}ms), please check if the database load is too high!", cost);
        }
    }

    public void scheduleCronWorkflow() {
        long start = System.currentTimeMillis();
        // 调度 CRON 表达式 WORKFLOW
        try {
            final List<Long> allAppIds = appInfoRepository.listAppIdByCurrentServer(transportService.defaultProtocol().getAddress());
            if (CollectionUtils.isEmpty(allAppIds)) {
                log.info("[CronWorkflowSchedule] current server has no app's workflow to schedule.");
                return;
            }
            scheduleWorkflowCore(allAppIds);
        } catch (Exception e) {
            log.error("[CronWorkflowSchedule] schedule cron workflow failed.", e);
        }
        long cost = System.currentTimeMillis() - start;
        log.info("[CronWorkflowSchedule] cron workflow schedule use {} ms.", cost);
        if (cost > SCHEDULE_RATE) {
            log.warn("[CronWorkflowSchedule] The database query is using too much time({}ms), please check if the database load is too high!", cost);
        }
    }


    public void scheduleFrequentJob() {
        long start = System.currentTimeMillis();
        // 调度 FIX_RATE/FIX_DELAY 表达式 JOB
        try {
            final List<Long> allAppIds = appInfoRepository.listAppIdByCurrentServer(transportService.defaultProtocol().getAddress());
            if (CollectionUtils.isEmpty(allAppIds)) {
                log.info("[FrequentJobSchedule] current server has no app's job to schedule.");
                return;
            }
            scheduleFrequentJobCore(allAppIds);
        } catch (Exception e) {
            log.error("[FrequentJobSchedule] schedule frequent job failed.", e);
        }
        long cost = System.currentTimeMillis() - start;
        log.info("[FrequentJobSchedule] frequent job schedule use {} ms.", cost);
        if (cost > SCHEDULE_RATE) {
            log.warn("[FrequentJobSchedule] The database query is using too much time({}ms), please check if the database load is too high!", cost);
        }
    }


    public void cleanData() {
        try {
            final List<Long> allAppIds = appInfoRepository.listAppIdByCurrentServer(transportService.defaultProtocol().getAddress());
            if (allAppIds.isEmpty()) {
                return;
            }
            WorkerClusterManagerService.clean(allAppIds);
        } catch (Exception e) {
            log.error("[CleanData] clean data failed.", e);
        }
    }

    /**
     * 调度普通服务端计算表达式类型（CRON、DAILY_TIME_INTERVAL）的任务
     * @param timeExpressionType 表达式类型
     * @param appIds appIds
     */
    private void scheduleNormalJob0(TimeExpressionType timeExpressionType, List<Long> appIds) {

        long timeThreshold = System.currentTimeMillis() + 2 * SCHEDULE_RATE;
        Lists.partition(appIds, MAX_APP_NUM).forEach(partAppIds -> {

            try {

                // 查询条件：任务开启 + 使用CRON表达调度时间 + 指定appId + 即将需要调度执行
                List<JobInfoDO> jobInfos = jobInfoRepository.findByAppIdInAndStatusAndTimeExpressionTypeAndNextTriggerTimeLessThanEqual(partAppIds, SwitchableStatus.ENABLE.getV(), timeExpressionType.getV(), timeThreshold);

                if (CollectionUtils.isEmpty(jobInfos)) {
                    return;
                }

                log.info("[NormalScheduler] These {} jobs will be scheduled: {}.", timeExpressionType.name(), jobInfos);

                scheduleEach(jobInfos, jobInfo -> "Job-" + jobInfo.getId(), jobInfo -> scheduleJob(timeExpressionType, jobInfo, timeThreshold));

            } catch (Exception e) {
                log.error("[NormalScheduler] schedule {} job failed.", timeExpressionType.name(), e);
            }
        });
    }

    private void scheduleWorkflowCore(List<Long> appIds) {

        long timeThreshold = System.currentTimeMillis() + 2 * SCHEDULE_RATE;
        Lists.partition(appIds, MAX_APP_NUM).forEach(partAppIds -> {
            List<WorkflowInfoDO> wfInfos = workflowInfoRepository.findByAppIdInAndStatusAndTimeExpressionTypeAndNextTriggerTimeLessThanEqual(partAppIds, SwitchableStatus.ENABLE.getV(), TimeExpressionType.CRON.getV(), timeThreshold);

            if (CollectionUtils.isEmpty(wfInfos)) {
                return;
            }

            scheduleEach(wfInfos, wfInfo -> "Workflow-" + wfInfo.getId(), this::scheduleWorkflow);
        });
    }

    private void scheduleFrequentJobCore(List<Long> appIds) {

        Lists.partition(appIds, MAX_APP_NUM).forEach(partAppIds -> {
            try {
                // 查询所有的秒级任务（只包含ID）
                List<Long> jobIds = jobInfoRepository.findByAppIdInAndStatusAndTimeExpressionTypeIn(partAppIds, SwitchableStatus.ENABLE.getV(), TimeExpressionType.FREQUENT_TYPES);
                if (CollectionUtils.isEmpty(jobIds)) {
                    return;
                }
                // 查询日志记录表中是否存在相关的任务
                List<Long> runningJobIdList = instanceInfoRepository.findByJobIdInAndStatusIn(jobIds, InstanceStatus.GENERALIZED_RUNNING_STATUS);
                Set<Long> runningJobIdSet = Sets.newHashSet(runningJobIdList);

                List<Long> notRunningJobIds = Lists.newLinkedList();
                jobIds.forEach(jobId -> {
                    if (!runningJobIdSet.contains(jobId)) {
                        notRunningJobIds.add(jobId);
                    }
                });

                if (CollectionUtils.isEmpty(notRunningJobIds)) {
                    return;
                }

                notRunningJobIds.forEach(jobId -> {
                    Optional<JobInfoDO> jobInfoOpt = jobInfoRepository.findById(jobId);
                    jobInfoOpt.ifPresent(jobInfoDO -> {
                        LifeCycle lifeCycle = LifeCycle.parse(jobInfoDO.getLifecycle());
                        // 生命周期已经结束
                        if (lifeCycle.getEnd() != null && lifeCycle.getEnd() < System.currentTimeMillis()) {
                            jobInfoDO.setStatus(SwitchableStatus.DISABLE.getV());
                            jobInfoDO.setGmtModified(new Date());
                            jobInfoRepository.saveAndFlush(jobInfoDO);
                            log.info("[FrequentScheduler] disable frequent job,id:{}.", jobInfoDO.getId());
                        } else if (lifeCycle.getStart() == null || lifeCycle.getStart() < System.currentTimeMillis() + SCHEDULE_RATE * 2) {
                            log.info("[FrequentScheduler] schedule frequent job,id:{}.", jobInfoDO.getId());
                            RunJobRequest runJobRequest = new RunJobRequest()
                                    .setAppId(jobInfoDO.getAppId()).setJobId(jobId).setDelay(Optional.ofNullable(lifeCycle.getStart()).orElse(0L) - System.currentTimeMillis());
                            jobService.runJob(runJobRequest.getAppId(), runJobRequest);
                        }
                    });
                });
            } catch (Exception e) {
                log.error("[FrequentScheduler] schedule frequent job failed.", e);
            }
        });
    }

    /**
     * 逐个调度，失败的在下一轮重试，不影响其他任务。数据库不可写时会全部失败，因此每种异常只打印一次堆栈
     */
    private <T> void scheduleEach(List<T> definitions, Function<T, String> name, Consumer<T> scheduler) {
        Set<Class<?>> printed = Sets.newHashSet();
        for (T definition : definitions) {
            try {
                scheduler.accept(definition);
            } catch (Exception e) {
                if (printed.add(e.getClass())) {
                    log.error("[{}] schedule failed, try again in the next round.", name.apply(definition), e);
                } else {
                    log.error("[{}] schedule failed, try again in the next round: {}", name.apply(definition), e.toString());
                }
            }
        }
    }

    private void scheduleJob(TimeExpressionType timeExpressionType, JobInfoDO jobInfo, long timeThreshold) {
        Long nextTriggerTime = scheduleTrigger(timeExpressionType, jobInfo, jobInfo.getNextTriggerTime());
        if (timeExpressionType != TimeExpressionType.DAILY_TIME_INTERVAL) {
            return;
        }
        // 间隔可能小于 SCHEDULE_RATE，每轮只调度一次会跟不上，因此把下一轮之前到期的一起调度
        for (int i = 1; i < MAX_TRIGGERS_PER_ROUND && nextTriggerTime != null && nextTriggerTime <= timeThreshold; i++) {
            nextTriggerTime = scheduleTrigger(timeExpressionType, jobInfo, nextTriggerTime);
        }
    }

    /**
     * 调度一次触发
     *
     * @return 下次触发时间，不再触发或者没有调度成功则返回 null
     */
    private Long scheduleTrigger(TimeExpressionType timeExpressionType, JobInfoDO jobInfo, Long triggerTime) {

        Long jobId = jobInfo.getId();

        // 1. 计算下一次调度时间（忽略5S内的重复执行，即CRON模式下最小的连续执行间隔为 SCHEDULE_RATE ms）
        LifeCycle lifeCycle = LifeCycle.parse(jobInfo.getLifecycle());
        Long nextTriggerTime = timingStrategyService.calculateNextTriggerTime(triggerTime, timeExpressionType, jobInfo.getTimeExpression(), lifeCycle.getStart(), lifeCycle.getEnd());

        // 2. 推进下次触发时间，写日志表
        Long instanceId = scheduleOnce(
                () -> jobInfoRepository.updateNextTriggerTime(jobId, triggerTime, Optional.ofNullable(nextTriggerTime).orElse(triggerTime), SwitchableStatus.ENABLE.getV(), calculateStatus(nextTriggerTime), new Date()),
                () -> instanceService.create(jobId, jobInfo.getAppId(), jobInfo.getJobParams(), null, null, triggerTime, null, null).getInstanceId());
        if (instanceId == null) {
            log.info("[Job-{}] this trigger({}) has been scheduled by another server or the job has been changed, ignore.", jobId, triggerTime);
            return null;
        }
        if (nextTriggerTime == null) {
            log.warn("[Job-{}] this job won't be scheduled anymore, system will set the status to DISABLE!", jobId);
        }

        // 3. 推入时间轮中等待调度执行
        long delay = triggerTime - System.currentTimeMillis();
        if (delay < 0) {
            log.warn("[Job-{}] schedule delay, expect: {}, current: {}", jobId, triggerTime, System.currentTimeMillis());
            delay = 0;
        }
        InstanceTimeWheelService.schedule(instanceId, delay, () -> dispatchService.dispatch(jobInfo, instanceId, Optional.empty(), Optional.empty()));
        return nextTriggerTime;
    }

    private void scheduleWorkflow(WorkflowInfoDO wfInfo) {

        Long wfId = wfInfo.getId();
        Long triggerTime = wfInfo.getNextTriggerTime();

        // 1. 计算下一次调度时间
        LifeCycle lifeCycle = LifeCycle.parse(wfInfo.getLifecycle());
        Long nextTriggerTime = timingStrategyService.calculateNextTriggerTime(triggerTime, TimeExpressionType.CRON, wfInfo.getTimeExpression(), lifeCycle.getStart(), lifeCycle.getEnd());

        // 2. 推进下次触发时间，生成调度记录
        Long wfInstanceId = scheduleOnce(
                () -> workflowInfoRepository.updateNextTriggerTime(wfId, triggerTime, Optional.ofNullable(nextTriggerTime).orElse(triggerTime), SwitchableStatus.ENABLE.getV(), calculateStatus(nextTriggerTime), new Date()),
                () -> workflowInstanceManager.create(wfInfo, null, triggerTime, null));
        if (wfInstanceId == null) {
            log.info("[Workflow-{}] this trigger({}) has been scheduled by another server or the workflow has been changed, ignore.", wfId, triggerTime);
            return;
        }
        if (nextTriggerTime == null) {
            log.warn("[Workflow-{}] this workflow won't be scheduled anymore, system will set the status to DISABLE!", wfId);
        }

        // 3. 推入时间轮，准备调度执行
        long delay = triggerTime - System.currentTimeMillis();
        if (delay < 0) {
            log.warn("[Workflow-{}] workflow schedule delay, expect:{}, actual: {}", wfId, triggerTime, System.currentTimeMillis());
            delay = 0;
        }
        InstanceTimeWheelService.schedule(wfInstanceId, delay, () -> workflowInstanceManager.start(wfInfo, wfInstanceId));
    }

    /**
     * 推进下次触发时间和创建实例必须同时生效：只有创建生效，下一轮会重复创建；只有推进生效，这次触发会丢失
     * 事务提交后 server 宕机，实例由 InstanceStatusCheckService 恢复
     * 创建工作流实例可能触发报警，需要在提交后执行，因此使用 WorkflowInstanceUpdater 的事务
     *
     * @param updateNextTriggerTime 推进下次触发时间，返回更新记录数量
     * @param createInstance        创建实例，返回实例 ID
     * @return 实例 ID，没有推进成功（已由其他 server 调度，或者用户修改了任务）则不创建，返回 null
     */
    private Long scheduleOnce(IntSupplier updateNextTriggerTime, Supplier<Long> createInstance) {
        return workflowInstanceUpdater.executeInTransaction(() -> updateNextTriggerTime.getAsInt() == 0 ? null : createInstance.get());
    }

    private static int calculateStatus(Long nextTriggerTime) {
        return nextTriggerTime == null ? SwitchableStatus.DISABLE.getV() : SwitchableStatus.ENABLE.getV();
    }

}

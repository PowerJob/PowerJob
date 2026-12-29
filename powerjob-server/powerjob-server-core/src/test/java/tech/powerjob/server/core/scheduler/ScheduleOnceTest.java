package tech.powerjob.server.core.scheduler;

import com.alibaba.fastjson.JSON;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.mockito.stubbing.Answer;
import org.springframework.beans.BeanUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.SpringBootConfiguration;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.autoconfigure.domain.EntityScan;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.data.jpa.repository.config.EnableJpaRepositories;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import tech.powerjob.common.enums.DispatchStrategy;
import tech.powerjob.common.enums.ExecuteType;
import tech.powerjob.common.enums.InstanceStatus;
import tech.powerjob.common.enums.ProcessorType;
import tech.powerjob.common.enums.SwitchableStatus;
import tech.powerjob.common.enums.TimeExpressionType;
import tech.powerjob.common.enums.WorkflowInstanceStatus;
import tech.powerjob.common.enums.WorkflowNodeType;
import tech.powerjob.common.model.LifeCycle;
import tech.powerjob.common.model.PEWorkflowDAG;
import tech.powerjob.common.request.http.SaveJobInfoRequest;
import tech.powerjob.common.request.http.SaveWorkflowRequest;
import tech.powerjob.server.core.DispatchService;
import tech.powerjob.server.core.alarm.AlarmCenter;
import tech.powerjob.server.core.instance.InstanceLogService;
import tech.powerjob.server.core.instance.InstanceManager;
import tech.powerjob.server.core.instance.InstanceService;
import tech.powerjob.server.core.scheduler.auxiliary.impl.CronTimingStrategyHandler;
import tech.powerjob.server.core.scheduler.auxiliary.impl.DailyTimeIntervalStrategyHandler;
import tech.powerjob.server.core.service.NodeValidateService;
import tech.powerjob.server.core.service.UserService;
import tech.powerjob.server.core.service.WorkflowNodeHandleService;
import tech.powerjob.server.core.service.impl.job.JobConverter;
import tech.powerjob.server.core.service.impl.job.JobServiceImpl;
import tech.powerjob.server.core.uid.IdGenerateService;
import tech.powerjob.server.core.workflow.WorkflowInstanceManager;
import tech.powerjob.server.core.workflow.WorkflowInstanceUpdater;
import tech.powerjob.server.core.workflow.WorkflowService;
import tech.powerjob.server.persistence.config.RemoteJpaConfig;
import tech.powerjob.server.persistence.remote.model.InstanceInfoDO;
import tech.powerjob.server.persistence.remote.model.JobInfoDO;
import tech.powerjob.server.persistence.remote.model.UserInfoDO;
import tech.powerjob.server.persistence.remote.model.WorkflowInfoDO;
import tech.powerjob.server.persistence.remote.model.WorkflowInstanceInfoDO;
import tech.powerjob.server.persistence.remote.model.WorkflowNodeInfoDO;
import tech.powerjob.server.persistence.remote.repository.*;
import tech.powerjob.server.remote.transporter.ProtocolInfo;
import tech.powerjob.server.remote.transporter.TransportService;
import tech.powerjob.server.remote.worker.WorkerClusterQueryService;

import java.text.SimpleDateFormat;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Date;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.AdditionalAnswers.delegatesTo;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

/**
 * A trigger must neither be lost nor be scheduled twice, no matter which write fails and which server is faster.
 *
 * @author Echo009
 * @since 2026/12/27
 */
@DataJpaTest(showSql = false)
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class ScheduleOnceTest {

    @SpringBootConfiguration
    @EnableAutoConfiguration
    @EntityScan(RemoteJpaConfig.CORE_PACKAGES)
    @EnableJpaRepositories(RemoteJpaConfig.CORE_PACKAGES)
    static class JpaTestConfig {
    }

    private enum Kind {
        JOB, WORKFLOW
    }

    private static final long APP_ID = 1L;
    /**
     * Once an hour, half an hour away from now, so only the trigger which is saved by a test is due.
     */
    private static final String CRON = "0 " + (LocalTime.now().getMinute() + 30) % 60 + " * * * ?";
    private static final AtomicLong IDS = new AtomicLong(System.currentTimeMillis());

    @Autowired
    private JobInfoRepository jobs;
    @Autowired
    private InstanceInfoRepository instances;
    @Autowired
    private WorkflowInfoRepository workflows;
    @Autowired
    private WorkflowNodeInfoRepository nodes;
    @Autowired
    private WorkflowInstanceInfoRepository wfInstances;
    @Autowired
    private UserInfoRepository users;
    @Autowired
    private PlatformTransactionManager transactions;

    /**
     * Due in the next round, but not before a test is over.
     */
    private long triggerTime = (System.currentTimeMillis() / 1000 + 25) * 1000;
    private String cron = CRON;
    private Server server;

    @BeforeEach
    void setUp() {
        wfInstances.deleteAll();
        workflows.deleteAll();
        nodes.deleteAll();
        instances.deleteAll();
        jobs.deleteAll();
        users.deleteAll();
        server = new Server();
    }

    @ParameterizedTest
    @EnumSource(Kind.class)
    void everyTriggerIsScheduledOnce(Kind kind) {
        save(kind, null);

        server.schedule(kind);
        server.schedule(kind);

        assertScheduledOnce(kind);
        assertEquals(SwitchableStatus.ENABLE.getV(), statusOf(kind));
    }

    @ParameterizedTest
    @EnumSource(Kind.class)
    void aTriggerIsNotRepeatedIfTheNextOneCanNotBeSaved(Kind kind) {
        save(kind, null);

        server.readOnly = kind == Kind.JOB ? JobInfoRepository.class : WorkflowInfoRepository.class;
        server.schedule(kind);
        server.schedule(kind);
        server.readOnly = null;
        server.schedule(kind);

        assertScheduledOnce(kind);
    }

    @ParameterizedTest
    @EnumSource(Kind.class)
    void aTriggerIsNotLostIfItsInstanceCanNotBeSaved(Kind kind) {
        save(kind, null);

        server.readOnly = kind == Kind.JOB ? InstanceInfoRepository.class : WorkflowInstanceInfoRepository.class;
        server.schedule(kind);
        assertEquals(triggerTime, nextTriggerTimeOf(kind));
        assertEquals(Collections.emptyList(), scheduled(kind));
        server.readOnly = null;
        server.schedule(kind);

        assertScheduledOnce(kind);
    }

    @ParameterizedTest
    @EnumSource(Kind.class)
    void aTriggerIsScheduledByOnlyOneServer(Kind kind) {
        save(kind, null);

        // Both servers believe that they own the app, and have read the same trigger time.
        server.afterQuery = () -> new Server().schedule(kind);
        server.schedule(kind);

        assertScheduledOnce(kind);
    }

    @ParameterizedTest
    @EnumSource(Kind.class)
    void serversWhichScheduleAtTheSameTimeShareTheWork(Kind kind) throws Exception {
        int count = 20;
        for (int i = 0; i < count; i++) {
            save(kind, null);
        }

        CyclicBarrier start = new CyclicBarrier(2);
        CompletableFuture<?>[] servers = Stream.of(server, new Server()).map(e -> CompletableFuture.runAsync(() -> {
            e.afterQuery = () -> assertDoesNotThrow(() -> start.await(5, TimeUnit.SECONDS));
            e.schedule(kind);
        })).toArray(CompletableFuture[]::new);
        CompletableFuture.allOf(servers).get(20, TimeUnit.SECONDS);
        // whatever failed due to the contention is still due
        server.schedule(kind);

        assertEquals(count, scheduled(kind).size());
        assertEquals(count, definitionsOfInstances(kind).size());
    }

    @ParameterizedTest
    @EnumSource(Kind.class)
    void aChangeOfTheUserIsNotOverwritten(Kind kind) {
        save(kind, null);

        server.afterQuery = () -> disableAndDescribe(kind, "changed by the user");
        server.schedule(kind);

        assertEquals(SwitchableStatus.DISABLE.getV(), statusOf(kind));
        assertEquals("changed by the user", descriptionOf(kind));
        assertEquals(Collections.emptyList(), scheduled(kind));
    }

    @ParameterizedTest
    @EnumSource(Kind.class)
    void theLastTriggerIsScheduledBeforeTheEnd(Kind kind) {
        LifeCycle lifeCycle = new LifeCycle();
        lifeCycle.setEnd(triggerTime + 1);
        save(kind, JSON.toJSONString(lifeCycle));

        server.schedule(kind);
        server.schedule(kind);

        assertEquals(Collections.singletonList(triggerTime), scheduled(kind));
        assertEquals(SwitchableStatus.DISABLE.getV(), statusOf(kind));
    }

    @ParameterizedTest
    @EnumSource(Kind.class)
    void aBrokenDefinitionDoesNotAffectOthers(Kind kind) {
        save(kind, null);
        breakExpression(kind);
        save(kind, null);

        server.schedule(kind);
        server.schedule(kind);

        assertEquals(Collections.singletonList(triggerTime), scheduled(kind));
    }

    @ParameterizedTest
    @EnumSource(Kind.class)
    void anInstanceWhichCanNotBeSavedDoesNotAffectOthers(Kind kind) {
        save(kind, null);
        save(kind, null);

        server.failOnce = kind == Kind.JOB ? InstanceInfoRepository.class : WorkflowInstanceInfoRepository.class;
        server.schedule(kind);
        assertEquals(1, scheduled(kind).size());
        server.schedule(kind);

        assertEquals(2, scheduled(kind).size());
        assertEquals(2, definitionsOfInstances(kind).size());
    }

    @ParameterizedTest
    @EnumSource(Kind.class)
    void aTriggerIsNotRepeatedIfItsDefinitionIsSavedAgain(Kind kind) {
        cron = dailyAt(triggerTime);
        save(kind, null);
        server.schedule(kind);

        // The instance has been created in advance, so the next trigger from now on is the same one.
        server.saveAgain(kind);
        server.schedule(kind);

        assertScheduledOnce(kind);
    }

    @Test
    void aTriggerIsNotRepeatedIfItsJobIsDisabledAndEnabled() {
        cron = dailyAt(triggerTime);
        save(Kind.JOB, null);
        server.schedule(Kind.JOB);

        Long jobId = jobs.findAll().get(0).getId();
        server.jobService.disableJob(jobId);
        server.jobService.enableJob(jobId);
        server.schedule(Kind.JOB);

        assertScheduledOnce(Kind.JOB);
    }

    @ParameterizedTest
    @EnumSource(Kind.class)
    void aTriggerWithoutInstanceIsNotSkippedWhenItsDefinitionIsSavedAgain(Kind kind) {
        cron = dailyAt(triggerTime);
        save(kind, null);

        server.saveAgain(kind);
        assertEquals(triggerTime, nextTriggerTimeOf(kind));
        server.schedule(kind);

        assertScheduledOnce(kind);
    }

    @ParameterizedTest
    @EnumSource(Kind.class)
    void allTriggersWhichHaveBeenScheduledInAdvanceAreSkipped(Kind kind) {
        cron = "0/10 * * * * ?";
        triggerTime = (System.currentTimeMillis() / 10000 + 1) * 10000;
        save(kind, null);
        server.schedule(kind);
        server.schedule(kind);
        assertEquals(Arrays.asList(triggerTime, triggerTime + 10000), scheduled(kind));

        server.saveAgain(kind);

        assertEquals(triggerTime + 20000, nextTriggerTimeOf(kind));
    }

    @ParameterizedTest
    @EnumSource(Kind.class)
    void theLastTriggerIsNotRepeatedEither(Kind kind) {
        cron = dailyAt(triggerTime);
        LifeCycle lifeCycle = new LifeCycle();
        lifeCycle.setEnd(triggerTime + 1);
        save(kind, JSON.toJSONString(lifeCycle));
        server.schedule(kind);

        server.saveAgain(kind);
        server.schedule(kind);

        assertEquals(Collections.singletonList(triggerTime), scheduled(kind));
    }

    @Test
    void theNewSettingsCanBeAppliedAtOnceByCancelingTheInstance() {
        cron = dailyAt(triggerTime);
        save(Kind.JOB, null);
        server.schedule(Kind.JOB);

        InstanceInfoDO canceled = instances.findAll().get(0);
        canceled.setStatus(InstanceStatus.CANCELED.getV());
        instances.saveAndFlush(canceled);
        server.saveAgain(Kind.JOB);
        server.schedule(Kind.JOB);

        assertEquals(Arrays.asList(triggerTime, triggerTime), scheduled(Kind.JOB));
    }

    /**
     * A round is executed every 15 seconds, so shorter intervals need more than one trigger per round. GitHub#572
     */
    @Test
    void aShortDailyIntervalIsNotLimitedByTheIntervalOfTheScheduler() {
        triggerTime = System.currentTimeMillis() + 5000;
        saveDailyInterval(10, "SECONDS");

        server.scheduler.scheduleNormalJob(TimeExpressionType.DAILY_TIME_INTERVAL);

        // Everything which is due within the next 30 seconds.
        assertEquals(Arrays.asList(triggerTime, triggerTime + 10000, triggerTime + 20000), scheduled(Kind.JOB));
        assertEquals(triggerTime + 30000, nextTriggerTimeOf(Kind.JOB));
    }

    @Test
    void theTriggersOfOneRoundAreLimited() {
        triggerTime = System.currentTimeMillis() + 5000;
        saveDailyInterval(1, "MILLISECONDS");

        server.scheduler.scheduleNormalJob(TimeExpressionType.DAILY_TIME_INTERVAL);

        assertEquals(30, scheduled(Kind.JOB).size());
        assertEquals(triggerTime + 30, nextTriggerTimeOf(Kind.JOB));
    }

    @Test
    void theRestOfARoundIsNotScheduledIfTheJobIsChanged() {
        triggerTime = System.currentTimeMillis() + 5000;
        saveDailyInterval(5, "SECONDS");

        // The first write moves the trigger time, the second one saves the instance.
        AtomicLong writes = new AtomicLong();
        server.beforeWrite = () -> {
            if (writes.incrementAndGet() == 3) {
                CompletableFuture.runAsync(() -> disableAndDescribe(Kind.JOB, "changed by the user")).join();
            }
        };
        server.scheduler.scheduleNormalJob(TimeExpressionType.DAILY_TIME_INTERVAL);

        assertEquals(Collections.singletonList(triggerTime), scheduled(Kind.JOB));
        assertEquals(SwitchableStatus.DISABLE.getV(), statusOf(Kind.JOB));
    }

    @Test
    void theSameAppliesToDailyIntervals() {
        saveDailyInterval(1, "HOURS");

        server.readOnly = JobInfoRepository.class;
        server.scheduler.scheduleNormalJob(TimeExpressionType.DAILY_TIME_INTERVAL);
        server.scheduler.scheduleNormalJob(TimeExpressionType.DAILY_TIME_INTERVAL);
        server.readOnly = null;
        server.scheduler.scheduleNormalJob(TimeExpressionType.DAILY_TIME_INTERVAL);

        assertScheduledOnce(Kind.JOB);
    }

    @Test
    void aFailedWriteIsNotMistakenForAnIllegalWorkflow() {
        save(Kind.WORKFLOW, null);

        server.failOnce = WorkflowInstanceInfoRepository.class;
        server.schedule(Kind.WORKFLOW);
        verifyNoInteractions(server.alarms);
        server.schedule(Kind.WORKFLOW);

        assertScheduledOnce(Kind.WORKFLOW);
        assertEquals(WorkflowInstanceStatus.WAITING.getV(), wfInstances.findAll().get(0).getStatus());
    }

    @Test
    void anIllegalWorkflowFailsAndItsUsersAreNotifiedAfterwards() {
        UserInfoDO user = new UserInfoDO();
        user.setPassword("password");
        users.saveAndFlush(user);
        save(Kind.WORKFLOW, null);
        WorkflowInfoDO workflow = workflows.findAll().get(0);
        workflow.setNotifyUserIds(String.valueOf(user.getId()));
        workflows.saveAndFlush(workflow);
        nodes.deleteAll();
        List<Long> savedBeforeAlarm = new ArrayList<>();
        doAnswer(call -> savedBeforeAlarm.add(CompletableFuture.supplyAsync(wfInstances::count).get(5, TimeUnit.SECONDS)))
                .when(server.alarms).alarmFailed(any(), any());

        server.schedule(Kind.WORKFLOW);

        assertScheduledOnce(Kind.WORKFLOW);
        assertEquals(WorkflowInstanceStatus.FAILED.getV(), wfInstances.findAll().get(0).getStatus());
        assertEquals(Collections.singletonList(1L), savedBeforeAlarm);
        // The password is removed from the entity before it is passed to the alarm, but this must not be saved.
        assertEquals("password", users.findById(user.getId()).orElseThrow(AssertionError::new).getPassword());
    }

    @Test
    void aSlowRoundDoesNotPostponeTheDispatch() throws Exception {
        triggerTime = System.currentTimeMillis() + 2000;
        save(Kind.JOB, null);

        // Creating the instances of a round takes longer the more jobs are due.
        server.beforeWrite = () -> assertDoesNotThrow(() -> Thread.sleep(700));
        server.schedule(Kind.JOB);

        long late = server.dispatchedAt.get(10, TimeUnit.SECONDS) - triggerTime;
        assertTrue(late < 600, () -> "late by ms: " + late);
    }

    private static String dailyAt(long time) {
        return new SimpleDateFormat("s m H * * ?").format(new Date(time));
    }

    private void save(Kind kind, String lifeCycle) {
        JobInfoDO job = new JobInfoDO();
        job.setAppId(APP_ID);
        job.setJobName("job");
        job.setExecuteType(ExecuteType.STANDALONE.getV());
        job.setProcessorType(ProcessorType.BUILT_IN.getV());
        job.setProcessorInfo("processor");
        job.setDispatchStrategy(DispatchStrategy.HEALTH_FIRST.getV());
        job.setStatus(SwitchableStatus.ENABLE.getV());
        job.setMaxInstanceNum(0);
        job.setTimeExpressionType(kind == Kind.JOB ? TimeExpressionType.CRON.getV() : TimeExpressionType.WORKFLOW.getV());
        job.setTimeExpression(cron);
        job.setNextTriggerTime(triggerTime);
        job.setLifecycle(lifeCycle);
        jobs.saveAndFlush(job);
        if (kind == Kind.JOB) {
            return;
        }
        WorkflowNodeInfoDO node = new WorkflowNodeInfoDO();
        node.setAppId(APP_ID);
        node.setJobId(job.getId());
        node.setType(WorkflowNodeType.JOB.getCode());
        node.setEnable(true);
        node.setSkipWhenFailed(false);
        node.setGmtCreate(new Date());
        node.setGmtModified(new Date());
        nodes.saveAndFlush(node);
        WorkflowInfoDO workflow = new WorkflowInfoDO();
        workflow.setAppId(APP_ID);
        workflow.setWfName("workflow");
        workflow.setStatus(SwitchableStatus.ENABLE.getV());
        workflow.setMaxWfInstanceNum(0);
        workflow.setTimeExpressionType(TimeExpressionType.CRON.getV());
        workflow.setTimeExpression(cron);
        workflow.setNextTriggerTime(triggerTime);
        workflow.setLifecycle(lifeCycle);
        workflow.setPeDAG(JSON.toJSONString(new PEWorkflowDAG(Collections.singletonList(new PEWorkflowDAG.Node(node.getId())), Collections.emptyList())));
        workflows.saveAndFlush(workflow);
    }

    private void saveDailyInterval(int interval, String unit) {
        save(Kind.JOB, null);
        JobInfoDO job = jobs.findAll().get(0);
        job.setTimeExpressionType(TimeExpressionType.DAILY_TIME_INTERVAL.getV());
        job.setTimeExpression("{\"interval\":" + interval + ",\"intervalUnit\":\"" + unit + "\",\"startTimeOfDay\":\"00:00:00\",\"endTimeOfDay\":\"23:59:59\"}");
        jobs.saveAndFlush(job);
    }

    private void breakExpression(Kind kind) {
        if (kind == Kind.JOB) {
            JobInfoDO job = jobs.findAll().get(0);
            job.setTimeExpression("illegal");
            jobs.saveAndFlush(job);
        } else {
            WorkflowInfoDO workflow = workflows.findAll().get(0);
            workflow.setTimeExpression("illegal");
            workflows.saveAndFlush(workflow);
        }
    }

    private void disableAndDescribe(Kind kind, String description) {
        if (kind == Kind.JOB) {
            JobInfoDO job = jobs.findAll().get(0);
            job.setStatus(SwitchableStatus.DISABLE.getV());
            job.setJobDescription(description);
            jobs.saveAndFlush(job);
        } else {
            WorkflowInfoDO workflow = workflows.findAll().get(0);
            workflow.setStatus(SwitchableStatus.DISABLE.getV());
            workflow.setWfDescription(description);
            workflows.saveAndFlush(workflow);
        }
    }

    private String descriptionOf(Kind kind) {
        return kind == Kind.JOB ? jobs.findAll().get(0).getJobDescription() : workflows.findAll().get(0).getWfDescription();
    }

    private int statusOf(Kind kind) {
        return kind == Kind.JOB ? jobs.findAll().get(0).getStatus() : workflows.findAll().get(0).getStatus();
    }

    private long nextTriggerTimeOf(Kind kind) {
        return kind == Kind.JOB ? jobs.findAll().get(0).getNextTriggerTime() : workflows.findAll().get(0).getNextTriggerTime();
    }

    /**
     * @return the trigger times of all instances
     */
    private List<Long> scheduled(Kind kind) {
        return kind == Kind.JOB
                ? instances.findAll().stream().map(InstanceInfoDO::getExpectedTriggerTime).collect(Collectors.toList())
                : wfInstances.findAll().stream().map(WorkflowInstanceInfoDO::getExpectedTriggerTime).collect(Collectors.toList());
    }

    private Set<Long> definitionsOfInstances(Kind kind) {
        return kind == Kind.JOB
                ? instances.findAll().stream().map(InstanceInfoDO::getJobId).collect(Collectors.toSet())
                : wfInstances.findAll().stream().map(WorkflowInstanceInfoDO::getWorkflowId).collect(Collectors.toSet());
    }

    private void assertScheduledOnce(Kind kind) {
        assertEquals(Collections.singletonList(triggerTime), scheduled(kind));
        assertTrue(nextTriggerTimeOf(kind) > triggerTime, "the next trigger time must be saved");
        if (kind == Kind.JOB) {
            assertEquals(InstanceStatus.WAITING_DISPATCH.getV(), instances.findAll().get(0).getStatus());
        }
    }

    private class Server {

        private final AlarmCenter alarms = mock(AlarmCenter.class);
        private final CompletableFuture<Long> dispatchedAt = new CompletableFuture<>();
        private final PowerScheduleService scheduler;
        private final JobServiceImpl jobService;
        private final WorkflowService workflowService = new WorkflowService();
        /**
         * Every write of this repository fails.
         */
        private Class<?> readOnly;
        /**
         * The next write of this repository fails.
         */
        private Class<?> failOnce;
        private Runnable beforeWrite = () -> {
        };
        /**
         * Runs once after the due jobs or workflows have been read.
         */
        private Runnable afterQuery = () -> {
        };

        private Server() {
            JobInfoRepository jobRepository = repository(JobInfoRepository.class, jobs);
            WorkflowInfoRepository workflowRepository = repository(WorkflowInfoRepository.class, workflows);
            InstanceInfoRepository instanceRepository = repository(InstanceInfoRepository.class, instances);
            WorkflowInstanceInfoRepository wfInstanceRepository = repository(WorkflowInstanceInfoRepository.class, wfInstances);

            TransportService transport = mock(TransportService.class);
            when(transport.defaultProtocol()).thenReturn(new ProtocolInfo());
            AppInfoRepository apps = mock(AppInfoRepository.class);
            when(apps.listAppIdByCurrentServer(any())).thenReturn(Collections.singletonList(APP_ID));
            DispatchService dispatcher = mock(DispatchService.class);
            doAnswer(call -> dispatchedAt.complete(System.currentTimeMillis())).when(dispatcher).dispatch(any(), any(), any(), any());
            IdGenerateService ids = mock(IdGenerateService.class);
            when(ids.allocate()).thenAnswer(call -> IDS.incrementAndGet());

            InstanceService instanceService = new InstanceService(transport, dispatcher, ids, mock(InstanceManager.class), jobRepository, instanceRepository,
                    mock(WorkerClusterQueryService.class), mock(InstanceLogService.class));
            UserService userService = new UserService();
            ReflectionTestUtils.setField(userService, "userInfoRepository", users);
            WorkflowInstanceUpdater updater = new WorkflowInstanceUpdater(transactions, wfInstanceRepository);
            WorkflowInstanceManager workflowInstanceManager = new WorkflowInstanceManager(alarms, ids, jobRepository, userService, workflowRepository, wfInstanceRepository,
                    nodes, instanceRepository, mock(WorkflowNodeHandleService.class), updater);
            TimingStrategyService timing = new TimingStrategyService(Arrays.asList(new CronTimingStrategyHandler(), new DailyTimeIntervalStrategyHandler()));
            jobService = new JobServiceImpl(instanceService, dispatcher, jobRepository, instanceRepository, timing);
            ReflectionTestUtils.setField(workflowService, "workflowInfoRepository", workflowRepository);
            ReflectionTestUtils.setField(workflowService, "workflowNodeInfoRepository", nodes);
            ReflectionTestUtils.setField(workflowService, "workflowInstanceInfoRepository", wfInstanceRepository);
            ReflectionTestUtils.setField(workflowService, "nodeValidateService", mock(NodeValidateService.class));
            ReflectionTestUtils.setField(workflowService, "timingStrategyService", timing);
            scheduler = new PowerScheduleService(transport, dispatcher, instanceService, workflowInstanceManager, apps, jobRepository, workflowRepository, instanceRepository,
                    jobService, timing, updater);
        }

        private void schedule(Kind kind) {
            if (kind == Kind.JOB) {
                scheduler.scheduleNormalJob(TimeExpressionType.CRON);
            } else {
                scheduler.scheduleCronWorkflow();
            }
        }

        /**
         * The user saves the definition without changing anything, except that it is enabled.
         */
        private void saveAgain(Kind kind) {
            if (kind == Kind.JOB) {
                SaveJobInfoRequest request = JobConverter.convertJobInfoDO2SaveJobInfoRequest(jobs.findAll().get(0));
                request.setEnable(true);
                jobService.saveJob(request);
                return;
            }
            WorkflowInfoDO workflow = workflows.findAll().get(0);
            SaveWorkflowRequest request = new SaveWorkflowRequest();
            BeanUtils.copyProperties(workflow, request, "notifyUserIds");
            request.setTimeExpressionType(TimeExpressionType.of(workflow.getTimeExpressionType()));
            request.setLifeCycle(LifeCycle.parse(workflow.getLifecycle()));
            request.setDag(JSON.parseObject(workflow.getPeDAG(), PEWorkflowDAG.class));
            new TransactionTemplate(transactions).execute(status -> workflowService.saveWorkflow(request));
        }

        private <T> T repository(Class<T> type, T real) {
            Answer<?> delegate = delegatesTo(real);
            return mock(type, call -> {
                String method = call.getMethod().getName();
                if (method.startsWith("save") || method.startsWith("update")) {
                    if (type == readOnly || type == failOnce) {
                        failOnce = null;
                        throw new QueryTimeoutException("can't write");
                    }
                    beforeWrite.run();
                }
                Object result = delegate.answer(call);
                if (method.startsWith("findByAppIdInAndStatusAndTimeExpressionType")) {
                    Runnable action = afterQuery;
                    afterQuery = () -> {
                    };
                    action.run();
                }
                return result;
            });
        }
    }
}

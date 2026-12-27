package tech.powerjob.server.core;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.BeanUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.SpringBootConfiguration;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.autoconfigure.domain.EntityScan;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.data.jpa.repository.config.EnableJpaRepositories;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import tech.powerjob.common.SystemInstanceResult;
import tech.powerjob.common.enums.*;
import tech.powerjob.common.request.ServerScheduleJobReq;
import tech.powerjob.common.utils.CommonUtils;
import tech.powerjob.server.common.module.WorkerInfo;
import tech.powerjob.server.core.instance.InstanceManager;
import tech.powerjob.server.core.instance.InstanceMetadataService;
import tech.powerjob.server.core.scheduler.InstanceStatusCheckService;
import tech.powerjob.server.core.workflow.WorkflowInstanceManager;
import tech.powerjob.server.persistence.config.RemoteJpaConfig;
import tech.powerjob.server.persistence.remote.model.AppInfoDO;
import tech.powerjob.server.persistence.remote.model.InstanceInfoDO;
import tech.powerjob.server.persistence.remote.model.JobInfoDO;
import tech.powerjob.server.persistence.remote.repository.*;
import tech.powerjob.server.remote.server.election.AppOwnershipService;
import tech.powerjob.server.remote.server.self.ServerHeartbeatEvent;
import tech.powerjob.server.remote.transporter.ProtocolInfo;
import tech.powerjob.server.remote.transporter.TransportService;
import tech.powerjob.server.remote.worker.WorkerClusterQueryService;
import tech.powerjob.server.remote.worker.selector.TaskTrackerSelectorService;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.AdditionalAnswers.delegatesTo;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

/**
 * Two servers share one database, but each of them only knows the workers which reported to itself.
 *
 * @author Echo009
 * @since 2026/12/26
 */
@DataJpaTest(showSql = false)
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class ServerFailoverTest {

    @SpringBootConfiguration
    @EnableAutoConfiguration
    @EntityScan(RemoteJpaConfig.CORE_PACKAGES)
    @EnableJpaRepositories(RemoteJpaConfig.CORE_PACKAGES)
    static class JpaTestConfig {
    }

    private static final long INSTANCE_ID = 4000L;
    private static final long LONG_AGO = Duration.ofMinutes(10).toMillis();
    private static final long JUST_NOW = Duration.ofSeconds(1).toMillis();

    @Autowired
    private AppInfoRepository apps;
    @Autowired
    private JobInfoRepository jobs;
    @Autowired
    private InstanceInfoRepository instances;

    private final InstanceManager completion = mock(InstanceManager.class);
    private final Server serverA = new Server("server-a:10010");
    private final Server serverB = new Server("server-b:10010");
    private AppInfoDO app;
    private JobInfoDO job;

    @BeforeEach
    void setUp() {
        instances.deleteAll();
        jobs.deleteAll();
        apps.deleteAll();
        serverA.start();
        serverB.start();
        app = new AppInfoDO();
        app.setAppName("app");
        app = apps.saveAndFlush(app);
        serverA.takeOver(LONG_AGO);
        job = new JobInfoDO();
        job.setAppId(app.getId());
        job.setStatus(SwitchableStatus.ENABLE.getV());
        job.setTimeExpressionType(TimeExpressionType.API.getV());
        job.setExecuteType(ExecuteType.STANDALONE.getV());
        job.setProcessorType(ProcessorType.BUILT_IN.getV());
        job.setMaxInstanceNum(0);
        job.setMaxWorkerCount(0);
        job.setConcurrency(1);
        job.setInstanceRetryNum(0);
        job.setTaskRetryNum(0);
        job = jobs.saveAndFlush(job);
    }

    @Test
    void instanceFiredOnFormerOwnerIsLeftToCurrentOwner() {
        saveInstance(InstanceStatus.WAITING_DISPATCH);
        serverB.takeOver(LONG_AGO);
        serverB.workers.add(worker());

        // The timer created before the failover still fires on server A, which has lost all its workers.
        serverA.dispatch();
        assertStatus(InstanceStatus.WAITING_DISPATCH);

        serverB.recoverWaitingDispatch();
        assertStatus(InstanceStatus.WAITING_WORKER_RECEIVE);
        verify(completion, never()).processFinishedInstance(any(), any(), any(), any());
    }

    @Test
    void newOwnerWaitsForWorkersToReportBeforeGivingUp() {
        serverA.takeOver(JUST_NOW);
        assertInstanceWaitsForWorkers();
    }

    @Test
    void restartedServerWaitsForWorkersToReportBeforeGivingUp() {
        serverA.readySince(JUST_NOW);
        assertInstanceWaitsForWorkers();
    }

    private void assertInstanceWaitsForWorkers() {
        saveInstance(InstanceStatus.WAITING_DISPATCH);
        serverA.recoverWaitingDispatch();
        assertStatus(InstanceStatus.WAITING_DISPATCH);

        serverA.workers.add(worker());
        serverA.recoverWaitingDispatch();
        assertStatus(InstanceStatus.WAITING_WORKER_RECEIVE);
        verify(completion, never()).processFinishedInstance(any(), any(), any(), any());
    }

    @Test
    void failoverDuringDispatchIsNotMistakenForMissingWorkers() {
        saveInstance(InstanceStatus.WAITING_DISPATCH);
        serverA.onWorkerLookup = () -> serverB.takeOver(JUST_NOW);

        serverA.dispatch();

        assertStatus(InstanceStatus.WAITING_DISPATCH);
        verify(completion, never()).processFinishedInstance(any(), any(), any(), any());
    }

    @Test
    void stableOwnerStillFailsFastWithoutWorkers() {
        saveInstance(InstanceStatus.WAITING_DISPATCH);
        serverA.dispatch();
        assertFailedFast();
    }

    @Test
    void appWithoutOwnerStillFailsFastWithoutWorkers() {
        app.setCurrentServer(null);
        app = apps.saveAndFlush(app);
        saveInstance(InstanceStatus.WAITING_DISPATCH);
        serverA.dispatch();
        assertFailedFast();
    }

    private void assertFailedFast() {
        assertStatus(InstanceStatus.FAILED);
        assertEquals(SystemInstanceResult.NO_WORKER_AVAILABLE, instances.findByInstanceId(INSTANCE_ID).getResult());
        verify(completion).processFinishedInstance(INSTANCE_ID, null, InstanceStatus.FAILED, SystemInstanceResult.NO_WORKER_AVAILABLE);
    }

    @Test
    void dispatchFailureDoesNotOverwriteConcurrentStatusChange() {
        saveInstance(InstanceStatus.WAITING_DISPATCH);
        serverA.onWorkerLookup = () -> instances.updateStatusAndGmtModifiedByInstanceIdAndOriginStatus(INSTANCE_ID,
                InstanceStatus.WAITING_DISPATCH.getV(), InstanceStatus.CANCELED.getV(), new Date());

        serverA.dispatch();

        assertStatus(InstanceStatus.CANCELED);
        verify(completion, never()).processFinishedInstance(any(), any(), any(), any());
    }

    @ParameterizedTest(name = "restarted={0}: {1} -> {2}")
    @CsvSource({
            "false, WAITING_WORKER_RECEIVE, WAITING_DISPATCH", "true, WAITING_WORKER_RECEIVE, WAITING_DISPATCH",
            "false, RUNNING, FAILED", "true, RUNNING, FAILED"
    })
    void silentInstanceIsNotTimedOutUntilOwnershipIsStable(boolean restarted, InstanceStatus status, InstanceStatus timedOut) {
        saveInstance(status);
        if (restarted) {
            serverA.readySince(JUST_NOW);
        } else {
            serverA.takeOver(JUST_NOW);
        }
        assertNotTimedOutUntilStable(status, timedOut);
    }

    @Test
    void silentFrequentInstanceIsFailedAtOnceToBeRescheduled() {
        // Workers stop their frequent tasks when they can't find any server, so there is nothing left to wait for.
        makeFrequent();
        saveInstance(InstanceStatus.RUNNING);
        serverA.readySince(JUST_NOW);

        serverA.checkSilentInstances();

        assertStatus(InstanceStatus.FAILED);
    }

    @Test
    void silentWorkflowNodeOfFrequentJobStillWaitsForStableOwnership() {
        makeFrequent();
        saveInstance(InstanceStatus.RUNNING);
        makeWorkflowNode();
        serverA.readySince(JUST_NOW);

        serverA.checkSilentInstances();

        assertStatus(InstanceStatus.RUNNING);
    }

    @ParameterizedTest(name = "recovered={0}: {1} -> {2}")
    @CsvSource({
            "false, WAITING_WORKER_RECEIVE, WAITING_DISPATCH", "true, WAITING_WORKER_RECEIVE, WAITING_DISPATCH",
            "false, RUNNING, FAILED", "true, RUNNING, FAILED"
    })
    void instanceIsNotTimedOutAfterItsReportsMayHaveBeenLost(boolean recovered, InstanceStatus status, InstanceStatus timedOut) {
        saveInstance(status);
        serverA.databaseOutage(recovered);
        assertNotTimedOutUntilStable(status, timedOut);
    }

    private void assertNotTimedOutUntilStable(InstanceStatus status, InstanceStatus timedOut) {
        serverA.checkSilentInstances();
        assertStatus(status);

        serverA.readySince(LONG_AGO);
        serverA.takeOver(LONG_AGO);
        serverA.checkSilentInstances();
        assertStatus(timedOut);
    }

    @ParameterizedTest(name = "recovered={0}")
    @ValueSource(booleans = {false, true})
    void frequentInstanceIsNotTimedOutEitherAfterItsReportsMayHaveBeenLost(boolean recovered) {
        // Unlike after a failover or a restart, its worker could still find this server and kept it running.
        makeFrequent();
        saveInstance(InstanceStatus.RUNNING);
        serverA.databaseOutage(recovered);

        serverA.checkSilentInstances();

        assertStatus(InstanceStatus.RUNNING);
    }

    @ParameterizedTest
    @EnumSource(names = {"WAITING_WORKER_RECEIVE", "RUNNING"})
    void instanceDoesNotBecomeOverdueWhileTheCheckIsBlocked(InstanceStatus status) {
        // Reported 58.5s ago, the first query then takes 2s. The first app is queried again because of its silent
        // instance, the last one belongs to the next batch of apps.
        long silent = 1L;
        long nextBatch = 2L;
        saveInstance(silent, job.getId(), status);
        saveInstance(status);
        reportedBefore(INSTANCE_ID, app.getId(), 58_500);
        AppInfoDO lastApp = null;
        for (int i = 0; i < 10; i++) {
            lastApp = new AppInfoDO();
            lastApp.setAppName("app" + i);
            lastApp.setCurrentServer(serverA.address);
            lastApp = apps.saveAndFlush(lastApp);
        }
        saveInstance(nextBatch, job.getId(), status);
        reportedBefore(nextBatch, lastApp.getId(), 58_500);
        serverA.onSilentInstanceQuery = () -> CommonUtils.easySleep(2000);

        serverA.checkSilentInstances();

        assertStatus(status);
        assertEquals(status.getV(), instances.findByInstanceId(nextBatch).getStatus());
        assertNotEquals(status.getV(), instances.findByInstanceId(silent).getStatus());
    }

    private void reportedBefore(long instanceId, long appId, long millis) {
        InstanceInfoDO instance = instances.findByInstanceId(instanceId);
        instance.setAppId(appId);
        instance.setActualTriggerTime(System.currentTimeMillis() - millis);
        instance.setGmtModified(new Date(System.currentTimeMillis() - millis));
        instances.saveAndFlush(instance);
    }

    @Test
    void undispatchableInstanceDoesNotHoldBackOtherInstances() {
        JobInfoDO orphan = new JobInfoDO();
        BeanUtils.copyProperties(job, orphan);
        orphan.setId(null);
        orphan = jobs.saveAndFlush(orphan);
        for (long id = 1; id <= 200; id++) {
            saveInstance(id, orphan.getId(), InstanceStatus.WAITING_DISPATCH);
        }
        saveInstance(InstanceStatus.WAITING_DISPATCH);
        serverA.takeOver(JUST_NOW);
        serverA.workers.add(worker());
        serverA.jobWithoutWorker = orphan.getId();

        serverA.recoverWaitingDispatch();

        assertStatus(InstanceStatus.WAITING_WORKER_RECEIVE);
        assertEquals(InstanceStatus.WAITING_DISPATCH.getV(), instances.findByInstanceId(1L).getStatus());
    }

    @Test
    void recoveredWorkflowNodeIsNotDispatchedAsFrequentJob() {
        makeFrequent();
        saveInstance(InstanceStatus.WAITING_DISPATCH);
        makeWorkflowNode();
        serverA.workers.add(worker());

        serverA.recoverWaitingDispatch();

        ArgumentCaptor<ServerScheduleJobReq> request = ArgumentCaptor.forClass(ServerScheduleJobReq.class);
        verify(serverA.transport).tell(any(), any(), request.capture());
        assertEquals(TimeExpressionType.WORKFLOW.name(), request.getValue().getTimeExpressionType());
    }

    private void makeFrequent() {
        job.setTimeExpressionType(TimeExpressionType.FIXED_RATE.getV());
        job = jobs.saveAndFlush(job);
    }

    private void makeWorkflowNode() {
        InstanceInfoDO node = instances.findByInstanceId(INSTANCE_ID);
        node.setWfInstanceId(50L);
        instances.saveAndFlush(node);
    }

    private void saveInstance(InstanceStatus status) {
        saveInstance(INSTANCE_ID, job.getId(), status);
    }

    private void saveInstance(long instanceId, long jobId, InstanceStatus status) {
        Date longAgo = new Date(System.currentTimeMillis() - LONG_AGO);
        InstanceInfoDO instance = new InstanceInfoDO();
        instance.setAppId(app.getId());
        instance.setJobId(jobId);
        instance.setInstanceId(instanceId);
        instance.setStatus(status.getV());
        instance.setRunningTimes(status == InstanceStatus.RUNNING ? 1L : 0L);
        instance.setExpectedTriggerTime(longAgo.getTime());
        instance.setActualTriggerTime(longAgo.getTime());
        instance.setGmtModified(longAgo);
        instances.saveAndFlush(instance);
    }

    private void assertStatus(InstanceStatus expected) {
        assertEquals(expected, InstanceStatus.of(instances.findByInstanceId(INSTANCE_ID).getStatus()));
    }

    private static WorkerInfo worker() {
        WorkerInfo worker = new WorkerInfo();
        worker.setAddress("worker:27777");
        worker.setProtocol("HTTP");
        return worker;
    }

    private class Server {

        private final String address;
        private final List<WorkerInfo> workers = new ArrayList<>();
        private Runnable onWorkerLookup = () -> {
        };
        private Runnable onSilentInstanceQuery = () -> {
        };
        private Long jobWithoutWorker;
        private final TransportService transport = mock(TransportService.class);
        private AppOwnershipService ownership;
        private DispatchService dispatcher;
        private InstanceStatusCheckService checker;

        private Server(String address) {
            this.address = address;
        }

        private void start() {
            ProtocolInfo protocol = new ProtocolInfo();
            protocol.setAddress(address);
            when(transport.defaultProtocol()).thenReturn(protocol);
            WorkerClusterQueryService cluster = mock(WorkerClusterQueryService.class);
            when(cluster.geAvailableWorkers(any())).thenAnswer(call -> {
                boolean noSuitableWorker = call.<JobInfoDO>getArgument(0).getId().equals(jobWithoutWorker);
                List<WorkerInfo> reported = noSuitableWorker ? new ArrayList<>() : new ArrayList<>(workers);
                onWorkerLookup.run();
                return reported;
            });
            TaskTrackerSelectorService selector = mock(TaskTrackerSelectorService.class);
            when(selector.select(any(), any(), any())).thenAnswer(call -> call.<List<WorkerInfo>>getArgument(2).get(0));
            ownership = new AppOwnershipService(transport, apps);
            readySince(LONG_AGO);
            dispatcher = new DispatchService(transport, cluster, completion, mock(InstanceMetadataService.class), instances, ownership, selector);
            InstanceInfoRepository queried = mock(InstanceInfoRepository.class, delegatesTo(instances));
            doAnswer(call -> afterFirstQuery(instances.selectBriefInfoByAppIdInAndStatusAndGmtModifiedBefore(call.getArgument(0), call.getArgument(1), call.getArgument(2), call.getArgument(3))))
                    .when(queried).selectBriefInfoByAppIdInAndStatusAndGmtModifiedBefore(any(), anyInt(), any(), any());
            doAnswer(call -> afterFirstQuery(instances.selectBriefInfoByAppIdInAndStatusAndActualTriggerTimeLessThan(call.getArgument(0), call.getArgument(1), call.getArgument(2), call.getArgument(3))))
                    .when(queried).selectBriefInfoByAppIdInAndStatusAndActualTriggerTimeLessThan(any(), anyInt(), anyLong(), any());
            checker = new InstanceStatusCheckService(transport, dispatcher, completion, mock(WorkflowInstanceManager.class), ownership,
                    apps, jobs, queried, mock(WorkflowInfoRepository.class), mock(WorkflowInstanceInfoRepository.class));
        }

        private <T> List<T> afterFirstQuery(List<T> found) {
            if (!found.isEmpty()) {
                Runnable action = onSilentInstanceQuery;
                onSilentInstanceQuery = () -> {
                };
                action.run();
            }
            return found;
        }

        private void readySince(long millisAgo) {
            ownership.onApplicationReady();
            ReflectionTestUtils.setField(ownership, "readyTime", System.currentTimeMillis() - millisAgo);
            ReflectionTestUtils.setField(ownership, "recoveredTime", 0L);
        }

        private void databaseOutage(boolean recovered) {
            ownership.onHeartbeat(new ServerHeartbeatEvent(System.currentTimeMillis() - LONG_AGO));
            if (recovered) {
                ownership.onHeartbeat(new ServerHeartbeatEvent(System.currentTimeMillis()));
            }
        }

        private void takeOver(long millisAgo) {
            ownership.onTakeover(app.getId(), System.currentTimeMillis() - millisAgo);
            app.setCurrentServer(address);
            app = apps.saveAndFlush(app);
        }

        private void dispatch() {
            dispatcher.dispatch(job, INSTANCE_ID, Optional.empty(), Optional.empty());
        }

        private void checkSilentInstances() {
            assertTimeoutPreemptively(Duration.ofSeconds(5), () -> {
                checker.checkWaitingWorkerReceiveInstance();
                checker.checkRunningInstance();
            }, "timeout check must not spin");
        }

        private void recoverWaitingDispatch() {
            assertTimeoutPreemptively(Duration.ofSeconds(5), checker::checkWaitingDispatchInstance, "recovery scan must not spin");
        }
    }
}

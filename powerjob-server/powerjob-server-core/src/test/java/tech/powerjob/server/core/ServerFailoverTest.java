package tech.powerjob.server.core;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.ArgumentCaptor;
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
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

/**
 * Two servers share one database, but each of them only knows the workers which reported to itself.
 *
 * @author Echo009
 * @since 2026-12-26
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

    private static final long INSTANCE_ID = 40L;
    private static final long LONG_AGO = Duration.ofMinutes(10).toMillis();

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
        serverA.owns(LONG_AGO);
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
        serverB.owns(LONG_AGO);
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
        serverA.owns(1000);
        assertInstanceWaitsForWorkers();
    }

    @Test
    void restartedServerWaitsForWorkersToReportBeforeGivingUp() {
        serverA.readySince(1000);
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
        serverA.onWorkerLookup = () -> serverB.owns(0);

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
            serverA.readySince(1000);
        } else {
            serverA.owns(1000);
        }
        serverA.checkSilentInstances();
        assertStatus(status);

        serverA.readySince(LONG_AGO);
        serverA.owns(LONG_AGO);
        serverA.checkSilentInstances();
        assertStatus(timedOut);
    }

    @Test
    void recoveredWorkflowNodeIsNotDispatchedAsFrequentJob() {
        job.setTimeExpressionType(TimeExpressionType.FIXED_RATE.getV());
        job = jobs.saveAndFlush(job);
        saveInstance(InstanceStatus.WAITING_DISPATCH);
        InstanceInfoDO node = instances.findByInstanceId(INSTANCE_ID);
        node.setWfInstanceId(50L);
        instances.saveAndFlush(node);
        serverA.workers.add(worker());

        serverA.recoverWaitingDispatch();

        ArgumentCaptor<ServerScheduleJobReq> request = ArgumentCaptor.forClass(ServerScheduleJobReq.class);
        verify(serverA.transport).tell(any(), any(), request.capture());
        assertEquals(TimeExpressionType.WORKFLOW.name(), request.getValue().getTimeExpressionType());
    }

    private void saveInstance(InstanceStatus status) {
        Date longAgo = new Date(System.currentTimeMillis() - LONG_AGO);
        InstanceInfoDO instance = new InstanceInfoDO();
        instance.setAppId(app.getId());
        instance.setJobId(job.getId());
        instance.setInstanceId(INSTANCE_ID);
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
                List<WorkerInfo> reported = new ArrayList<>(workers);
                onWorkerLookup.run();
                return reported;
            });
            TaskTrackerSelectorService selector = mock(TaskTrackerSelectorService.class);
            when(selector.select(any(), any(), any())).thenAnswer(call -> call.<List<WorkerInfo>>getArgument(2).get(0));
            ownership = new AppOwnershipService(transport, apps);
            readySince(LONG_AGO);
            dispatcher = new DispatchService(transport, cluster, completion, mock(InstanceMetadataService.class), instances, ownership, selector);
            checker = new InstanceStatusCheckService(transport, dispatcher, completion, mock(WorkflowInstanceManager.class), ownership,
                    apps, jobs, instances, mock(WorkflowInfoRepository.class), mock(WorkflowInstanceInfoRepository.class));
        }

        private void readySince(long millisAgo) {
            ReflectionTestUtils.setField(ownership, "readyTime", System.currentTimeMillis() - millisAgo);
        }

        private void owns(long sinceMillisAgo) {
            ownership.onTakeover(app.getId(), System.currentTimeMillis() - sinceMillisAgo);
            app.setCurrentServer(address);
            app = apps.saveAndFlush(app);
        }

        private void dispatch() {
            dispatcher.dispatch(job, INSTANCE_ID, Optional.empty(), Optional.empty());
        }

        private void checkSilentInstances() {
            checker.checkWaitingWorkerReceiveInstance();
            checker.checkRunningInstance();
        }

        private void recoverWaitingDispatch() {
            assertTimeoutPreemptively(Duration.ofSeconds(5), checker::checkWaitingDispatchInstance, "recovery scan must not spin");
        }
    }
}

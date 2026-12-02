package tech.powerjob.server.core;

import com.alibaba.fastjson.JSON;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;
import org.springframework.transaction.support.TransactionTemplate;
import tech.powerjob.common.SystemInstanceResult;
import tech.powerjob.common.enums.ExecuteType;
import tech.powerjob.common.enums.InstanceStatus;
import tech.powerjob.common.enums.ProcessorType;
import tech.powerjob.common.enums.SwitchableStatus;
import tech.powerjob.common.enums.TimeExpressionType;
import tech.powerjob.common.enums.WorkflowInstanceStatus;
import tech.powerjob.common.enums.WorkflowNodeType;
import tech.powerjob.common.model.PEWorkflowDAG;
import tech.powerjob.common.request.ServerScheduleJobReq;
import tech.powerjob.common.request.WorkerHeartbeat;
import tech.powerjob.server.common.module.WorkerInfo;
import tech.powerjob.server.core.alarm.AlarmCenter;
import tech.powerjob.server.core.instance.InstanceManager;
import tech.powerjob.server.core.instance.InstanceMetadataService;
import tech.powerjob.server.core.instance.InstanceService;
import tech.powerjob.server.core.scheduler.InstanceStatusCheckService;
import tech.powerjob.server.core.scheduler.PowerScheduleService;
import tech.powerjob.server.core.scheduler.TimingStrategyService;
import tech.powerjob.server.core.service.JobService;
import tech.powerjob.server.core.service.UserService;
import tech.powerjob.server.core.service.WorkflowNodeHandleService;
import tech.powerjob.server.core.uid.IdGenerateService;
import tech.powerjob.server.core.workflow.WorkflowInstanceManager;
import tech.powerjob.server.persistence.remote.model.InstanceInfoDO;
import tech.powerjob.server.persistence.remote.model.JobInfoDO;
import tech.powerjob.server.persistence.remote.model.WorkflowInfoDO;
import tech.powerjob.server.persistence.remote.model.WorkflowInstanceInfoDO;
import tech.powerjob.server.persistence.remote.repository.AppInfoRepository;
import tech.powerjob.server.persistence.remote.repository.InstanceInfoRepository;
import tech.powerjob.server.persistence.remote.repository.JobInfoRepository;
import tech.powerjob.server.persistence.remote.repository.WorkflowInfoRepository;
import tech.powerjob.server.persistence.remote.repository.WorkflowInstanceInfoRepository;
import tech.powerjob.server.persistence.remote.repository.WorkflowNodeInfoRepository;
import tech.powerjob.server.remote.transporter.ProtocolInfo;
import tech.powerjob.server.remote.transporter.TransportService;
import tech.powerjob.server.remote.worker.WorkerClusterManagerService;
import tech.powerjob.server.remote.worker.WorkerClusterQueryService;
import tech.powerjob.server.remote.worker.selector.TaskTrackerSelectorService;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * Tests for delayed task / workflow behavior after primary server failover.
 *
 * @author Echo009
 * @since 2026-12-02
 */
class DelayedFailoverDispatchTest {

    @AfterEach
    void tearDown() {
        WorkerClusterManagerService.clean(Collections.emptyList());
    }

    @Test
    void nonOwnerServerSkipsDelayedDispatchAndAllowsNewOwnerRecovery() {
        InstanceInfoRepository instances = mock(InstanceInfoRepository.class);
        JobInfoRepository jobs = mock(JobInfoRepository.class);
        AppInfoRepository apps = mock(AppInfoRepository.class);
        InstanceManager instanceManager = mock(InstanceManager.class);
        InstanceMetadataService metadata = mock(InstanceMetadataService.class);
        TaskTrackerSelectorService selector = mock(TaskTrackerSelectorService.class);

        TransportService oldServerTransport = mock(TransportService.class);
        ProtocolInfo oldProtocol = protocol("server-a:10010");
        when(oldServerTransport.defaultProtocol()).thenReturn(oldProtocol);
        WorkerClusterQueryService oldWorkers = mock(WorkerClusterQueryService.class);
        when(oldWorkers.geAvailableWorkers(any())).thenReturn(Collections.emptyList());

        TransportService newServerTransport = mock(TransportService.class);
        ProtocolInfo newProtocol = protocol("server-b:10010");
        when(newServerTransport.defaultProtocol()).thenReturn(newProtocol);
        WorkerClusterQueryService newWorkers = mock(WorkerClusterQueryService.class);
        WorkerInfo activeWorker = new WorkerInfo();
        activeWorker.setAddress("worker-1:27777");
        activeWorker.setProtocol("HTTP");
        when(newWorkers.geAvailableWorkers(any())).thenReturn(Collections.singletonList(activeWorker));
        when(selector.select(any(), any(), anyList())).thenReturn(activeWorker);

        JobInfoDO job = buildJob(10L, 30L);
        InstanceInfoDO instance = buildWaitingInstance(10L, 30L, 40L);
        when(instances.findByInstanceId(40L)).thenReturn(instance);
        when(apps.findCurrentServerById(10L)).thenReturn(Optional.of("server-b:10010"));

        // Old server fires delayed task from its local time wheel after ownership moved to server-b.
        DispatchService oldDispatcher = new DispatchService(oldServerTransport, oldWorkers, instanceManager, metadata, instances, apps, selector);
        oldDispatcher.dispatch(job, 40L, Optional.empty(), Optional.empty());

        assertEquals(InstanceStatus.WAITING_DISPATCH.getV(), instance.getStatus());
        verify(instances, never()).update4TriggerFailed(anyLong(), anyInt(), anyLong(), anyLong(), anyString(), anyString(), any());
        verify(instanceManager, never()).processFinishedInstance(anyLong(), any(), any(), any());
        verify(oldServerTransport, never()).tell(anyString(), any(), any());

        // New owner's InstanceStatusCheckService scans the overdue WAITING_DISPATCH instance and dispatches it.
        when(apps.listAppIdByCurrentServer("server-b:10010")).thenReturn(Collections.singletonList(10L));
        when(instances.findAllByAppIdInAndStatusAndExpectedTriggerTimeLessThan(eq(Collections.singletonList(10L)),
                eq(InstanceStatus.WAITING_DISPATCH.getV()), anyLong(), any()))
                .thenReturn(Collections.singletonList(instance), Collections.emptyList());
        when(jobs.findByIdIn(any())).thenReturn(Collections.singletonList(job));
        when(instances.update4TriggerSucceed(eq(40L), eq(InstanceStatus.WAITING_WORKER_RECEIVE.getV()), anyLong(),
                eq(activeWorker.getAddress()), any(), eq(InstanceStatus.WAITING_DISPATCH.getV())))
                .thenAnswer(call -> {
                    instance.setStatus(call.getArgument(1));
                    instance.setTaskTrackerAddress(call.getArgument(3));
                    return 1;
                });

        DispatchService newDispatcher = new DispatchService(newServerTransport, newWorkers, instanceManager, metadata, instances, apps, selector);
        InstanceStatusCheckService checker = new InstanceStatusCheckService(newServerTransport, newDispatcher, instanceManager,
                mock(WorkflowInstanceManager.class), apps, jobs, instances,
                mock(WorkflowInfoRepository.class), mock(WorkflowInstanceInfoRepository.class));

        checker.checkWaitingDispatchInstance();

        assertEquals(InstanceStatus.WAITING_WORKER_RECEIVE.getV(), instance.getStatus());
        ArgumentCaptor<ServerScheduleJobReq> reqCaptor = ArgumentCaptor.forClass(ServerScheduleJobReq.class);
        verify(newServerTransport).tell(eq("HTTP"), any(), reqCaptor.capture());
        assertEquals(40L, reqCaptor.getValue().getInstanceId());
    }

    @Test
    void nonOwnerServerSkipsEvenWhenStaleWorkerCacheOrMaxInstanceLimitMatches() {
        InstanceInfoRepository instances = mock(InstanceInfoRepository.class);
        AppInfoRepository apps = mock(AppInfoRepository.class);
        InstanceManager instanceManager = mock(InstanceManager.class);
        TransportService transport = mock(TransportService.class);
        WorkerClusterQueryService workers = mock(WorkerClusterQueryService.class);

        when(transport.defaultProtocol()).thenReturn(protocol("server-a:10010"));
        when(apps.findCurrentServerById(10L)).thenReturn(Optional.of("server-b:10010"));
        when(instances.countByJobIdAndStatusIn(eq(30L), anyList())).thenReturn(1L);
        WorkerInfo staleWorker = new WorkerInfo();
        staleWorker.setAddress("worker-1:27777");
        when(workers.geAvailableWorkers(any())).thenReturn(Collections.singletonList(staleWorker));

        JobInfoDO job = buildJob(10L, 30L);
        job.setMaxInstanceNum(1);
        InstanceInfoDO instance = buildWaitingInstance(10L, 30L, 40L);
        when(instances.findByInstanceId(40L)).thenReturn(instance);

        DispatchService dispatcher = new DispatchService(transport, workers, instanceManager, mock(InstanceMetadataService.class),
                instances, apps, mock(TaskTrackerSelectorService.class));
        dispatcher.dispatch(job, 40L, Optional.empty(), Optional.empty());

        assertEquals(InstanceStatus.WAITING_DISPATCH.getV(), instance.getStatus());
        verify(instances, never()).countByJobIdAndStatusIn(anyLong(), anyList());
        verify(instances, never()).update4TriggerFailed(anyLong(), anyInt(), anyLong(), anyLong(), anyString(), anyString(), any());
        verify(instanceManager, never()).processFinishedInstance(anyLong(), any(), any(), any());
        verifyNoInteractions(workers);
    }

    @Test
    void ownerOrUnassignedAppStillFailsFastWhenNoWorkerAvailable() {
        InstanceInfoRepository instances = mock(InstanceInfoRepository.class);
        AppInfoRepository apps = mock(AppInfoRepository.class);
        InstanceManager instanceManager = mock(InstanceManager.class);
        TransportService transport = mock(TransportService.class);
        WorkerClusterQueryService workers = mock(WorkerClusterQueryService.class);

        when(transport.defaultProtocol()).thenReturn(protocol("server-a:10010"));
        when(workers.geAvailableWorkers(any())).thenReturn(Collections.emptyList());

        JobInfoDO job = buildJob(10L, 30L);
        InstanceInfoDO instance = buildWaitingInstance(10L, 30L, 40L);
        when(instances.findByInstanceId(40L)).thenReturn(instance);

        // Case 1: local server is the owner
        when(apps.findCurrentServerById(10L)).thenReturn(Optional.of("server-a:10010"));
        when(instances.update4TriggerFailedIfOwner(eq(40L), eq(InstanceStatus.FAILED.getV()),
                anyLong(), anyLong(), anyString(), eq(SystemInstanceResult.NO_WORKER_AVAILABLE), any(),
                eq(InstanceStatus.WAITING_DISPATCH.getV()), eq("server-a:10010"))).thenReturn(1);
        DispatchService dispatcher = new DispatchService(transport, workers, instanceManager, mock(InstanceMetadataService.class),
                instances, apps, mock(TaskTrackerSelectorService.class));
        dispatcher.dispatch(job, 40L, Optional.empty(), Optional.empty());

        // Case 2: app has no owner assigned yet
        when(apps.findCurrentServerById(10L)).thenReturn(Optional.empty());
        dispatcher.dispatch(job, 40L, Optional.empty(), Optional.empty());

        verify(instances, times(2)).update4TriggerFailedIfOwner(eq(40L), eq(InstanceStatus.FAILED.getV()),
                anyLong(), anyLong(), anyString(), eq(SystemInstanceResult.NO_WORKER_AVAILABLE), any(),
                eq(InstanceStatus.WAITING_DISPATCH.getV()), eq("server-a:10010"));
        verify(instanceManager, times(2)).processFinishedInstance(40L, null, InstanceStatus.FAILED, SystemInstanceResult.NO_WORKER_AVAILABLE);
    }

    @Test
    void failureFencePreventsTerminalSideEffectsAfterMidDispatchFailover() {
        InstanceInfoRepository instances = mock(InstanceInfoRepository.class);
        AppInfoRepository apps = mock(AppInfoRepository.class);
        InstanceManager instanceManager = mock(InstanceManager.class);
        TransportService transport = mock(TransportService.class);
        WorkerClusterQueryService workers = mock(WorkerClusterQueryService.class);

        when(transport.defaultProtocol()).thenReturn(protocol("server-a:10010"));
        // Pre-check still sees server-a, then ownership flips before DB failure write executes.
        when(apps.findCurrentServerById(10L)).thenReturn(Optional.of("server-a:10010"));
        when(workers.geAvailableWorkers(any())).thenReturn(Collections.emptyList());
        when(instances.update4TriggerFailedIfOwner(eq(40L), eq(InstanceStatus.FAILED.getV()),
                anyLong(), anyLong(), anyString(), eq(SystemInstanceResult.NO_WORKER_AVAILABLE), any(),
                eq(InstanceStatus.WAITING_DISPATCH.getV()), eq("server-a:10010"))).thenReturn(0);

        JobInfoDO job = buildJob(10L, 30L);
        InstanceInfoDO instance = buildWaitingInstance(10L, 30L, 40L);
        when(instances.findByInstanceId(40L)).thenReturn(instance);

        DispatchService dispatcher = new DispatchService(transport, workers, instanceManager, mock(InstanceMetadataService.class),
                instances, apps, mock(TaskTrackerSelectorService.class));
        dispatcher.dispatch(job, 40L, Optional.empty(), Optional.empty());

        verify(instances).update4TriggerFailedIfOwner(eq(40L), eq(InstanceStatus.FAILED.getV()),
                anyLong(), anyLong(), anyString(), eq(SystemInstanceResult.NO_WORKER_AVAILABLE), any(),
                eq(InstanceStatus.WAITING_DISPATCH.getV()), eq("server-a:10010"));
        verify(instanceManager, never()).processFinishedInstance(anyLong(), any(), any(), any());
    }

    @Test
    void cleanDataRemovesStaleWorkerCacheEvenWhenServerOwnsZeroApps() {
        WorkerHeartbeat heartbeat = new WorkerHeartbeat();
        heartbeat.setAppId(10L);
        heartbeat.setAppName("app-10");
        heartbeat.setWorkerAddress("worker-1:27777");
        heartbeat.setHeartbeatTime(System.currentTimeMillis());
        heartbeat.setProtocol("HTTP");
        WorkerClusterManagerService.updateStatus(heartbeat);

        WorkerClusterQueryService queryService = new WorkerClusterQueryService(Collections.emptyList());
        assertFalse(queryService.getAppId2ClusterStatus().isEmpty());

        TransportService transport = mock(TransportService.class);
        when(transport.defaultProtocol()).thenReturn(protocol("server-a:10010"));
        AppInfoRepository apps = mock(AppInfoRepository.class);
        when(apps.listAppIdByCurrentServer("server-a:10010")).thenReturn(Collections.emptyList());

        PowerScheduleService scheduleService = new PowerScheduleService(transport, mock(DispatchService.class),
                mock(InstanceService.class), mock(WorkflowInstanceManager.class), apps,
                mock(JobInfoRepository.class), mock(WorkflowInfoRepository.class),
                mock(InstanceInfoRepository.class), mock(JobService.class), mock(TimingStrategyService.class));

        scheduleService.cleanData();

        assertTrue(queryService.getAppId2ClusterStatus().isEmpty());
    }

    @Test
    void nonOwnerServerSkipsStartingDelayedWorkflowInstance() {
        AppInfoRepository apps = mock(AppInfoRepository.class);
        WorkflowInstanceInfoRepository wfInstances = mock(WorkflowInstanceInfoRepository.class);
        WorkflowNodeHandleService nodeHandleService = mock(WorkflowNodeHandleService.class);
        TransportService transport = mock(TransportService.class);

        when(transport.defaultProtocol()).thenReturn(protocol("server-a:10010"));
        when(apps.findCurrentServerById(10L)).thenReturn(Optional.of("server-b:10010"));

        WorkflowInfoDO wfInfo = new WorkflowInfoDO();
        wfInfo.setId(50L);
        wfInfo.setAppId(10L);
        wfInfo.setMaxWfInstanceNum(0);

        WorkflowInstanceInfoDO wfInstance = new WorkflowInstanceInfoDO();
        wfInstance.setWfInstanceId(500L);
        wfInstance.setWorkflowId(50L);
        wfInstance.setAppId(10L);
        wfInstance.setStatus(WorkflowInstanceStatus.WAITING.getV());
        when(wfInstances.findByWfInstanceId(500L)).thenReturn(Optional.of(wfInstance));

        WorkflowInstanceManager manager = new WorkflowInstanceManager(mock(AlarmCenter.class), mock(IdGenerateService.class),
                apps, mock(JobInfoRepository.class), mock(UserService.class), mock(WorkflowInfoRepository.class),
                wfInstances, mock(WorkflowNodeInfoRepository.class), nodeHandleService);
        manager.setTransportService(transport);

        boolean started = manager.start(wfInfo, 500L);

        assertFalse(started);
        assertEquals(WorkflowInstanceStatus.WAITING.getV(), wfInstance.getStatus());
        verifyNoInteractions(nodeHandleService);
        verify(wfInstances, never()).saveAndFlush(any());
    }

    @Test
    void checkWaitingDispatchDoesNotSpinWhenOwnershipChangesMidScan() {
        InstanceInfoRepository instances = mock(InstanceInfoRepository.class);
        JobInfoRepository jobs = mock(JobInfoRepository.class);
        AppInfoRepository apps = mock(AppInfoRepository.class);
        InstanceManager instanceManager = mock(InstanceManager.class);
        TransportService transport = mock(TransportService.class);
        WorkerClusterQueryService workers = mock(WorkerClusterQueryService.class);

        when(transport.defaultProtocol()).thenReturn(protocol("server-a:10010"));
        when(apps.listAppIdByCurrentServer("server-a:10010")).thenReturn(Collections.singletonList(10L));
        // Simulate DB read lag on checker's pre-check (first call sees server-a), then dispatch & post-check see server-b.
        when(apps.findCurrentServerById(10L)).thenReturn(Optional.of("server-a:10010"), Optional.of("server-b:10010"));

        JobInfoDO job = buildJob(10L, 30L);
        InstanceInfoDO instance = buildWaitingInstance(10L, 30L, 40L);
        when(instances.findByInstanceId(40L)).thenReturn(instance);
        when(jobs.findByIdIn(any())).thenReturn(Collections.singletonList(job));
        List<List<Long>> queriedAppIdSnapshots = new ArrayList<>();
        when(instances.findAllByAppIdInAndStatusAndExpectedTriggerTimeLessThan(eq(Collections.singletonList(10L)),
                eq(InstanceStatus.WAITING_DISPATCH.getV()), anyLong(), any()))
                .thenAnswer(call -> {
                    queriedAppIdSnapshots.add(new ArrayList<>(call.getArgument(0)));
                    return Collections.singletonList(instance);
                });

        DispatchService dispatcher = new DispatchService(transport, workers, instanceManager, mock(InstanceMetadataService.class),
                instances, apps, mock(TaskTrackerSelectorService.class));
        InstanceStatusCheckService checker = new InstanceStatusCheckService(transport, dispatcher, instanceManager,
                mock(WorkflowInstanceManager.class), apps, jobs, instances,
                mock(WorkflowInfoRepository.class), mock(WorkflowInstanceInfoRepository.class));

        assertTimeoutPreemptively(Duration.ofSeconds(2), checker::checkWaitingDispatchInstance);

        assertEquals(InstanceStatus.WAITING_DISPATCH.getV(), instance.getStatus());
        assertEquals(1, queriedAppIdSnapshots.size());
        assertEquals(Collections.singletonList(10L), queriedAppIdSnapshots.get(0));
        verify(instances, times(1)).findAllByAppIdInAndStatusAndExpectedTriggerTimeLessThan(
                anyList(), eq(InstanceStatus.WAITING_DISPATCH.getV()), anyLong(), any());
        verify(instances, never()).update4TriggerFailed(anyLong(), anyInt(), anyLong(), anyLong(), anyString(), anyString(), any());
    }

    @Test
    void checkWaitingDispatchProgressGuardStopsSpinEvenWithPersistentReadLag() {
        InstanceInfoRepository instances = mock(InstanceInfoRepository.class);
        JobInfoRepository jobs = mock(JobInfoRepository.class);
        AppInfoRepository apps = mock(AppInfoRepository.class);
        InstanceManager instanceManager = mock(InstanceManager.class);
        TransportService transport = mock(TransportService.class);
        WorkerClusterQueryService workers = mock(WorkerClusterQueryService.class);

        when(transport.defaultProtocol()).thenReturn(protocol("server-a:10010"));
        when(apps.listAppIdByCurrentServer("server-a:10010")).thenReturn(Collections.singletonList(10L));
        // Checker pre-check & post-check still see server-a, while dispatch sees server-b (DB state remains WAITING_DISPATCH).
        when(apps.findCurrentServerById(10L)).thenReturn(
                Optional.of("server-a:10010"),
                Optional.of("server-b:10010"),
                Optional.of("server-a:10010"),
                Optional.of("server-a:10010"));

        JobInfoDO job = buildJob(10L, 30L);
        InstanceInfoDO instance = buildWaitingInstance(10L, 30L, 40L);
        when(instances.findByInstanceId(40L)).thenReturn(instance);
        when(jobs.findByIdIn(any())).thenReturn(Collections.singletonList(job));
        List<List<Long>> queriedAppIdSnapshots = new ArrayList<>();
        when(instances.findAllByAppIdInAndStatusAndExpectedTriggerTimeLessThan(eq(Collections.singletonList(10L)),
                eq(InstanceStatus.WAITING_DISPATCH.getV()), anyLong(), any()))
                .thenAnswer(call -> {
                    queriedAppIdSnapshots.add(new ArrayList<>(call.getArgument(0)));
                    return Collections.singletonList(instance);
                });

        DispatchService dispatcher = new DispatchService(transport, workers, instanceManager, mock(InstanceMetadataService.class),
                instances, apps, mock(TaskTrackerSelectorService.class));
        InstanceStatusCheckService checker = new InstanceStatusCheckService(transport, dispatcher, instanceManager,
                mock(WorkflowInstanceManager.class), apps, jobs, instances,
                mock(WorkflowInfoRepository.class), mock(WorkflowInstanceInfoRepository.class));

        assertTimeoutPreemptively(Duration.ofSeconds(2), checker::checkWaitingDispatchInstance);

        assertEquals(InstanceStatus.WAITING_DISPATCH.getV(), instance.getStatus());
        assertEquals(2, queriedAppIdSnapshots.size());
        assertEquals(Collections.singletonList(10L), queriedAppIdSnapshots.get(0));
        assertEquals(Collections.singletonList(10L), queriedAppIdSnapshots.get(1));
        verify(instances, times(2)).findAllByAppIdInAndStatusAndExpectedTriggerTimeLessThan(
                anyList(), eq(InstanceStatus.WAITING_DISPATCH.getV()), anyLong(), any());
        verify(instances, never()).update4TriggerFailed(anyLong(), anyInt(), anyLong(), anyLong(), anyString(), anyString(), any());
    }

    @Test
    void checkWorkflowInstancePropagatesStartReturnValueOnOwnerSwitchAndRecovery() {
        AppInfoRepository apps = mock(AppInfoRepository.class);
        WorkflowInfoRepository workflows = mock(WorkflowInfoRepository.class);
        WorkflowInstanceInfoRepository wfInstances = mock(WorkflowInstanceInfoRepository.class);
        WorkflowNodeHandleService nodeHandleService = mock(WorkflowNodeHandleService.class);

        TransportService oldTransport = mock(TransportService.class);
        when(oldTransport.defaultProtocol()).thenReturn(protocol("server-a:10010"));
        TransportService newTransport = mock(TransportService.class);
        when(newTransport.defaultProtocol()).thenReturn(protocol("server-b:10010"));

        PEWorkflowDAG.Node rootNode = new PEWorkflowDAG.Node()
                .setNodeId(1L)
                .setNodeType(WorkflowNodeType.JOB.getCode())
                .setJobId(30L)
                .setEnable(true)
                .setStatus(InstanceStatus.WAITING_DISPATCH.getV());
        PEWorkflowDAG dag = new PEWorkflowDAG(Collections.singletonList(rootNode), Collections.emptyList());

        WorkflowInfoDO wfInfo = new WorkflowInfoDO();
        wfInfo.setId(50L);
        wfInfo.setAppId(10L);
        wfInfo.setMaxWfInstanceNum(0);

        WorkflowInstanceInfoDO wfInstance = new WorkflowInstanceInfoDO();
        wfInstance.setWfInstanceId(500L);
        wfInstance.setWorkflowId(50L);
        wfInstance.setAppId(10L);
        wfInstance.setStatus(WorkflowInstanceStatus.WAITING.getV());
        wfInstance.setDag(JSON.toJSONString(dag));

        when(workflows.findById(50L)).thenReturn(Optional.of(wfInfo));
        when(wfInstances.findByWfInstanceId(500L)).thenReturn(Optional.of(wfInstance));
        when(wfInstances.findByAppIdInAndStatusAndExpectedTriggerTimeLessThan(eq(Collections.singletonList(10L)),
                eq(WorkflowInstanceStatus.WAITING.getV()), anyLong()))
                .thenReturn(Collections.singletonList(wfInstance));

        // Phase 1: old server queries appId 10, then ownership flips to server-b before start() runs.
        when(apps.listAppIdByCurrentServer("server-a:10010")).thenReturn(Collections.singletonList(10L));
        when(apps.findCurrentServerById(10L)).thenReturn(Optional.of("server-b:10010"));

        WorkflowInstanceManager oldManager = spy(new WorkflowInstanceManager(mock(AlarmCenter.class), mock(IdGenerateService.class),
                apps, mock(JobInfoRepository.class), mock(UserService.class), workflows,
                wfInstances, mock(WorkflowNodeInfoRepository.class), nodeHandleService));
        oldManager.setTransportService(oldTransport);

        InstanceStatusCheckService oldChecker = new InstanceStatusCheckService(oldTransport, mock(DispatchService.class),
                mock(InstanceManager.class), oldManager, apps, mock(JobInfoRepository.class),
                mock(InstanceInfoRepository.class), workflows, wfInstances);

        oldChecker.checkWorkflowInstance();

        verify(oldManager).start(wfInfo, 500L);
        assertEquals(WorkflowInstanceStatus.WAITING.getV(), wfInstance.getStatus());
        verifyNoInteractions(nodeHandleService);

        // Phase 2: new owner server-b restarts the WAITING workflow instance and start() returns true.
        when(apps.listAppIdByCurrentServer("server-b:10010")).thenReturn(Collections.singletonList(10L));
        when(wfInstances.claimStartIfOwner(eq(500L), eq(WorkflowInstanceStatus.WAITING.getV()),
                eq(WorkflowInstanceStatus.RUNNING.getV()), any(), eq("server-b:10010"))).thenReturn(1);
        WorkflowInstanceManager newManager = spy(new WorkflowInstanceManager(mock(AlarmCenter.class), mock(IdGenerateService.class),
                apps, mock(JobInfoRepository.class), mock(UserService.class), workflows,
                wfInstances, mock(WorkflowNodeInfoRepository.class), nodeHandleService));
        newManager.setTransportService(newTransport);

        InstanceStatusCheckService newChecker = new InstanceStatusCheckService(newTransport, mock(DispatchService.class),
                mock(InstanceManager.class), newManager, apps, mock(JobInfoRepository.class),
                mock(InstanceInfoRepository.class), workflows, wfInstances);

        newChecker.checkWorkflowInstance();

        verify(newManager).start(wfInfo, 500L);
        assertEquals(WorkflowInstanceStatus.RUNNING.getV(), wfInstance.getStatus());
        InOrder inOrder = inOrder(nodeHandleService);
        inOrder.verify(nodeHandleService).createTaskNodes(anyList(), any(), same(wfInstance));
        inOrder.verify(nodeHandleService).startTaskNodes(anyList());
    }

    @Test
    void workflowStartCommitsAtomicPrepareBeforeDispatchingAndKeepsWaitingOnDbError() {
        AppInfoRepository apps = mock(AppInfoRepository.class);
        WorkflowInstanceInfoRepository wfInstances = mock(WorkflowInstanceInfoRepository.class);
        WorkflowNodeHandleService nodeHandleService = mock(WorkflowNodeHandleService.class);
        TransportService transport = mock(TransportService.class);

        when(transport.defaultProtocol()).thenReturn(protocol("server-a:10010"));
        when(apps.findCurrentServerById(10L)).thenReturn(Optional.of("server-a:10010"));
        when(wfInstances.claimStartIfOwner(eq(500L), eq(WorkflowInstanceStatus.WAITING.getV()),
                eq(WorkflowInstanceStatus.RUNNING.getV()), any(), eq("server-a:10010"))).thenReturn(1);

        PEWorkflowDAG.Node rootNode = new PEWorkflowDAG.Node()
                .setNodeId(1L)
                .setNodeType(WorkflowNodeType.JOB.getCode())
                .setJobId(30L)
                .setEnable(true)
                .setStatus(InstanceStatus.WAITING_DISPATCH.getV());
        PEWorkflowDAG dag = new PEWorkflowDAG(Collections.singletonList(rootNode), Collections.emptyList());

        WorkflowInfoDO wfInfo = new WorkflowInfoDO();
        wfInfo.setId(50L);
        wfInfo.setAppId(10L);
        wfInfo.setMaxWfInstanceNum(0);

        WorkflowInstanceInfoDO wfInstance = new WorkflowInstanceInfoDO();
        wfInstance.setWfInstanceId(500L);
        wfInstance.setWorkflowId(50L);
        wfInstance.setAppId(10L);
        wfInstance.setStatus(WorkflowInstanceStatus.WAITING.getV());
        wfInstance.setDag(JSON.toJSONString(dag));
        when(wfInstances.findByWfInstanceId(500L)).thenReturn(Optional.of(wfInstance));

        PlatformTransactionManager txManager = mock(PlatformTransactionManager.class);
        when(txManager.getTransaction(any())).thenReturn(new SimpleTransactionStatus());
        TransactionTemplate txTemplate = new TransactionTemplate(txManager);

        WorkflowInstanceManager manager = new WorkflowInstanceManager(mock(AlarmCenter.class), mock(IdGenerateService.class),
                apps, mock(JobInfoRepository.class), mock(UserService.class), mock(WorkflowInfoRepository.class),
                wfInstances, mock(WorkflowNodeInfoRepository.class), nodeHandleService);
        manager.setTransportService(transport);
        manager.setRemoteTransactionTemplate(txTemplate);

        assertTrue(manager.start(wfInfo, 500L));
        InOrder commitOrder = inOrder(nodeHandleService, txManager);
        commitOrder.verify(nodeHandleService).createTaskNodes(anyList(), any(), same(wfInstance));
        commitOrder.verify(txManager).commit(any());
        commitOrder.verify(nodeHandleService).startTaskNodes(anyList());

        // Now simulate DB error inside createTaskNodes: tx rolls back, startTaskNodes is never called, and WAITING is not overwritten with FAILED.
        wfInstance.setStatus(WorkflowInstanceStatus.WAITING.getV());
        doThrow(new DataAccessResourceFailureException("db transient error"))
                .when(nodeHandleService).createTaskNodes(anyList(), any(), same(wfInstance));

        assertFalse(manager.start(wfInfo, 500L));
        verify(txManager).rollback(any());
        verify(nodeHandleService, times(1)).startTaskNodes(anyList());
        verify(wfInstances, never()).saveAndFlush(any());
    }

    @Test
    void workflowStartRollbackFailureSkipsNotificationWhenFencedOut() {
        AppInfoRepository apps = mock(AppInfoRepository.class);
        WorkflowInstanceInfoRepository wfInstances = mock(WorkflowInstanceInfoRepository.class);
        WorkflowNodeHandleService nodeHandleService = mock(WorkflowNodeHandleService.class);
        AlarmCenter alarmCenter = mock(AlarmCenter.class);
        TransportService transport = mock(TransportService.class);

        when(transport.defaultProtocol()).thenReturn(protocol("server-a:10010"));
        when(apps.findCurrentServerById(10L)).thenReturn(Optional.of("server-a:10010"));
        when(wfInstances.claimStartIfOwner(eq(500L), eq(WorkflowInstanceStatus.WAITING.getV()),
                eq(WorkflowInstanceStatus.RUNNING.getV()), any(), eq("server-a:10010"))).thenReturn(1);
        doThrow(new tech.powerjob.common.exception.PowerJobException("invalid node"))
                .when(nodeHandleService).createTaskNodes(anyList(), any(), any());
        // Simulate server-b claiming RUNNING after rollback before server-a's atomic failure fence executes.
        when(wfInstances.failStartIfOwner(eq(500L), eq(WorkflowInstanceStatus.WAITING.getV()),
                eq(WorkflowInstanceStatus.FAILED.getV()), anyString(), anyLong(), any(), eq("server-a:10010")))
                .thenReturn(0);

        PEWorkflowDAG.Node rootNode = new PEWorkflowDAG.Node()
                .setNodeId(1L)
                .setNodeType(WorkflowNodeType.JOB.getCode())
                .setJobId(30L)
                .setEnable(true)
                .setStatus(InstanceStatus.WAITING_DISPATCH.getV());
        PEWorkflowDAG dag = new PEWorkflowDAG(Collections.singletonList(rootNode), Collections.emptyList());

        WorkflowInfoDO wfInfo = new WorkflowInfoDO();
        wfInfo.setId(50L);
        wfInfo.setAppId(10L);
        wfInfo.setMaxWfInstanceNum(0);

        WorkflowInstanceInfoDO wfInstance = new WorkflowInstanceInfoDO();
        wfInstance.setWfInstanceId(500L);
        wfInstance.setWorkflowId(50L);
        wfInstance.setAppId(10L);
        wfInstance.setStatus(WorkflowInstanceStatus.WAITING.getV());
        wfInstance.setDag(JSON.toJSONString(dag));
        when(wfInstances.findByWfInstanceId(500L)).thenReturn(Optional.of(wfInstance));

        WorkflowInstanceManager manager = new WorkflowInstanceManager(alarmCenter, mock(IdGenerateService.class),
                apps, mock(JobInfoRepository.class), mock(UserService.class), mock(WorkflowInfoRepository.class),
                wfInstances, mock(WorkflowNodeInfoRepository.class), nodeHandleService);
        manager.setTransportService(transport);

        assertFalse(manager.start(wfInfo, 500L));
        verify(wfInstances).failStartIfOwner(eq(500L), eq(WorkflowInstanceStatus.WAITING.getV()),
                eq(WorkflowInstanceStatus.FAILED.getV()), eq("invalid node"), anyLong(), any(), eq("server-a:10010"));
        verify(wfInstances, never()).saveAndFlush(any());
        verifyNoInteractions(alarmCenter);
    }

    @Test
    void workflowStartSkipsSideEffectsWhenDatabaseClaimFailsAfterFailover() {
        AppInfoRepository apps = mock(AppInfoRepository.class);
        WorkflowInstanceInfoRepository wfInstances = mock(WorkflowInstanceInfoRepository.class);
        WorkflowNodeHandleService nodeHandleService = mock(WorkflowNodeHandleService.class);
        TransportService transport = mock(TransportService.class);

        when(transport.defaultProtocol()).thenReturn(protocol("server-a:10010"));
        when(apps.findCurrentServerById(10L)).thenReturn(Optional.of("server-a:10010"));
        when(wfInstances.claimStartIfOwner(eq(500L), eq(WorkflowInstanceStatus.WAITING.getV()),
                eq(WorkflowInstanceStatus.RUNNING.getV()), any(), eq("server-a:10010"))).thenReturn(0);

        WorkflowInfoDO wfInfo = new WorkflowInfoDO();
        wfInfo.setId(50L);
        wfInfo.setAppId(10L);
        wfInfo.setMaxWfInstanceNum(0);

        WorkflowInstanceInfoDO wfInstance = new WorkflowInstanceInfoDO();
        wfInstance.setWfInstanceId(500L);
        wfInstance.setWorkflowId(50L);
        wfInstance.setAppId(10L);
        wfInstance.setStatus(WorkflowInstanceStatus.WAITING.getV());
        when(wfInstances.findByWfInstanceId(500L)).thenReturn(Optional.of(wfInstance));

        WorkflowInstanceManager manager = new WorkflowInstanceManager(mock(AlarmCenter.class), mock(IdGenerateService.class),
                apps, mock(JobInfoRepository.class), mock(UserService.class), mock(WorkflowInfoRepository.class),
                wfInstances, mock(WorkflowNodeInfoRepository.class), nodeHandleService);
        manager.setTransportService(transport);

        boolean started = manager.start(wfInfo, 500L);

        assertFalse(started);
        assertEquals(WorkflowInstanceStatus.WAITING.getV(), wfInstance.getStatus());
        verifyNoInteractions(nodeHandleService);
        verify(wfInstances, never()).saveAndFlush(any());
    }

    private static ProtocolInfo protocol(String address) {
        ProtocolInfo protocol = new ProtocolInfo();
        protocol.setAddress(address);
        protocol.setExternalAddress(address);
        protocol.setProtocol("HTTP");
        return protocol;
    }

    private static JobInfoDO buildJob(Long appId, Long jobId) {
        JobInfoDO job = new JobInfoDO();
        job.setId(jobId);
        job.setAppId(appId);
        job.setStatus(SwitchableStatus.ENABLE.getV());
        job.setTimeExpressionType(TimeExpressionType.API.getV());
        job.setExecuteType(ExecuteType.STANDALONE.getV());
        job.setProcessorType(ProcessorType.BUILT_IN.getV());
        job.setMaxInstanceNum(0);
        job.setMaxWorkerCount(0);
        job.setConcurrency(5);
        job.setInstanceRetryNum(0);
        job.setTaskRetryNum(0);
        return job;
    }

    private static InstanceInfoDO buildWaitingInstance(Long appId, Long jobId, Long instanceId) {
        InstanceInfoDO instance = new InstanceInfoDO();
        instance.setId(instanceId);
        instance.setAppId(appId);
        instance.setJobId(jobId);
        instance.setInstanceId(instanceId);
        instance.setStatus(InstanceStatus.WAITING_DISPATCH.getV());
        instance.setExpectedTriggerTime(System.currentTimeMillis() - 40_000);
        return instance;
    }
}

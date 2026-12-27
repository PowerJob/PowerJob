package tech.powerjob.server.core.instance;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.SpringBootConfiguration;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.autoconfigure.domain.EntityScan;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.data.jpa.repository.config.EnableJpaRepositories;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import tech.powerjob.common.SystemInstanceResult;
import tech.powerjob.common.enums.InstanceStatus;
import tech.powerjob.common.enums.TimeExpressionType;
import tech.powerjob.common.exception.PowerJobException;
import tech.powerjob.common.model.InstanceDetail;
import tech.powerjob.common.request.ServerQueryInstanceStatusReq;
import tech.powerjob.common.request.ServerStopInstanceReq;
import tech.powerjob.common.request.TaskTrackerReportInstanceStatusReq;
import tech.powerjob.common.response.AskResponse;
import tech.powerjob.remote.framework.base.URL;
import tech.powerjob.server.common.module.WorkerInfo;
import tech.powerjob.server.core.DispatchService;
import tech.powerjob.server.core.alarm.AlarmCenter;
import tech.powerjob.server.core.uid.IdGenerateService;
import tech.powerjob.server.core.workflow.WorkflowInstanceManager;
import tech.powerjob.server.persistence.config.RemoteJpaConfig;
import tech.powerjob.server.persistence.remote.model.InstanceInfoDO;
import tech.powerjob.server.persistence.remote.model.JobInfoDO;
import tech.powerjob.server.persistence.remote.repository.InstanceInfoRepository;
import tech.powerjob.server.persistence.remote.repository.JobInfoRepository;
import tech.powerjob.server.remote.transporter.TransportService;
import tech.powerjob.server.remote.worker.WorkerClusterQueryService;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.AdditionalAnswers.delegatesTo;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

/**
 * Stop requests may get lost, and processors may ignore them, so an instance may still be running on its worker after it has been stopped.
 *
 * @author Echo009
 * @since 2026/12/26
 */
@DataJpaTest(showSql = false)
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class StoppedInstanceTest {

    @SpringBootConfiguration
    @EnableAutoConfiguration
    @EntityScan(RemoteJpaConfig.CORE_PACKAGES)
    @EnableJpaRepositories(RemoteJpaConfig.CORE_PACKAGES)
    static class JpaTestConfig {
    }

    private static final long APP_ID = 1L;
    private static final long JOB_ID = 30L;
    private static final long INSTANCE_ID = 4000L;
    private static final String WORKER = "127.0.0.1:27777";

    @Autowired
    private InstanceInfoRepository instances;

    private final JobInfoDO job = new JobInfoDO();
    private final List<String> workersToldToStop = new ArrayList<>();
    private final DispatchService dispatcher = mock(DispatchService.class);
    private final WorkerInfo worker = new WorkerInfo();
    private Supplier<CompletableFuture<AskResponse>> answerOfWorker;
    private Runnable afterRead = () -> {
    };
    private InstanceManager manager;
    private InstanceService service;

    @BeforeEach
    void setUp() throws Exception {
        instances.deleteAll();
        job.setTimeExpressionType(TimeExpressionType.API.getV());
        job.setInstanceRetryNum(1);
        InstanceMetadataService metadata = mock(InstanceMetadataService.class);
        when(metadata.fetchJobInfoByInstanceId(INSTANCE_ID)).thenReturn(job);
        worker.setAddress(WORKER);
        worker.setProtocol("HTTP");
        worker.setLastActiveTime(System.currentTimeMillis());
        WorkerClusterQueryService cluster = mock(WorkerClusterQueryService.class);
        when(cluster.getWorkerInfoByAddress(APP_ID, WORKER)).thenReturn(Optional.of(worker));
        TransportService transport = mock(TransportService.class);
        doAnswer(call -> workersToldToStop.add(call.<URL>getArgument(1).getAddress().toFullAddress()))
                .when(transport).tell(any(), any(), any(ServerStopInstanceReq.class));
        when(transport.ask(any(), any(), any(ServerQueryInstanceStatusReq.class), any())).thenAnswer(call -> answerOfWorker.get());
        JobInfoRepository jobs = mock(JobInfoRepository.class);
        when(jobs.findById(JOB_ID)).thenReturn(Optional.of(job));
        InstanceLogService logs = mock(InstanceLogService.class);
        InstanceInfoRepository queried = mock(InstanceInfoRepository.class, delegatesTo(instances));
        doAnswer(call -> {
            InstanceInfoDO instance = instances.findByInstanceId(INSTANCE_ID);
            afterRead.run();
            return instance;
        }).when(queried).findByInstanceId(INSTANCE_ID);
        manager = new InstanceManager(mock(AlarmCenter.class), logs, metadata, queried, mock(WorkflowInstanceManager.class), cluster);
        manager.setTransportService(transport);
        service = new InstanceService(transport, dispatcher, mock(IdGenerateService.class), manager, jobs, instances, cluster, logs);
    }

    @ParameterizedTest
    @EnumSource(value = TimeExpressionType.class, names = {"API", "FIXED_RATE"})
    void stoppedInstanceIsNotRevivedByItsWorker(TimeExpressionType type) throws Exception {
        job.setTimeExpressionType(type.getV());
        saveInstance(InstanceStatus.RUNNING, WORKER);
        service.stopInstance(APP_ID, INSTANCE_ID);

        report(InstanceStatus.RUNNING);

        assertStatus(InstanceStatus.STOPPED);
        assertEquals(Arrays.asList(WORKER, WORKER), workersToldToStop, "the first stop request may have been lost");
    }

    @ParameterizedTest
    @EnumSource(value = TimeExpressionType.class, names = {"API", "FIXED_RATE"})
    void reportBeingHandledDoesNotOverwriteTheStop(TimeExpressionType type) throws Exception {
        job.setTimeExpressionType(type.getV());
        saveInstance(InstanceStatus.RUNNING, WORKER);
        afterRead = () -> service.stopInstance(APP_ID, INSTANCE_ID);

        report(InstanceStatus.RUNNING);

        assertStatus(InstanceStatus.STOPPED);
    }

    @ParameterizedTest
    @CsvSource({"API, SUCCEED", "API, FAILED", "FIXED_RATE, FAILED"})
    void resultOfStoppedInstanceIsIgnored(TimeExpressionType type, InstanceStatus result) throws Exception {
        job.setTimeExpressionType(type.getV());
        saveInstance(InstanceStatus.RUNNING, WORKER);
        service.stopInstance(APP_ID, INSTANCE_ID);

        report(result);

        assertStatus(InstanceStatus.STOPPED);
        assertEquals(SystemInstanceResult.STOPPED_BY_USER, instances.findByInstanceId(INSTANCE_ID).getResult());
        assertEquals(Collections.singletonList(WORKER), workersToldToStop, "there is nothing left to stop");
    }

    @ParameterizedTest
    @EnumSource(value = InstanceStatus.class, names = {"RUNNING", "SUCCEED", "FAILED"})
    void canceledRetryIsNotRevivedByThePreviousAttempt(InstanceStatus reported) throws Exception {
        // The previous attempt was considered lost, so the instance is waiting to be dispatched again.
        saveInstance(InstanceStatus.WAITING_DISPATCH, WORKER);
        service.cancelInstance(APP_ID, INSTANCE_ID);

        report(reported);

        assertStatus(InstanceStatus.CANCELED);
    }

    @ParameterizedTest
    @EnumSource(value = InstanceStatus.class, names = {"STOPPED", "CANCELED"})
    void instanceTerminatedDuringDispatchIsStoppedAsWell(InstanceStatus status) throws Exception {
        // The request has already been sent, but the worker isn't recorded because the instance is no longer waiting.
        saveInstance(InstanceStatus.WAITING_DISPATCH, null);
        if (status == InstanceStatus.STOPPED) {
            service.stopInstance(APP_ID, INSTANCE_ID);
        } else {
            service.cancelInstance(APP_ID, INSTANCE_ID);
        }

        report(InstanceStatus.RUNNING);

        assertStatus(status);
        assertEquals(Collections.singletonList(WORKER), workersToldToStop);
    }

    @Test
    void frequentInstanceWhichIsNotStoppedIsStillUpdated() throws Exception {
        job.setTimeExpressionType(TimeExpressionType.FIXED_RATE.getV());
        saveInstance(InstanceStatus.WAITING_WORKER_RECEIVE, WORKER);

        TaskTrackerReportInstanceStatusReq req = report(InstanceStatus.RUNNING);

        assertStatus(InstanceStatus.RUNNING);
        InstanceInfoDO instance = instances.findByInstanceId(INSTANCE_ID);
        assertEquals(req.getTotalTaskNum(), instance.getRunningTimes());
        assertEquals(req.getReportTime(), instance.getLastReportTime());
    }

    @Test
    void stoppedInstanceCanNotBeRetriedWhileItIsStillRunning() {
        saveInstance(InstanceStatus.RUNNING, WORKER);
        service.stopInstance(APP_ID, INSTANCE_ID);
        answerOfWorker = () -> CompletableFuture.completedFuture(AskResponse.succeed(new InstanceDetail()));

        PowerJobException refused = assertThrows(PowerJobException.class, () -> service.retryInstance(APP_ID, INSTANCE_ID));

        assertTrue(refused.getMessage().contains(WORKER), refused.getMessage());
        assertStatus(InstanceStatus.STOPPED);
    }

    @Test
    void stoppedInstanceCanBeRetriedAfterItsProcessorEnds() {
        saveInstance(InstanceStatus.RUNNING, WORKER);
        service.stopInstance(APP_ID, INSTANCE_ID);
        answerOfWorker = () -> CompletableFuture.completedFuture(AskResponse.failed("can't find TaskTracker"));

        service.retryInstance(APP_ID, INSTANCE_ID);

        assertStatus(InstanceStatus.WAITING_DISPATCH);
        InstanceInfoDO instance = instances.findByInstanceId(INSTANCE_ID);
        assertNotNull(instance.getExpectedTriggerTime());
        assertNull(instance.getActualTriggerTime());
        assertNull(instance.getFinishedTime());
        assertNull(instance.getTaskTrackerAddress());
        assertNull(instance.getResult());
    }

    @ParameterizedTest(name = "lost={0}")
    @ValueSource(booleans = {true, false})
    void unreachableWorkerDoesNotDelayTheRetry(boolean lost) {
        saveInstance(InstanceStatus.RUNNING, WORKER);
        service.stopInstance(APP_ID, INSTANCE_ID);
        answerOfWorker = CompletableFuture::new;
        if (lost) {
            worker.setLastActiveTime(0);
        }

        // OpenAPI clients send the request again if it takes more than 2 seconds.
        assertTimeout(Duration.ofMillis(lost ? 500 : 2000), () -> service.retryInstance(APP_ID, INSTANCE_ID));

        assertStatus(InstanceStatus.WAITING_DISPATCH);
    }

    @Test
    void instanceIsOnlyDispatchedOnceIfTheUserClicksTwice() throws Exception {
        saveInstance(InstanceStatus.RUNNING, WORKER);
        service.stopInstance(APP_ID, INSTANCE_ID);
        // The worker was paused, so it answers both requests at the same time.
        CyclicBarrier bothAsked = new CyclicBarrier(2);
        answerOfWorker = () -> CompletableFuture.supplyAsync(() -> {
            assertDoesNotThrow(() -> bothAsked.await(1, TimeUnit.SECONDS));
            return AskResponse.failed("can't find TaskTracker");
        });

        CompletableFuture<Void> otherRequest = CompletableFuture.runAsync(this::retryIgnoringRefusal);
        retryIgnoringRefusal();
        otherRequest.get(5, TimeUnit.SECONDS);

        verify(dispatcher, times(1)).dispatch(any(), any(), any(), any());
    }

    private void retryIgnoringRefusal() {
        try {
            service.retryInstance(APP_ID, INSTANCE_ID);
        } catch (PowerJobException ignore) {
            // The other request was faster.
        }
    }

    private void saveInstance(InstanceStatus status, String worker) {
        InstanceInfoDO instance = new InstanceInfoDO();
        instance.setAppId(APP_ID);
        instance.setJobId(JOB_ID);
        instance.setInstanceId(INSTANCE_ID);
        instance.setStatus(status.getV());
        instance.setTaskTrackerAddress(worker);
        instance.setActualTriggerTime(1L);
        instance.setLastReportTime(-1L);
        instance.setRunningTimes(1L);
        instances.saveAndFlush(instance);
    }

    private TaskTrackerReportInstanceStatusReq report(InstanceStatus status) throws Exception {
        TaskTrackerReportInstanceStatusReq req = new TaskTrackerReportInstanceStatusReq();
        req.setInstanceId(INSTANCE_ID);
        req.setInstanceStatus(status.getV());
        req.setReportTime(System.currentTimeMillis());
        req.setSourceAddress(WORKER);
        req.setTotalTaskNum(20);
        manager.updateStatus(req);
        return req;
    }

    private void assertStatus(InstanceStatus expected) {
        assertEquals(expected, InstanceStatus.of(instances.findByInstanceId(INSTANCE_ID).getStatus()));
    }
}

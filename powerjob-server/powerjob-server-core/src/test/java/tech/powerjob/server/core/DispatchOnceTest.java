package tech.powerjob.server.core;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.SpringBootConfiguration;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.autoconfigure.domain.EntityScan;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.data.jpa.repository.config.EnableJpaRepositories;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import tech.powerjob.common.enums.ExecuteType;
import tech.powerjob.common.enums.InstanceStatus;
import tech.powerjob.common.enums.ProcessorType;
import tech.powerjob.common.enums.TimeExpressionType;
import tech.powerjob.remote.framework.base.RemotingException;
import tech.powerjob.server.common.module.WorkerInfo;
import tech.powerjob.server.core.instance.InstanceManager;
import tech.powerjob.server.core.instance.InstanceMetadataService;
import tech.powerjob.server.persistence.config.RemoteJpaConfig;
import tech.powerjob.server.persistence.remote.model.InstanceInfoDO;
import tech.powerjob.server.persistence.remote.model.JobInfoDO;
import tech.powerjob.server.persistence.remote.repository.InstanceInfoRepository;
import tech.powerjob.server.remote.server.election.AppOwnershipService;
import tech.powerjob.server.remote.transporter.TransportService;
import tech.powerjob.server.remote.worker.WorkerClusterQueryService;
import tech.powerjob.server.remote.worker.selector.TaskTrackerSelectorService;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.AdditionalAnswers.delegatesTo;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

/**
 * An instance is sent to a worker only by the one who changed its status from waiting for dispatch.
 *
 * @author Echo009
 * @since 2026/12/27
 */
@DataJpaTest(showSql = false)
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class DispatchOnceTest {

    @SpringBootConfiguration
    @EnableAutoConfiguration
    @EntityScan(RemoteJpaConfig.CORE_PACKAGES)
    @EnableJpaRepositories(RemoteJpaConfig.CORE_PACKAGES)
    static class JpaTestConfig {
    }

    private static final long INSTANCE_ID = 4000L;

    @Autowired
    private InstanceInfoRepository instances;

    private final JobInfoDO job = new JobInfoDO();
    private final TransportService transport = mock(TransportService.class);
    /**
     * The status in the database at the time of each request which is sent to a worker.
     */
    private final List<InstanceStatus> sent = new ArrayList<>();
    private boolean readOnly;
    private Runnable onWorkerLookup = () -> {
    };
    private DispatchService dispatcher;

    @BeforeEach
    void setUp() {
        instances.deleteAll();
        InstanceInfoDO instance = new InstanceInfoDO();
        instance.setAppId(1L);
        instance.setJobId(30L);
        instance.setInstanceId(INSTANCE_ID);
        instance.setStatus(InstanceStatus.WAITING_DISPATCH.getV());
        instances.saveAndFlush(instance);
        job.setId(30L);
        job.setAppId(1L);
        job.setTimeExpressionType(TimeExpressionType.CRON.getV());
        job.setExecuteType(ExecuteType.STANDALONE.getV());
        job.setProcessorType(ProcessorType.BUILT_IN.getV());
        job.setMaxInstanceNum(0);
        job.setMaxWorkerCount(0);
        job.setConcurrency(1);
        job.setTaskRetryNum(0);

        WorkerInfo worker = new WorkerInfo();
        worker.setAddress("127.0.0.1:27777");
        worker.setProtocol("HTTP");
        WorkerClusterQueryService cluster = mock(WorkerClusterQueryService.class);
        when(cluster.geAvailableWorkers(any())).thenAnswer(call -> {
            onWorkerLookup.run();
            return Collections.singletonList(worker);
        });
        TaskTrackerSelectorService selector = mock(TaskTrackerSelectorService.class);
        when(selector.select(any(), any(), any())).thenReturn(worker);
        doAnswer(call -> sent.add(status())).when(transport).tell(any(), any(), any());
        InstanceInfoRepository repository = mock(InstanceInfoRepository.class, call -> {
            if (readOnly && call.getMethod().getName().startsWith("update")) {
                throw new QueryTimeoutException("can't write");
            }
            return delegatesTo(instances).answer(call);
        });
        dispatcher = new DispatchService(transport, cluster, mock(InstanceManager.class), mock(InstanceMetadataService.class), repository, mock(AppOwnershipService.class), selector);
    }

    @Test
    void theStatusIsSavedBeforeTheRequestIsSent() {
        dispatch(Optional.empty());

        assertEquals(Collections.singletonList(InstanceStatus.WAITING_WORKER_RECEIVE), sent);
    }

    @Test
    void nothingIsSentIfTheStatusCanNotBeSaved() {
        readOnly = true;
        assertThrows(QueryTimeoutException.class, () -> dispatch(Optional.empty()));
        assertEquals(Collections.emptyList(), sent);
        assertEquals(InstanceStatus.WAITING_DISPATCH, status());

        // found by the recovery scan after the database has recovered
        readOnly = false;
        dispatch(Optional.of(instances.findByInstanceId(INSTANCE_ID)));
        assertEquals(1, sent.size());
    }

    @Test
    void aStaleSnapshotIsNotSentAgain() {
        // The recovery scan reads the instance shortly before its timer fires, maybe on another server.
        InstanceInfoDO snapshot = instances.findByInstanceId(INSTANCE_ID);
        dispatch(Optional.empty());
        dispatch(Optional.of(snapshot));

        assertEquals(1, sent.size());
    }

    @Test
    void anInstanceWhichIsCanceledInTheMeantimeIsNotSent() {
        onWorkerLookup = () -> instances.updateStatusAndGmtModifiedByInstanceIdAndOriginStatus(INSTANCE_ID,
                InstanceStatus.WAITING_DISPATCH.getV(), InstanceStatus.CANCELED.getV(), new Date());
        dispatch(Optional.empty());

        assertEquals(Collections.emptyList(), sent);
        assertEquals(InstanceStatus.CANCELED, status());
    }

    @Test
    void anInstanceWhichCanNotBeSentIsGivenBack() {
        RemotingException failure = new RemotingException("No active channel available");
        doThrow(failure).when(transport).tell(any(), any(), any());

        // The recovery scan would spin if it wasn't told about the failure.
        assertSame(failure, assertThrows(RemotingException.class, () -> dispatch(Optional.empty())));
        assertEquals(InstanceStatus.WAITING_DISPATCH, status());
    }

    private void dispatch(Optional<InstanceInfoDO> snapshot) {
        dispatcher.dispatch(job, INSTANCE_ID, snapshot, Optional.empty());
    }

    private InstanceStatus status() {
        return InstanceStatus.of(instances.findByInstanceId(INSTANCE_ID).getStatus());
    }
}

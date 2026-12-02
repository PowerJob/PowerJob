package tech.powerjob.server.persistence;

import com.alibaba.fastjson.JSON;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.autoconfigure.domain.EntityScan;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.data.jpa.repository.config.EnableJpaRepositories;
import org.springframework.test.context.ContextConfiguration;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import tech.powerjob.common.enums.InstanceStatus;
import tech.powerjob.common.enums.WorkflowInstanceStatus;
import tech.powerjob.common.enums.WorkflowNodeType;
import tech.powerjob.common.model.PEWorkflowDAG;
import tech.powerjob.server.core.alarm.AlarmCenter;
import tech.powerjob.server.core.service.UserService;
import tech.powerjob.server.core.service.WorkflowNodeHandleService;
import tech.powerjob.server.core.uid.IdGenerateService;
import tech.powerjob.server.core.workflow.WorkflowInstanceManager;
import tech.powerjob.server.core.workflow.hanlder.TaskNodeHandler;
import tech.powerjob.server.persistence.remote.model.AppInfoDO;
import tech.powerjob.server.persistence.remote.model.InstanceInfoDO;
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

import javax.persistence.EntityManager;
import java.util.Arrays;
import java.util.Collections;
import java.util.Date;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Verifies Hibernate/JPA execution of ownership-fenced JPQL updates against H2.
 *
 * @author Echo009
 * @since 2026-12-02
 */
@DataJpaTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:ownership_fence_test;DB_CLOSE_DELAY=-1",
        "spring.datasource.driver-class-name=org.h2.Driver",
        "spring.jpa.hibernate.ddl-auto=create-drop"
})
@ContextConfiguration(classes = OwnershipFenceRepositoryTest.JpaTestConfig.class)
class OwnershipFenceRepositoryTest {

    @SpringBootApplication
    @EntityScan(basePackages = "tech.powerjob.server.persistence.remote.model")
    @EnableJpaRepositories(basePackages = "tech.powerjob.server.persistence.remote.repository")
    static class JpaTestConfig {
    }

    @Autowired
    private AppInfoRepository appInfoRepository;

    @Autowired
    private InstanceInfoRepository instanceInfoRepository;

    @Autowired
    private WorkflowInstanceInfoRepository workflowInstanceInfoRepository;

    @Autowired
    private EntityManager entityManager;

    @Autowired
    private PlatformTransactionManager transactionManager;

    @Test
    void findCurrentServerByIdAndFencedTransitionsEnforceOwnershipAndStatus() {
        AppInfoDO app = new AppInfoDO();
        app.setAppName("fence-app");
        app.setCurrentServer("server-a:10010");
        app.setGmtCreate(new Date());
        app.setGmtModified(new Date());
        app = appInfoRepository.saveAndFlush(app);

        assertEquals("server-a:10010", appInfoRepository.findCurrentServerById(app.getId()).orElse(null));

        InstanceInfoDO instance = new InstanceInfoDO();
        instance.setAppId(app.getId());
        instance.setJobId(100L);
        instance.setInstanceId(1001L);
        instance.setStatus(InstanceStatus.WAITING_DISPATCH.getV());
        instance.setRunningTimes(0L);
        instance.setExpectedTriggerTime(System.currentTimeMillis());
        instance.setGmtCreate(new Date());
        instance.setGmtModified(new Date());
        instanceInfoRepository.saveAndFlush(instance);

        // Wrong owner server-b is fenced out
        int updatedByWrongServer = instanceInfoRepository.update4TriggerFailedIfOwner(
                1001L, InstanceStatus.FAILED.getV(), 1L, 1L, "", "NO_WORKER", new Date(),
                InstanceStatus.WAITING_DISPATCH.getV(), "server-b:10010");
        assertEquals(0, updatedByWrongServer);

        // Correct owner server-a succeeds once; second update with WAITING_DISPATCH fails
        int updatedByOwner = instanceInfoRepository.update4TriggerFailedIfOwner(
                1001L, InstanceStatus.FAILED.getV(), 1L, 1L, "", "NO_WORKER", new Date(),
                InstanceStatus.WAITING_DISPATCH.getV(), "server-a:10010");
        assertEquals(1, updatedByOwner);

        int duplicateFail = instanceInfoRepository.update4TriggerFailedIfOwner(
                1001L, InstanceStatus.FAILED.getV(), 2L, 2L, "", "NO_WORKER", new Date(),
                InstanceStatus.WAITING_DISPATCH.getV(), "server-a:10010");
        assertEquals(0, duplicateFail);

        // Unassigned app (currentServer = null) also permits fail-fast by current server
        app.setCurrentServer(null);
        appInfoRepository.saveAndFlush(app);
        assertFalse(appInfoRepository.findCurrentServerById(app.getId()).isPresent());

        InstanceInfoDO unassignedInstance = new InstanceInfoDO();
        unassignedInstance.setAppId(app.getId());
        unassignedInstance.setJobId(100L);
        unassignedInstance.setInstanceId(1002L);
        unassignedInstance.setStatus(InstanceStatus.WAITING_DISPATCH.getV());
        unassignedInstance.setRunningTimes(0L);
        unassignedInstance.setExpectedTriggerTime(System.currentTimeMillis());
        unassignedInstance.setGmtCreate(new Date());
        unassignedInstance.setGmtModified(new Date());
        instanceInfoRepository.saveAndFlush(unassignedInstance);

        assertEquals(1, instanceInfoRepository.update4TriggerFailedIfOwner(
                1002L, InstanceStatus.FAILED.getV(), 1L, 1L, "", "NO_WORKER", new Date(),
                InstanceStatus.WAITING_DISPATCH.getV(), "server-a:10010"));

        // Workflow atomic start claim enforces ownership and WAITING -> RUNNING uniqueness
        app.setCurrentServer("server-b:10010");
        appInfoRepository.saveAndFlush(app);

        WorkflowInstanceInfoDO wfInstance = new WorkflowInstanceInfoDO();
        wfInstance.setAppId(app.getId());
        wfInstance.setWorkflowId(200L);
        wfInstance.setWfInstanceId(2001L);
        wfInstance.setStatus(WorkflowInstanceStatus.WAITING.getV());
        wfInstance.setExpectedTriggerTime(System.currentTimeMillis());
        wfInstance.setGmtCreate(new Date());
        wfInstance.setGmtModified(new Date());
        workflowInstanceInfoRepository.saveAndFlush(wfInstance);
        entityManager.clear();

        assertEquals(0, workflowInstanceInfoRepository.claimStartIfOwner(
                2001L, WorkflowInstanceStatus.WAITING.getV(), WorkflowInstanceStatus.RUNNING.getV(),
                new Date(), "server-a:10010"));
        // Cannot fail a WAITING workflow from wrong owner, nor after it has been claimed to RUNNING.
        assertEquals(0, workflowInstanceInfoRepository.failStartIfOwner(
                2001L, WorkflowInstanceStatus.WAITING.getV(), WorkflowInstanceStatus.FAILED.getV(),
                "boom", 1L, new Date(), "server-a:10010"));
        assertEquals(1, workflowInstanceInfoRepository.claimStartIfOwner(
                2001L, WorkflowInstanceStatus.WAITING.getV(), WorkflowInstanceStatus.RUNNING.getV(),
                new Date(), "server-b:10010"));
        assertEquals(0, workflowInstanceInfoRepository.claimStartIfOwner(
                2001L, WorkflowInstanceStatus.WAITING.getV(), WorkflowInstanceStatus.RUNNING.getV(),
                new Date(), "server-b:10010"));
        assertEquals(0, workflowInstanceInfoRepository.failStartIfOwner(
                2001L, WorkflowInstanceStatus.WAITING.getV(), WorkflowInstanceStatus.FAILED.getV(),
                "stale fail", 1L, new Date(), "server-b:10010"));

        WorkflowInstanceInfoDO waitingWf = new WorkflowInstanceInfoDO();
        waitingWf.setAppId(app.getId());
        waitingWf.setWorkflowId(200L);
        waitingWf.setWfInstanceId(2002L);
        waitingWf.setStatus(WorkflowInstanceStatus.WAITING.getV());
        waitingWf.setExpectedTriggerTime(System.currentTimeMillis());
        waitingWf.setGmtCreate(new Date());
        waitingWf.setGmtModified(new Date());
        workflowInstanceInfoRepository.saveAndFlush(waitingWf);

        assertEquals(1, workflowInstanceInfoRepository.failStartIfOwner(
                2002L, WorkflowInstanceStatus.WAITING.getV(), WorkflowInstanceStatus.FAILED.getV(),
                "invalid node", 123L, new Date(), "server-b:10010"));
    }

    @Test
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    void workflowStartRollsBackClaimAndPartialChildrenAtomicallyAndCommitsBeforeDispatch() {
        TransactionTemplate txTemplate = new TransactionTemplate(transactionManager);
        AppInfoDO app = new AppInfoDO();
        app.setAppName("tx-wf-app-" + System.nanoTime());
        app.setCurrentServer("server-a:10010");
        app.setGmtCreate(new Date());
        app.setGmtModified(new Date());
        final AppInfoDO savedApp = appInfoRepository.saveAndFlush(app);

        PEWorkflowDAG.Node node1 = new PEWorkflowDAG.Node()
                .setNodeId(1L)
                .setNodeType(WorkflowNodeType.JOB.getCode())
                .setJobId(301L)
                .setEnable(true)
                .setStatus(InstanceStatus.WAITING_DISPATCH.getV());
        PEWorkflowDAG.Node node2 = new PEWorkflowDAG.Node()
                .setNodeId(2L)
                .setNodeType(WorkflowNodeType.JOB.getCode())
                .setJobId(302L)
                .setEnable(true)
                .setStatus(InstanceStatus.WAITING_DISPATCH.getV());
        PEWorkflowDAG dag = new PEWorkflowDAG(Arrays.asList(node1, node2), Collections.emptyList());

        WorkflowInfoDO wfInfo = new WorkflowInfoDO();
        wfInfo.setId(900L);
        wfInfo.setAppId(savedApp.getId());
        wfInfo.setMaxWfInstanceNum(0);

        WorkflowInstanceInfoDO wfInstance = new WorkflowInstanceInfoDO();
        wfInstance.setAppId(savedApp.getId());
        wfInstance.setWorkflowId(900L);
        wfInstance.setWfInstanceId(9001L);
        wfInstance.setStatus(WorkflowInstanceStatus.WAITING.getV());
        wfInstance.setExpectedTriggerTime(System.currentTimeMillis());
        wfInstance.setDag(JSON.toJSONString(dag));
        wfInstance.setGmtCreate(new Date());
        wfInstance.setGmtModified(new Date());
        workflowInstanceInfoRepository.saveAndFlush(wfInstance);

        AtomicBoolean failSecondChild = new AtomicBoolean(true);
        AtomicBoolean dispatchedOnlyAfterCommit = new AtomicBoolean(false);
        TaskNodeHandler fakeJobHandler = new TaskNodeHandler() {
            @Override
            public void createTaskInstance(PEWorkflowDAG.Node node, PEWorkflowDAG currentDag, WorkflowInstanceInfoDO wfInst) {
                if (node.getNodeId() == 2L && failSecondChild.get()) {
                    throw new DataAccessResourceFailureException("simulated crash before commit");
                }
                InstanceInfoDO child = new InstanceInfoDO();
                child.setAppId(savedApp.getId());
                child.setJobId(node.getJobId());
                child.setInstanceId(node.getNodeId() == 1L ? 9101L : 9102L);
                child.setWfInstanceId(wfInst.getWfInstanceId());
                child.setStatus(InstanceStatus.WAITING_DISPATCH.getV());
                child.setRunningTimes(0L);
                child.setExpectedTriggerTime(System.currentTimeMillis());
                child.setGmtCreate(new Date());
                child.setGmtModified(new Date());
                instanceInfoRepository.save(child);
                node.setInstanceId(child.getInstanceId());
                node.setStatus(InstanceStatus.RUNNING.getV());
            }

            @Override
            public void startTaskInstance(PEWorkflowDAG.Node node) {
                WorkflowInstanceInfoDO committed = workflowInstanceInfoRepository.findByWfInstanceId(9001L).orElse(null);
                assertNotNull(committed);
                assertEquals(WorkflowInstanceStatus.RUNNING.getV(), committed.getStatus());
                assertNotNull(instanceInfoRepository.findByInstanceId(node.getInstanceId()));
                dispatchedOnlyAfterCommit.set(true);
            }

            @Override
            public WorkflowNodeType matchingType() {
                return WorkflowNodeType.JOB;
            }
        };

        WorkflowNodeHandleService nodeHandleService = new WorkflowNodeHandleService(
                Collections.emptyList(), Collections.singletonList(fakeJobHandler), workflowInstanceInfoRepository);

        TransportService transport = mock(TransportService.class);
        ProtocolInfo protocol = new ProtocolInfo();
        protocol.setAddress("server-a:10010");
        when(transport.defaultProtocol()).thenReturn(protocol);

        WorkflowInstanceManager manager = new WorkflowInstanceManager(
                mock(AlarmCenter.class), mock(IdGenerateService.class),
                appInfoRepository, mock(JobInfoRepository.class), mock(UserService.class),
                mock(WorkflowInfoRepository.class), workflowInstanceInfoRepository,
                mock(WorkflowNodeInfoRepository.class), nodeHandleService);
        manager.setTransportService(transport);
        manager.setRemoteTransactionTemplate(txTemplate);

        try {
            // 1. Simulated failure after child 1 created: entire transaction must roll back (WAITING kept, 0 child rows persisted).
            assertFalse(manager.start(wfInfo, 9001L));
            WorkflowInstanceInfoDO afterRollback = workflowInstanceInfoRepository.findByWfInstanceId(9001L).orElse(null);
            assertNotNull(afterRollback);
            assertEquals(WorkflowInstanceStatus.WAITING.getV(), afterRollback.getStatus());
            assertEquals(0, instanceInfoRepository.findAll().size());
            assertFalse(dispatchedOnlyAfterCommit.get());

            // 2. Retry succeeds: RUNNING claim + both children + DAG commit atomically before startTaskInstance runs.
            failSecondChild.set(false);
            assertTrue(manager.start(wfInfo, 9001L));
            assertTrue(dispatchedOnlyAfterCommit.get());
            WorkflowInstanceInfoDO afterCommit = workflowInstanceInfoRepository.findByWfInstanceId(9001L).orElse(null);
            assertNotNull(afterCommit);
            assertEquals(WorkflowInstanceStatus.RUNNING.getV(), afterCommit.getStatus());
            PEWorkflowDAG committedDag = JSON.parseObject(afterCommit.getDag(), PEWorkflowDAG.class);
            assertEquals(9101L, committedDag.getNodes().get(0).getInstanceId());
            assertEquals(9102L, committedDag.getNodes().get(1).getInstanceId());
            assertNotNull(instanceInfoRepository.findByInstanceId(9101L));
            assertNotNull(instanceInfoRepository.findByInstanceId(9102L));
        } finally {
            txTemplate.execute(status -> {
                instanceInfoRepository.deleteAll();
                workflowInstanceInfoRepository.deleteAll();
                appInfoRepository.deleteById(savedApp.getId());
                return null;
            });
        }
    }
}

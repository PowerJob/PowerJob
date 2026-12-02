package tech.powerjob.server.persistence;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.autoconfigure.domain.EntityScan;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.data.jpa.repository.config.EnableJpaRepositories;
import org.springframework.test.context.ContextConfiguration;
import tech.powerjob.common.enums.InstanceStatus;
import tech.powerjob.common.enums.WorkflowInstanceStatus;
import tech.powerjob.server.persistence.remote.model.AppInfoDO;
import tech.powerjob.server.persistence.remote.model.InstanceInfoDO;
import tech.powerjob.server.persistence.remote.model.WorkflowInstanceInfoDO;
import tech.powerjob.server.persistence.remote.repository.AppInfoRepository;
import tech.powerjob.server.persistence.remote.repository.InstanceInfoRepository;
import tech.powerjob.server.persistence.remote.repository.WorkflowInstanceInfoRepository;

import javax.persistence.EntityManager;
import java.util.Date;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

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
        assertEquals(1, workflowInstanceInfoRepository.claimStartIfOwner(
                2001L, WorkflowInstanceStatus.WAITING.getV(), WorkflowInstanceStatus.RUNNING.getV(),
                new Date(), "server-b:10010"));
        assertEquals(0, workflowInstanceInfoRepository.claimStartIfOwner(
                2001L, WorkflowInstanceStatus.WAITING.getV(), WorkflowInstanceStatus.RUNNING.getV(),
                new Date(), "server-b:10010"));
    }
}

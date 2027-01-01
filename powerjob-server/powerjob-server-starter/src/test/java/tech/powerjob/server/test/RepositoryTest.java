package tech.powerjob.server.test;

import org.apache.commons.lang3.time.DateUtils;
import org.assertj.core.util.Lists;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.data.domain.PageRequest;
import tech.powerjob.common.enums.InstanceStatus;
import tech.powerjob.common.enums.SwitchableStatus;
import tech.powerjob.common.enums.TimeExpressionType;
import tech.powerjob.common.enums.WorkflowInstanceStatus;
import tech.powerjob.common.utils.NetUtils;
import tech.powerjob.server.core.scheduler.CleanService;
import tech.powerjob.server.persistence.remote.model.InstanceInfoDO;
import tech.powerjob.server.persistence.remote.model.JobInfoDO;
import tech.powerjob.server.persistence.remote.model.OmsLockDO;
import tech.powerjob.server.persistence.remote.model.WorkflowInstanceInfoDO;
import tech.powerjob.server.persistence.remote.model.WorkflowNodeInfoDO;
import tech.powerjob.server.persistence.remote.model.brief.BriefInstanceInfo;
import tech.powerjob.server.persistence.remote.repository.InstanceInfoRepository;
import tech.powerjob.server.persistence.remote.repository.JobInfoRepository;
import tech.powerjob.server.persistence.remote.repository.OmsLockRepository;
import tech.powerjob.server.persistence.remote.repository.WorkflowInstanceInfoRepository;
import tech.powerjob.server.persistence.remote.repository.WorkflowNodeInfoRepository;

import javax.annotation.Resource;
import java.util.Date;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 数据库层测试
 *
 * @author tjq
 * @since 2020/4/5
 */
//@ActiveProfiles("daily")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
public class RepositoryTest {

    /**
     * 所有用例共用一个数据库，因此每次都使用新的 ID
     */
    private static final AtomicLong ID = new AtomicLong(20200405);
    /**
     * 远早于其他数据的更新时间，避免删除其他用例的数据
     */
    private static final Date LONG_AGO = new Date(1000000000000L);
    private static final Date BEFORE_LONG_AGO = new Date(LONG_AGO.getTime() - 1000);

    @Resource
    private JobInfoRepository jobInfoRepository;
    @Resource
    private OmsLockRepository omsLockRepository;
    @Resource
    private InstanceInfoRepository instanceInfoRepository;
    @Resource
    private WorkflowInstanceInfoRepository workflowInstanceInfoRepository;
    @Resource
    private WorkflowNodeInfoRepository workflowNodeInfoRepository;
    @Resource
    private CleanService cleanService;

    /**
     * 需要证明批量写入失败后会回滚
     */
    @Test
    public void testBatchLock() {
        List<OmsLockDO> locks = Lists.newArrayList();
        for (int i = 0; i < 10; i++) {
            locks.add(new OmsLockDO("lock" + i, NetUtils.getLocalHost4Test(), 10000L));
        }
        locks.add(new OmsLockDO("lock0", NetUtils.getLocalHost4Test(), 10000L));

        assertThrows(DataIntegrityViolationException.class, () -> omsLockRepository.saveAll(locks));
        for (int i = 0; i < 10; i++) {
            assertNull(omsLockRepository.findByLockName("lock" + i));
        }
    }

    @Test
    public void testDeleteLock() {
        String lockName = "test-lock";
        omsLockRepository.save(new OmsLockDO(lockName, NetUtils.getLocalHost4Test(), 10000L));
        assertNotNull(omsLockRepository.findByLockName(lockName));

        assertEquals(1, omsLockRepository.deleteByLockName(lockName));
        assertNull(omsLockRepository.findByLockName(lockName));
    }

    @Test
    public void testSelectCronJobSQL() {
        long appId = ID.incrementAndGet();
        long now = System.currentTimeMillis();
        JobInfoDO due = saveJob(appId, SwitchableStatus.ENABLE, TimeExpressionType.CRON, now);
        saveJob(appId, SwitchableStatus.ENABLE, TimeExpressionType.CRON, now + 1);
        saveJob(appId, SwitchableStatus.DISABLE, TimeExpressionType.CRON, now);
        saveJob(appId, SwitchableStatus.ENABLE, TimeExpressionType.API, now);
        saveJob(ID.incrementAndGet(), SwitchableStatus.ENABLE, TimeExpressionType.CRON, now);

        List<JobInfoDO> result = jobInfoRepository.findByAppIdInAndStatusAndTimeExpressionTypeAndNextTriggerTimeLessThanEqual(Lists.newArrayList(appId), SwitchableStatus.ENABLE.getV(), TimeExpressionType.CRON.getV(), now);
        assertEquals(1, result.size());
        assertEquals(due.getId(), result.get(0).getId());
    }

    @Test
    public void testUpdate() {
        InstanceInfoDO instance = saveInstance(1L, 1L, InstanceStatus.RUNNING, new Date());
        instance.setResult("hahaha");
        instanceInfoRepository.saveAndFlush(instance);

        InstanceInfoDO updated = instanceInfoRepository.findByInstanceId(instance.getInstanceId());
        assertEquals(instance.getId(), updated.getId());
        assertEquals("hahaha", updated.getResult());
    }

    @Test
    public void testExecuteLogUpdate() {
        long instanceId = saveInstance(1L, 1L, InstanceStatus.WAITING_DISPATCH, new Date()).getInstanceId();
        assertEquals(1, instanceInfoRepository.update4TriggerFailed(instanceId, InstanceStatus.FAILED.getV(), 1L, 2L, "192.168.1.1", "NULL", new Date(), InstanceStatus.WAITING_DISPATCH.getV()));
        // 状态已经变化，不能再次更新
        assertEquals(0, instanceInfoRepository.update4TriggerFailed(instanceId, InstanceStatus.FAILED.getV(), 3L, 4L, "192.168.1.2", "NULL", new Date(), InstanceStatus.WAITING_DISPATCH.getV()));

        InstanceInfoDO failed = instanceInfoRepository.findByInstanceId(instanceId);
        assertEquals(InstanceStatus.FAILED.getV(), failed.getStatus());
        assertEquals(1L, failed.getActualTriggerTime());
        assertEquals(2L, failed.getFinishedTime());
        assertEquals("192.168.1.1", failed.getTaskTrackerAddress());

        assertEquals(1, instanceInfoRepository.update4FrequentJob(instanceId, InstanceStatus.RUNNING.getV(), 200, new Date()));
        InstanceInfoDO running = instanceInfoRepository.findByInstanceId(instanceId);
        assertEquals(InstanceStatus.RUNNING.getV(), running.getStatus());
        assertEquals(200L, running.getRunningTimes());
    }

    @Test
    public void testCheckQuery() {
        long appId = ID.incrementAndGet();
        InstanceInfoDO expected = saveInstance(appId, 1L, InstanceStatus.RUNNING, BEFORE_LONG_AGO);
        saveInstance(appId, 1L, InstanceStatus.RUNNING, LONG_AGO);
        saveInstance(appId, 1L, InstanceStatus.WAITING_DISPATCH, BEFORE_LONG_AGO);
        saveInstance(ID.incrementAndGet(), 1L, InstanceStatus.RUNNING, BEFORE_LONG_AGO);

        List<BriefInstanceInfo> res = instanceInfoRepository.selectBriefInfoByAppIdInAndStatusAndGmtModifiedBefore(Lists.newArrayList(appId), InstanceStatus.RUNNING.getV(), LONG_AGO, PageRequest.of(0, 100));
        assertEquals(1, res.size());
        assertEquals(expected.getInstanceId(), res.get(0).getInstanceId());
    }

    @Test
    public void testFindByJobIdInAndStatusIn() {
        long running = ID.incrementAndGet();
        long finished = ID.incrementAndGet();
        long notQueried = ID.incrementAndGet();
        saveInstance(1L, running, InstanceStatus.RUNNING, new Date());
        saveInstance(1L, running, InstanceStatus.WAITING_DISPATCH, new Date());
        saveInstance(1L, finished, InstanceStatus.SUCCEED, new Date());
        saveInstance(1L, notQueried, InstanceStatus.RUNNING, new Date());

        assertEquals(Lists.newArrayList(running), instanceInfoRepository.findByJobIdInAndStatusIn(Lists.newArrayList(running, finished), InstanceStatus.GENERALIZED_RUNNING_STATUS));
    }

    @Test
    public void testDeleteInstanceInfo() {
        long expired = saveInstance(1L, 1L, InstanceStatus.SUCCEED, BEFORE_LONG_AGO).getInstanceId();
        long running = saveInstance(1L, 1L, InstanceStatus.RUNNING, BEFORE_LONG_AGO).getInstanceId();
        long recent = saveInstance(1L, 1L, InstanceStatus.SUCCEED, LONG_AGO).getInstanceId();

        assertEquals(1, instanceInfoRepository.deleteAllByGmtModifiedBeforeAndStatusIn(LONG_AGO, InstanceStatus.FINISHED_STATUS));

        assertNull(instanceInfoRepository.findByInstanceId(expired));
        assertNotNull(instanceInfoRepository.findByInstanceId(running));
        assertNotNull(instanceInfoRepository.findByInstanceId(recent));
    }

    @Test
    public void testDeleteWorkflowInstanceInfo() {
        long expired = saveWorkflowInstance(WorkflowInstanceStatus.SUCCEED, BEFORE_LONG_AGO);
        long running = saveWorkflowInstance(WorkflowInstanceStatus.RUNNING, BEFORE_LONG_AGO);
        long recent = saveWorkflowInstance(WorkflowInstanceStatus.SUCCEED, LONG_AGO);

        assertEquals(1, workflowInstanceInfoRepository.deleteAllByGmtModifiedBeforeAndStatusIn(LONG_AGO, WorkflowInstanceStatus.FINISHED_STATUS));

        assertFalse(workflowInstanceInfoRepository.findByWfInstanceId(expired).isPresent());
        assertTrue(workflowInstanceInfoRepository.findByWfInstanceId(running).isPresent());
        assertTrue(workflowInstanceInfoRepository.findByWfInstanceId(recent).isPresent());
    }

    /**
     * 只清理一天前创建、且没有工作流 ID 的节点
     */
    @Test
    public void testCleanWorkflowNodeInfo() {
        long expired = saveWorkflowNode(null, 26);
        long recent = saveWorkflowNode(null, 22);
        long used = saveWorkflowNode(1L, 26);

        cleanService.cleanWorkflowNodeInfo();

        assertFalse(workflowNodeInfoRepository.existsById(expired));
        assertTrue(workflowNodeInfoRepository.existsById(recent));
        assertTrue(workflowNodeInfoRepository.existsById(used));
    }

    private JobInfoDO saveJob(long appId, SwitchableStatus status, TimeExpressionType type, long nextTriggerTime) {
        JobInfoDO job = new JobInfoDO();
        job.setAppId(appId);
        job.setStatus(status.getV());
        job.setTimeExpressionType(type.getV());
        job.setNextTriggerTime(nextTriggerTime);
        job.setGmtCreate(new Date());
        job.setGmtModified(new Date());
        return jobInfoRepository.saveAndFlush(job);
    }

    private InstanceInfoDO saveInstance(long appId, long jobId, InstanceStatus status, Date gmtModified) {
        InstanceInfoDO instance = new InstanceInfoDO();
        instance.setAppId(appId);
        instance.setJobId(jobId);
        instance.setInstanceId(ID.incrementAndGet());
        instance.setStatus(status.getV());
        instance.setGmtCreate(gmtModified);
        instance.setGmtModified(gmtModified);
        return instanceInfoRepository.saveAndFlush(instance);
    }

    private long saveWorkflowInstance(WorkflowInstanceStatus status, Date gmtModified) {
        WorkflowInstanceInfoDO instance = new WorkflowInstanceInfoDO();
        instance.setAppId(1L);
        instance.setWorkflowId(1L);
        instance.setWfInstanceId(ID.incrementAndGet());
        instance.setStatus(status.getV());
        instance.setGmtCreate(gmtModified);
        instance.setGmtModified(gmtModified);
        return workflowInstanceInfoRepository.saveAndFlush(instance).getWfInstanceId();
    }

    private long saveWorkflowNode(Long workflowId, int hoursAgo) {
        WorkflowNodeInfoDO node = new WorkflowNodeInfoDO();
        node.setAppId(1L);
        node.setWorkflowId(workflowId);
        node.setEnable(true);
        node.setSkipWhenFailed(false);
        node.setGmtCreate(DateUtils.addHours(new Date(), -hoursAgo));
        node.setGmtModified(new Date());
        return workflowNodeInfoRepository.saveAndFlush(node).getId();
    }

}

package tech.powerjob.server.core.workflow;

import com.alibaba.fastjson.JSON;
import org.junit.jupiter.api.Test;
import tech.powerjob.common.enums.InstanceStatus;
import tech.powerjob.common.enums.WorkflowInstanceStatus;
import tech.powerjob.common.model.PEWorkflowDAG;
import tech.powerjob.server.core.alarm.AlarmCenter;
import tech.powerjob.server.core.service.UserService;
import tech.powerjob.server.core.service.WorkflowNodeHandleService;
import tech.powerjob.server.core.uid.IdGenerateService;
import tech.powerjob.server.persistence.remote.model.WorkflowInfoDO;
import tech.powerjob.server.persistence.remote.model.WorkflowInstanceInfoDO;
import tech.powerjob.server.persistence.remote.repository.JobInfoRepository;
import tech.powerjob.server.persistence.remote.repository.WorkflowInfoRepository;
import tech.powerjob.server.persistence.remote.repository.WorkflowInstanceInfoRepository;
import tech.powerjob.server.persistence.remote.repository.WorkflowNodeInfoRepository;

import java.util.Arrays;
import java.util.Collections;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Regression test for https://github.com/PowerJob/PowerJob/issues/1217 :
 * retrying after marking a failed node as succeeded, while a parallel node
 * is still running, must not finish the workflow as SUCCEED before the
 * downstream node has run.
 */
class WorkflowRetryWhileNodeRunningTest {

    private WorkflowInstanceInfoDO startWithDag(PEWorkflowDAG dag) {
        WorkflowInstanceInfoRepository repository = mock(WorkflowInstanceInfoRepository.class);
        WorkflowInstanceInfoDO wfInstance = new WorkflowInstanceInfoDO();
        wfInstance.setWorkflowId(1L);
        wfInstance.setWfInstanceId(100L);
        wfInstance.setStatus(WorkflowInstanceStatus.WAITING.getV());
        wfInstance.setDag(JSON.toJSONString(dag));
        when(repository.findByWfInstanceId(100L)).thenReturn(Optional.of(wfInstance));

        WorkflowInstanceManager manager = new WorkflowInstanceManager(
                mock(AlarmCenter.class),
                mock(IdGenerateService.class),
                mock(JobInfoRepository.class),
                mock(UserService.class),
                mock(WorkflowInfoRepository.class),
                repository,
                mock(WorkflowNodeInfoRepository.class),
                mock(WorkflowNodeHandleService.class));

        WorkflowInfoDO wfInfo = new WorkflowInfoDO();
        wfInfo.setId(1L);
        wfInfo.setMaxWfInstanceNum(0);
        manager.start(wfInfo, 100L);
        verify(repository).saveAndFlush(wfInstance);
        return wfInstance;
    }

    private PEWorkflowDAG.Node node(long nodeId, InstanceStatus status) {
        return new PEWorkflowDAG.Node(nodeId)
                .setEnable(true)
                .setStatus(status.getV());
    }

    @Test
    void retryWhileParallelNodeStillRunningKeepsWorkflowRunning() {
        // a was marked as succeeded, b is still running, c depends on both.
        PEWorkflowDAG dag = new PEWorkflowDAG(
                Arrays.asList(
                        node(1L, InstanceStatus.SUCCEED),
                        node(2L, InstanceStatus.RUNNING),
                        node(3L, InstanceStatus.WAITING_DISPATCH)),
                Arrays.asList(
                        new PEWorkflowDAG.Edge(1L, 3L),
                        new PEWorkflowDAG.Edge(2L, 3L)));

        WorkflowInstanceInfoDO wfInstance = startWithDag(dag);

        assertEquals(WorkflowInstanceStatus.RUNNING.getV(), wfInstance.getStatus().intValue());
        assertNull(wfInstance.getFinishedTime());
        assertNull(wfInstance.getResult());
    }

    @Test
    void noReadyAndNoUnfinishedNodeStillSucceedsAsNoEnabledNodes() {
        PEWorkflowDAG dag = new PEWorkflowDAG(
                Collections.singletonList(node(1L, InstanceStatus.SUCCEED)),
                Collections.emptyList());

        WorkflowInstanceInfoDO wfInstance = startWithDag(dag);

        assertEquals(WorkflowInstanceStatus.SUCCEED.getV(), wfInstance.getStatus().intValue());
    }
}

package tech.powerjob.server.core.workflow;

import com.alibaba.fastjson.JSON;
import com.alibaba.fastjson.JSONObject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.SpringBootConfiguration;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.autoconfigure.domain.EntityScan;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.context.support.GenericApplicationContext;
import org.springframework.dao.CannotAcquireLockException;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.data.jpa.repository.config.EnableJpaRepositories;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionSystemException;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import tech.powerjob.common.SystemInstanceResult;
import tech.powerjob.common.enums.*;
import tech.powerjob.common.model.PEWorkflowDAG;
import tech.powerjob.server.common.module.ServerInfo;
import tech.powerjob.server.common.utils.SpringUtils;
import tech.powerjob.server.core.DispatchService;
import tech.powerjob.server.core.alarm.AlarmCenter;
import tech.powerjob.server.core.instance.InstanceLogService;
import tech.powerjob.server.core.instance.InstanceManager;
import tech.powerjob.server.core.instance.InstanceService;
import tech.powerjob.server.core.scheduler.InstanceStatusCheckService;
import tech.powerjob.server.core.service.UserService;
import tech.powerjob.server.core.service.WorkflowNodeHandleService;
import tech.powerjob.server.core.uid.IdGenerateService;
import tech.powerjob.server.core.workflow.hanlder.impl.DecisionNodeHandler;
import tech.powerjob.server.core.workflow.hanlder.impl.JobNodeHandler;
import tech.powerjob.server.core.workflow.hanlder.impl.NestedWorkflowNodeHandler;
import tech.powerjob.server.persistence.config.RemoteJpaConfig;
import tech.powerjob.server.persistence.remote.model.InstanceInfoDO;
import tech.powerjob.server.persistence.remote.model.JobInfoDO;
import tech.powerjob.server.persistence.remote.model.WorkflowInfoDO;
import tech.powerjob.server.persistence.remote.model.WorkflowInstanceInfoDO;
import tech.powerjob.server.persistence.remote.model.WorkflowNodeInfoDO;
import tech.powerjob.server.persistence.remote.repository.*;
import tech.powerjob.server.remote.server.election.AppOwnershipService;
import tech.powerjob.server.remote.server.self.ServerInfoService;
import tech.powerjob.server.remote.transporter.ProtocolInfo;
import tech.powerjob.server.remote.transporter.TransportService;
import tech.powerjob.server.remote.worker.WorkerClusterQueryService;

import java.util.*;
import java.util.concurrent.*;
import java.util.function.Consumer;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.AdditionalAnswers.delegatesTo;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

/**
 * Two servers handle the same workflow instance during a failover. They share one database, but none of the locks in memory.
 *
 * @author Echo009
 * @since 2026/12/26
 */
@DataJpaTest(showSql = false)
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class WorkflowFailoverTest {

    @SpringBootConfiguration
    @EnableAutoConfiguration
    @EntityScan(RemoteJpaConfig.CORE_PACKAGES)
    @EnableJpaRepositories(RemoteJpaConfig.CORE_PACKAGES)
    static class JpaTestConfig {
    }

    private static final long APP_ID = 1L;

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
    private PlatformTransactionManager transactions;

    private final AlarmCenter alarms = mock(AlarmCenter.class);
    private final ExecutorService otherThread = Executors.newCachedThreadPool();
    private final List<Long> dispatched = new CopyOnWriteArrayList<>();
    private final List<Long> dispatchedTooEarly = new CopyOnWriteArrayList<>();
    private Future<?> concurrent = CompletableFuture.completedFuture(null);
    private Object previousContext;
    private Server serverA;
    private Server serverB;

    private WorkflowInfoDO workflow;
    private Long wfInstanceId;

    @BeforeEach
    void setUp() {
        wfInstances.deleteAll();
        workflows.deleteAll();
        nodes.deleteAll();
        instances.deleteAll();
        jobs.deleteAll();
        serverA = new Server(1);
        serverB = new Server(2);
        previousContext = ReflectionTestUtils.getField(SpringUtils.class, "context");
        GenericApplicationContext context = new GenericApplicationContext();
        context.registerBean(InstanceService.class, () -> serverA.instanceService);
        context.registerBean(DispatchService.class, () -> serverA.dispatcher);
        context.registerBean(WorkflowInstanceManager.class, () -> serverA.manager);
        context.refresh();
        new SpringUtils().setApplicationContext(context);
    }

    @AfterEach
    void tearDown() {
        otherThread.shutdownNow();
        ReflectionTestUtils.setField(SpringUtils.class, "context", previousContext);
        assertEquals(Collections.emptyList(), dispatchedTooEarly, "workers must not report an instance which can't be found yet");
    }

    @Test
    void parallelNodesFinishedOnDifferentServersAreBothRecorded() {
        // a, b -> c
        startWorkflow(dag(edge(0, 2), edge(1, 2), job(), job(), job()));
        PEWorkflowDAG.Node first = node(0);
        PEWorkflowDAG.Node second = node(1);

        serverA.raceBeforeSave(() -> serverB.finish(second, InstanceStatus.SUCCEED));
        serverA.finish(first, InstanceStatus.SUCCEED);

        assertNodes(InstanceStatus.SUCCEED, InstanceStatus.SUCCEED, InstanceStatus.RUNNING);
        assertEquals(1, Collections.frequency(dispatched, node(2).getInstanceId()));
        assertEquals(3, instances.count(), "the next node must be created only once");
        serverB.finish(node(2), InstanceStatus.SUCCEED);
        assertWorkflow(WorkflowInstanceStatus.SUCCEED);
    }

    @Test
    void contextAppendedOnDifferentServersIsMerged() {
        startWorkflow(dag(job(), job()));

        serverA.raceBeforeSave(() -> serverB.manager.updateWorkflowContext(wfInstanceId, Collections.singletonMap("b", "2")));
        serverA.manager.updateWorkflowContext(wfInstanceId, Collections.singletonMap("a", "1"));

        JSONObject context = JSON.parseObject(wfInstance().getWfContext());
        assertEquals("1", context.getString("a"));
        assertEquals("2", context.getString("b"));
    }

    @Test
    void workflowIsOnlyStartedOnce() {
        createWorkflow(dag(job()));

        serverA.raceBeforeSave(() -> serverB.manager.start(workflow, wfInstanceId));
        serverA.manager.start(workflow, wfInstanceId);

        assertEquals(1, instances.count());
        assertEquals(Collections.singletonList(node(0).getInstanceId()), dispatched);
    }

    @ParameterizedTest(name = "stopFirst={0}")
    @ValueSource(booleans = {true, false})
    void stoppedWorkflowDoesNotLeaveAnyNodeRunning(boolean stopFirst) {
        startWorkflow(dag(edge(0, 1), job(), job()));
        PEWorkflowDAG.Node first = node(0);

        if (stopFirst) {
            serverA.raceBeforeSave(() -> serverB.finish(first, InstanceStatus.SUCCEED));
            serverA.service.stopWorkflowInstance(wfInstanceId, APP_ID);
        } else {
            serverB.raceBeforeSave(() -> serverA.service.stopWorkflowInstance(wfInstanceId, APP_ID));
            serverB.finish(first, InstanceStatus.SUCCEED);
        }

        assertWorkflow(WorkflowInstanceStatus.STOPPED);
        assertEquals(SystemInstanceResult.STOPPED_BY_USER, wfInstance().getResult());
        assertNoInstanceIsLeft();
    }

    @Test
    void nodesCreatedByFailedStepAreRolledBack() {
        // The second successor can't be created, because its workflow has been deleted in the meantime.
        WorkflowInfoDO child = saveWorkflow(dag(job()));
        startWorkflow(dag(edge(0, 1), edge(0, 2), job(), job(), nested(child)));
        child.setStatus(SwitchableStatus.DELETED.getV());
        workflows.saveAndFlush(child);

        serverA.finish(node(0), InstanceStatus.SUCCEED);

        assertWorkflow(WorkflowInstanceStatus.FAILED);
        assertTrue(wfInstance().getResult().startsWith("MOVE NEXT STEP FAILED: invalid nested workflow node"), wfInstance().getResult());
        assertNodes(InstanceStatus.SUCCEED, InstanceStatus.WAITING_DISPATCH, InstanceStatus.WAITING_DISPATCH);
        assertNoInstanceIsLeft();
        verify(alarms).alarmFailed(any(), any());

        // The failed step can be retried without executing the finished node again.
        child.setStatus(SwitchableStatus.ENABLE.getV());
        workflows.saveAndFlush(child);
        serverA.service.retryWorkflowInstance(wfInstanceId, APP_ID);
        assertNodes(InstanceStatus.SUCCEED, InstanceStatus.RUNNING, InstanceStatus.RUNNING);
    }

    static Stream<RuntimeException> unavailableDatabase() {
        return Stream.of(new CannotAcquireLockException("deadlock found when trying to get lock"), new DataAccessResourceFailureException("communications link failure"));
    }

    @ParameterizedTest
    @MethodSource("unavailableDatabase")
    void unavailableDatabaseDoesNotFailTheWorkflow(RuntimeException failure) {
        startWorkflow(dag(edge(0, 1), edge(0, 2), job(), job(), nested(saveWorkflow(dag(job())))));
        PEWorkflowDAG.Node first = node(0);

        serverA.instanceCreationFailure = failure;
        serverA.finish(first, InstanceStatus.SUCCEED);
        assertNodes(InstanceStatus.RUNNING, InstanceStatus.WAITING_DISPATCH, InstanceStatus.WAITING_DISPATCH);

        // The nested workflow instance is created in the same transaction.
        serverA.instanceCreationFailure = null;
        serverA.beforeSave = () -> {
            throw failure;
        };
        serverA.finish(first, InstanceStatus.SUCCEED);
        assertNodes(InstanceStatus.RUNNING, InstanceStatus.WAITING_DISPATCH, InstanceStatus.WAITING_DISPATCH);
        assertEquals(1, wfInstances.count());
        assertNoInstanceIsLeft();

        oneMinuteLater();
        serverB.checker.checkRunningWorkflowInstance();
        assertNodes(InstanceStatus.SUCCEED, InstanceStatus.RUNNING, InstanceStatus.RUNNING);
    }

    @Test
    void workflowWhichCanNotBeStartedDoesNotHoldBackOthers() {
        createWorkflow(dag(job()));
        Long locked = wfInstanceId;
        createWorkflow(dag(job()));
        oneMinuteLater();
        serverB.lockFailures.put(locked, new CannotAcquireLockException("lock wait timeout exceeded"));

        serverB.checker.checkWorkflowInstance();
        assertWorkflow(WorkflowInstanceStatus.RUNNING);

        wfInstanceId = locked;
        assertWorkflow(WorkflowInstanceStatus.WAITING);
        serverB.lockFailures.clear();
        serverB.checker.checkWorkflowInstance();
        assertWorkflow(WorkflowInstanceStatus.RUNNING);
    }

    @Test
    void rejectedDataFailsTheWorkflowInsteadOfBeingRetriedForever() {
        startWorkflow(dag(edge(0, 1), job(), job()));
        serverA.instanceCreationFailure = new DataIntegrityViolationException("data too long for column");

        serverA.finish(node(0), InstanceStatus.SUCCEED);

        assertWorkflow(WorkflowInstanceStatus.FAILED);
        assertNodes(InstanceStatus.SUCCEED, InstanceStatus.WAITING_DISPATCH);
    }

    @Test
    void workflowInstancesCanNotBeUpdatedInsideAnotherUpdate() {
        startWorkflow(dag(job()));
        assertThrows(IllegalStateException.class, () -> serverA.updater.update(wfInstanceId, outer -> serverA.updater.update(wfInstanceId, inner -> {
        })));
        // The failed attempt has no effect on later updates of the same thread.
        serverA.finish(node(0), InstanceStatus.SUCCEED);
        assertWorkflow(WorkflowInstanceStatus.SUCCEED);
    }

    @Test
    void contextIsReportedAgainAfterDatabaseFailureButInvalidContextIsIgnored() {
        startWorkflow(dag(job()));
        Map<String, String> appended = Collections.singletonMap("a", "1");
        serverA.beforeSave = () -> {
            throw new CannotAcquireLockException("lock wait timeout exceeded");
        };
        assertThrows(CannotAcquireLockException.class, () -> serverA.manager.updateWorkflowContext(wfInstanceId, appended));

        // It depends on the database how a timeout is reported.
        serverA.lockFailures.put(wfInstanceId, new TransactionSystemException("could not roll back JPA transaction"));
        assertThrows(TransactionSystemException.class, () -> serverA.manager.updateWorkflowContext(wfInstanceId, appended));

        serverA.lockFailures.clear();
        serverA.manager.updateWorkflowContext(wfInstanceId, appended);
        assertEquals("1", JSON.parseObject(wfInstance().getWfContext()).getString("a"));

        WorkflowInstanceInfoDO invalid = wfInstance();
        invalid.setWfContext("not a map");
        wfInstances.saveAndFlush(invalid);
        assertDoesNotThrow(() -> serverA.manager.updateWorkflowContext(wfInstanceId, appended));
    }

    @Test
    void nestedWorkflowWhichCanNotBeCreatedFailsItsParent() {
        PEWorkflowDAG childDag = dag(job());
        WorkflowInfoDO child = saveWorkflow(childDag);
        jobs.deleteAll();

        startWorkflow(dag(nested(child)));

        assertWorkflow(WorkflowInstanceStatus.FAILED);
        assertNodes(InstanceStatus.FAILED);
    }

    @Test
    void stoppingNestedWorkflowStopsEveryLevel() {
        WorkflowInfoDO child = saveWorkflow(dag(job()));
        WorkflowInfoDO parent = saveWorkflow(dag(nested(child)));
        startWorkflow(dag(nested(parent)));
        Long parentInstanceId = node(0).getInstanceId();
        assertEquals(1, dispatched.size());

        serverA.service.stopWorkflowInstance(parentInstanceId, APP_ID);

        assertEquals(3, wfInstances.count());
        wfInstances.findAll().forEach(e -> assertEquals(WorkflowInstanceStatus.STOPPED.getV(), e.getStatus()));
        assertNodes(InstanceStatus.STOPPED);
        assertNoInstanceIsLeft();
    }

    @Test
    void nestedWorkflowIsStoppedTogetherWithItsParent() {
        WorkflowInfoDO child = saveWorkflow(dag(job()));
        startWorkflow(dag(nested(child)));
        // Both of them are saved, but the server fails in between.
        serverA.beforeSave = () -> serverA.beforeSave = () -> {
            throw new DataAccessResourceFailureException("communications link failure");
        };

        assertThrows(DataAccessResourceFailureException.class, () -> serverA.service.stopWorkflowInstance(wfInstanceId, APP_ID));
        wfInstances.findAll().forEach(e -> assertEquals(WorkflowInstanceStatus.RUNNING.getV(), e.getStatus()));

        serverA.service.stopWorkflowInstance(wfInstanceId, APP_ID);
        wfInstances.findAll().forEach(e -> assertEquals(WorkflowInstanceStatus.STOPPED.getV(), e.getStatus()));
        assertNoInstanceIsLeft();
    }

    @Test
    void decisionDisabledAndSkippableNodesDriveTheWorkflow() {
        startWorkflow(dag(edge(0, 1), edge(1, 2, "true"), edge(1, 3, "false"), edge(2, 4), edge(4, 5),
                job(node -> node.setSkipWhenFailed(true)), decision("return true"), job(), job(), job(node -> node.setEnable(false)), job()));

        serverA.finish(node(0), InstanceStatus.FAILED);
        assertNodes(InstanceStatus.FAILED, InstanceStatus.SUCCEED, InstanceStatus.RUNNING, InstanceStatus.CANCELED, InstanceStatus.WAITING_DISPATCH, InstanceStatus.WAITING_DISPATCH);

        serverB.finish(node(2), InstanceStatus.SUCCEED);
        assertNodes(InstanceStatus.FAILED, InstanceStatus.SUCCEED, InstanceStatus.SUCCEED, InstanceStatus.CANCELED, InstanceStatus.SUCCEED, InstanceStatus.RUNNING);

        serverA.finish(node(5), InstanceStatus.SUCCEED);
        assertWorkflow(WorkflowInstanceStatus.SUCCEED);
        assertEquals(3, dispatched.size());
    }

    @Test
    void retriedWorkflowWaitsForNodesWhichAreStillRunning() {
        // a, b -> c
        startWorkflow(dag(edge(0, 2), edge(1, 2), job(), job(), job()));
        PEWorkflowDAG.Node running = node(1);
        serverA.finish(node(0), InstanceStatus.FAILED);
        serverA.service.markNodeAsSuccess(APP_ID, wfInstanceId, node(0).getNodeId());

        serverA.service.retryWorkflowInstance(wfInstanceId, APP_ID);
        assertWorkflow(WorkflowInstanceStatus.RUNNING);
        assertNodes(InstanceStatus.SUCCEED, InstanceStatus.RUNNING, InstanceStatus.WAITING_DISPATCH);

        serverA.finish(running, InstanceStatus.SUCCEED);
        assertNodes(InstanceStatus.SUCCEED, InstanceStatus.SUCCEED, InstanceStatus.RUNNING);
        serverA.finish(node(2), InstanceStatus.SUCCEED);
        assertWorkflow(WorkflowInstanceStatus.SUCCEED);
        assertEquals(3, dispatched.size(), "every node must be executed only once");
    }

    @Test
    void decisionMadeByRetryIsSavedWhileOtherNodesAreRunning() {
        // a -> decision -(false)-> c; b, c -> d
        startWorkflow(dag(edge(0, 1), edge(1, 3, "false"), edge(2, 4), edge(3, 4), job(), decision("return true"), job(), job(), job()));
        PEWorkflowDAG.Node running = node(2);
        serverA.finish(node(0), InstanceStatus.FAILED);
        serverA.service.markNodeAsSuccess(APP_ID, wfInstanceId, node(0).getNodeId());

        serverA.service.retryWorkflowInstance(wfInstanceId, APP_ID);
        assertNodes(InstanceStatus.SUCCEED, InstanceStatus.SUCCEED, InstanceStatus.RUNNING, InstanceStatus.CANCELED, InstanceStatus.WAITING_DISPATCH);

        serverA.finish(running, InstanceStatus.SUCCEED);
        assertNodes(InstanceStatus.SUCCEED, InstanceStatus.SUCCEED, InstanceStatus.SUCCEED, InstanceStatus.CANCELED, InstanceStatus.RUNNING);
    }

    @Test
    void retriedParentWaitsForNestedWorkflowWhichIsAlreadyRunningAgain() {
        startWorkflow(dag(edge(0, 1), nested(saveWorkflow(dag(job()))), job()));
        Long parent = wfInstanceId;
        Long child = node(0).getInstanceId();
        wfInstanceId = child;
        serverA.finish(node(0), InstanceStatus.FAILED);

        serverA.service.retryWorkflowInstance(child, APP_ID);
        serverA.service.retryWorkflowInstance(parent, APP_ID);
        assertWorkflow(WorkflowInstanceStatus.RUNNING);
        PEWorkflowDAG.Node running = node(0);
        wfInstanceId = parent;
        assertNodes(InstanceStatus.RUNNING, InstanceStatus.WAITING_DISPATCH);

        wfInstanceId = child;
        serverA.finish(running, InstanceStatus.SUCCEED);
        wfInstanceId = parent;
        assertNodes(InstanceStatus.SUCCEED, InstanceStatus.RUNNING);
    }

    @Test
    void workflowWhichMovedOnBeforeItWasStartedIsNotFinished() {
        // a, b -> c
        startWorkflow(dag(edge(0, 2), edge(1, 2), job(), job(), job()));
        PEWorkflowDAG.Node running = node(1);
        serverA.finish(node(0), InstanceStatus.FAILED);
        // The retry is saved, but the workflow can't be started. Meanwhile, b finishes and a is executed again.
        serverA.beforeSave = () -> serverA.lockFailures.put(wfInstanceId, new CannotAcquireLockException("lock wait timeout exceeded"));
        serverA.service.retryWorkflowInstance(wfInstanceId, APP_ID);
        serverB.finish(running, InstanceStatus.SUCCEED);
        assertWorkflow(WorkflowInstanceStatus.WAITING);
        assertNodes(InstanceStatus.RUNNING, InstanceStatus.SUCCEED, InstanceStatus.WAITING_DISPATCH);

        oneMinuteLater();
        serverB.checker.checkWorkflowInstance();

        assertWorkflow(WorkflowInstanceStatus.RUNNING);
        assertNodes(InstanceStatus.RUNNING, InstanceStatus.SUCCEED, InstanceStatus.WAITING_DISPATCH);
    }

    @Test
    void retriedWorkflowSucceedsIfNothingIsLeftToDo() {
        startWorkflow(dag(job()));
        serverA.finish(node(0), InstanceStatus.FAILED);
        serverA.service.markNodeAsSuccess(APP_ID, wfInstanceId, node(0).getNodeId());

        serverA.service.retryWorkflowInstance(wfInstanceId, APP_ID);

        assertWorkflow(WorkflowInstanceStatus.SUCCEED);
        assertEquals(1, dispatched.size());
    }

    @Test
    void workflowExceedingItsInstanceLimitFails() {
        startWorkflow(dag(job()));
        workflow.setMaxWfInstanceNum(1);
        Long running = wfInstanceId;
        wfInstanceId = serverB.manager.create(workflow, null, System.currentTimeMillis(), null);

        serverB.manager.start(workflow, wfInstanceId);

        assertWorkflow(WorkflowInstanceStatus.FAILED);
        assertEquals("too many instances(2>1)", wfInstance().getResult());
        wfInstanceId = running;
        assertWorkflow(WorkflowInstanceStatus.RUNNING);
    }

    @ParameterizedTest(name = "{0} -> node={1}, next={2}, workflow={3}")
    @CsvSource({
            "SUCCEED, SUCCEED, RUNNING, RUNNING",
            "FAILED, FAILED, WAITING_DISPATCH, FAILED",
            "STOPPED, STOPPED, WAITING_DISPATCH, STOPPED",
            // Canceling an instance doesn't notify its workflow at all.
            "CANCELED, STOPPED, WAITING_DISPATCH, STOPPED"
    })
    void finishedNodeUnknownToItsWorkflowIsSynced(InstanceStatus finished, InstanceStatus node, InstanceStatus next, WorkflowInstanceStatus expected) {
        startWorkflow(dag(edge(0, 1), job(), job()));
        // The server crashed after it had saved the instance, but before the workflow was updated.
        serverA.save(node(0), finished);
        serverB.checker.checkRunningWorkflowInstance();
        assertNodes(InstanceStatus.RUNNING, InstanceStatus.WAITING_DISPATCH);

        oneMinuteLater();
        serverB.checker.checkRunningWorkflowInstance();

        assertNodes(node, next);
        assertWorkflow(expected);
    }

    @Test
    void finishedNestedWorkflowUnknownToItsParentIsSynced() {
        WorkflowInfoDO child = saveWorkflow(dag(job()));
        startWorkflow(dag(edge(0, 1), nested(child), job()));
        WorkflowInstanceInfoDO childInstance = wfInstances.findByWfInstanceId(node(0).getInstanceId()).orElseThrow(AssertionError::new);
        childInstance.setStatus(WorkflowInstanceStatus.SUCCEED.getV());
        childInstance.setWfContext("{\"fromChild\":\"1\"}");
        wfInstances.saveAndFlush(childInstance);

        oneMinuteLater();
        serverB.checker.checkRunningWorkflowInstance();

        assertNodes(InstanceStatus.SUCCEED, InstanceStatus.RUNNING);
        assertEquals("1", JSON.parseObject(wfInstance().getWfContext()).getString("fromChild"));
    }

    @Test
    void runningWorkflowIsNotTouched() {
        startWorkflow(dag(edge(0, 2), edge(1, 2), job(), job(), job()));
        serverA.finish(node(0), InstanceStatus.SUCCEED);
        oneMinuteLater();
        String dag = wfInstance().getDag();

        serverB.checker.checkRunningWorkflowInstance();

        assertEquals(dag, wfInstance().getDag());
        assertEquals(2, dispatched.size());
    }

    /* ------------------------------ fixture ------------------------------ */

    private void oneMinuteLater() {
        Date earlier = new Date(System.currentTimeMillis() - 61_000);
        wfInstances.findAll().forEach(e -> {
            e.setGmtModified(earlier);
            e.setExpectedTriggerTime(earlier.getTime());
            wfInstances.saveAndFlush(e);
        });
        instances.findAll().forEach(e -> {
            e.setGmtModified(earlier);
            instances.saveAndFlush(e);
        });
    }

    private void startWorkflow(PEWorkflowDAG dag) {
        createWorkflow(dag);
        serverA.manager.start(workflow, wfInstanceId);
    }

    private void createWorkflow(PEWorkflowDAG dag) {
        workflow = saveWorkflow(dag);
        wfInstanceId = serverA.manager.create(workflow, null, System.currentTimeMillis(), null);
    }

    private WorkflowInfoDO saveWorkflow(PEWorkflowDAG dag) {
        WorkflowInfoDO wf = new WorkflowInfoDO();
        wf.setAppId(APP_ID);
        wf.setMaxWfInstanceNum(0);
        wf.setStatus(SwitchableStatus.ENABLE.getV());
        wf.setPeDAG(JSON.toJSONString(dag));
        return workflows.saveAndFlush(wf);
    }

    private PEWorkflowDAG dag(Object... elements) {
        List<PEWorkflowDAG.Node> dagNodes = Arrays.stream(elements).filter(PEWorkflowDAG.Node.class::isInstance).map(PEWorkflowDAG.Node.class::cast).collect(Collectors.toList());
        List<PEWorkflowDAG.Edge> edges = Arrays.stream(elements).filter(PEWorkflowDAG.Edge.class::isInstance).map(PEWorkflowDAG.Edge.class::cast).collect(Collectors.toList());
        edges.forEach(edge -> {
            edge.setFrom(dagNodes.get(edge.getFrom().intValue()).getNodeId());
            edge.setTo(dagNodes.get(edge.getTo().intValue()).getNodeId());
        });
        return new PEWorkflowDAG(dagNodes, edges);
    }

    /**
     * Refers to the index of the nodes, see {@link #dag}.
     */
    private static PEWorkflowDAG.Edge edge(int from, int to, String... property) {
        return new PEWorkflowDAG.Edge(from, to, property.length == 0 ? null : property[0]);
    }

    private PEWorkflowDAG.Node job() {
        return job(node -> {
        });
    }

    private PEWorkflowDAG.Node job(Consumer<WorkflowNodeInfoDO> customizer) {
        JobInfoDO job = new JobInfoDO();
        job.setAppId(APP_ID);
        job.setStatus(SwitchableStatus.ENABLE.getV());
        job.setTimeExpressionType(TimeExpressionType.WORKFLOW.getV());
        Long jobId = jobs.saveAndFlush(job).getId();
        return saveNode(WorkflowNodeType.JOB, customizer.andThen(node -> node.setJobId(jobId)));
    }

    private PEWorkflowDAG.Node nested(WorkflowInfoDO child) {
        return saveNode(WorkflowNodeType.NESTED_WORKFLOW, node -> node.setJobId(child.getId()));
    }

    private PEWorkflowDAG.Node decision(String script) {
        return saveNode(WorkflowNodeType.DECISION, node -> node.setNodeParams(script));
    }

    private PEWorkflowDAG.Node saveNode(WorkflowNodeType type, Consumer<WorkflowNodeInfoDO> customizer) {
        WorkflowNodeInfoDO node = new WorkflowNodeInfoDO();
        node.setAppId(APP_ID);
        node.setType(type.getCode());
        node.setEnable(true);
        node.setSkipWhenFailed(false);
        node.setGmtCreate(new Date());
        node.setGmtModified(new Date());
        customizer.accept(node);
        return new PEWorkflowDAG.Node(nodes.saveAndFlush(node).getId(), type.getCode());
    }

    private WorkflowInstanceInfoDO wfInstance() {
        assertDoesNotThrow(() -> concurrent.get(5, TimeUnit.SECONDS));
        return wfInstances.findByWfInstanceId(wfInstanceId).orElseThrow(AssertionError::new);
    }

    private PEWorkflowDAG.Node node(int index) {
        return JSON.parseObject(wfInstance().getDag(), PEWorkflowDAG.class).getNodes().get(index);
    }

    private void assertNodes(InstanceStatus... expected) {
        List<InstanceStatus> actual = JSON.parseObject(wfInstance().getDag(), PEWorkflowDAG.class).getNodes().stream().map(e -> InstanceStatus.of(e.getStatus())).collect(Collectors.toList());
        assertEquals(Arrays.asList(expected), actual);
    }

    private void assertWorkflow(WorkflowInstanceStatus expected) {
        assertEquals(expected, WorkflowInstanceStatus.of(wfInstance().getStatus()));
    }

    /**
     * An instance which is unknown to its workflow is still dispatched by the recovery scan.
     */
    private void assertNoInstanceIsLeft() {
        List<InstanceInfoDO> left = instances.findAll().stream().filter(e -> InstanceStatus.GENERALIZED_RUNNING_STATUS.contains(e.getStatus())).collect(Collectors.toList());
        assertEquals(Collections.emptyList(), left);
    }

    private class Server {

        private final DispatchService dispatcher = mock(DispatchService.class);
        private final InstanceService instanceService;
        private final WorkflowInstanceManager manager;
        private final WorkflowInstanceService service;
        private final InstanceStatusCheckService checker;
        private final WorkflowInstanceUpdater updater;
        private Runnable beforeSave;
        private RuntimeException instanceCreationFailure;
        private final Map<Long, RuntimeException> lockFailures = new HashMap<>();

        private Server(long id) {
            ServerInfo info = new ServerInfo();
            info.setId(id);
            ServerInfoService serverInfoService = mock(ServerInfoService.class);
            when(serverInfoService.fetchCurrentServerInfo()).thenReturn(info);
            IdGenerateService ids = new IdGenerateService(serverInfoService);

            WorkflowInstanceInfoRepository repository = mock(WorkflowInstanceInfoRepository.class, delegatesTo(wfInstances));
            doAnswer(call -> {
                Runnable action = beforeSave;
                beforeSave = null;
                if (action != null) {
                    action.run();
                }
                return wfInstances.saveAndFlush(call.getArgument(0));
            }).when(repository).saveAndFlush(any());
            doAnswer(call -> {
                if (lockFailures.containsKey(call.<Long>getArgument(0))) {
                    throw lockFailures.get(call.<Long>getArgument(0));
                }
                return wfInstances.findWithLockByWfInstanceId(call.getArgument(0));
            }).when(repository).findWithLockByWfInstanceId(any());
            InstanceInfoRepository instanceRepository = mock(InstanceInfoRepository.class, delegatesTo(instances));
            doAnswer(call -> {
                if (instanceCreationFailure != null) {
                    throw instanceCreationFailure;
                }
                return instances.save(call.getArgument(0));
            }).when(instanceRepository).save(any());

            doAnswer(call -> {
                Long instanceId = call.getArgument(1);
                dispatched.add(instanceId);
                // Reports are handled by other threads, or even by another server.
                if (otherThread.submit(() -> instances.findByInstanceId(instanceId)).get(5, TimeUnit.SECONDS) == null) {
                    dispatchedTooEarly.add(instanceId);
                }
                return null;
            }).when(dispatcher).dispatch(any(), any(), any(), any());

            InstanceManager instanceManager = mock(InstanceManager.class);
            doAnswer(call -> {
                getManager().move(call.getArgument(1), call.getArgument(0), call.getArgument(2), call.getArgument(3));
                return null;
            }).when(instanceManager).processFinishedInstance(any(), any(), any(), any());
            TransportService transport = mock(TransportService.class);
            when(transport.defaultProtocol()).thenReturn(new ProtocolInfo());
            instanceService = new InstanceService(transport, dispatcher, ids, instanceManager, jobs, instanceRepository, mock(WorkerClusterQueryService.class), mock(InstanceLogService.class));

            updater = new WorkflowInstanceUpdater(transactions, repository);
            WorkflowNodeHandleService nodeHandler = new WorkflowNodeHandleService(Collections.singletonList(new DecisionNodeHandler()),
                    Arrays.asList(new JobNodeHandler(jobs), new NestedWorkflowNodeHandler(workflows, repository)), repository, updater);
            manager = new WorkflowInstanceManager(alarms, ids, jobs, mock(UserService.class), workflows, repository, nodes, instances, nodeHandler, updater);
            service = new WorkflowInstanceService(instanceService, repository, manager, workflows, updater);
            AppInfoRepository apps = mock(AppInfoRepository.class);
            when(apps.listAppIdByCurrentServer(any())).thenReturn(Collections.singletonList(APP_ID));
            checker = new InstanceStatusCheckService(transport, dispatcher, instanceManager, manager, mock(AppOwnershipService.class),
                    apps, jobs, instances, workflows, repository);
        }

        private WorkflowInstanceManager getManager() {
            return manager;
        }

        private void finish(PEWorkflowDAG.Node node, InstanceStatus status) {
            save(node, status);
            manager.move(wfInstanceId, node.getInstanceId(), status, "result");
        }

        private void save(PEWorkflowDAG.Node node, InstanceStatus status) {
            InstanceInfoDO instance = instances.findByInstanceId(node.getInstanceId());
            instance.setStatus(status.getV());
            instance.setGmtModified(new Date());
            instances.saveAndFlush(instance);
        }

        /**
         * Lets another server handle the same workflow instance after this one has read it, but before it writes it back.
         */
        private void raceBeforeSave(Runnable concurrentAction) {
            beforeSave = () -> {
                concurrent = otherThread.submit(concurrentAction);
                try {
                    concurrent.get(500, TimeUnit.MILLISECONDS);
                } catch (TimeoutException ignore) {
                    // It has to wait for this server.
                } catch (Exception e) {
                    throw new IllegalStateException(e);
                }
            };
        }
    }
}

package tech.powerjob.worker.core.tracker.processor;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import tech.powerjob.common.PowerSerializable;
import tech.powerjob.common.enums.ExecuteType;
import tech.powerjob.common.enums.ProcessorType;
import tech.powerjob.remote.framework.base.URL;
import tech.powerjob.remote.framework.transporter.Protocol;
import tech.powerjob.remote.framework.transporter.Transporter;
import tech.powerjob.worker.common.WorkerRuntime;
import tech.powerjob.worker.core.tracker.manager.ProcessorTrackerManager;
import tech.powerjob.worker.pojo.model.InstanceInfo;
import tech.powerjob.worker.pojo.request.ProcessorTrackerStatusReportReq;
import tech.powerjob.worker.pojo.request.TaskTrackerStartTaskReq;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.util.Collections;
import java.util.concurrent.*;

import static org.junit.jupiter.api.Assertions.*;

/**
 * If a ProcessorTracker has had nothing to do for 2 minutes, it tells the TaskTracker and destroys itself.
 *
 * @author Echo009
 * @since 2026/12/29
 */
class ProcessorTrackerIdleTest {

    private static final long INSTANCE_ID = 1134L;
    private static final String WORKER = "127.0.0.1:27777";
    private static final String OTHER_WORKER = "127.0.0.1:27778";

    private final BlockingQueue<ProcessorTrackerStatusReportReq> reports = new LinkedBlockingQueue<>();
    private ProcessorTracker tracker;

    @AfterEach
    void tearDown() {
        tracker.destroy();
    }

    @Test
    void idleProcessorTrackerTellsTheTaskTrackerAndDestroysItself() throws Exception {
        start(OTHER_WORKER);

        checkAfterIdleMinutes(3);

        ProcessorTrackerStatusReportReq report = reports.remove();
        assertEquals(ProcessorTrackerStatusReportReq.IDLE, report.getType());
        assertEquals(INSTANCE_ID, report.getInstanceId());
        assertEquals(WORKER, report.getAddress());
        assertEquals(Collections.emptyList(), ProcessorTrackerManager.removeProcessorTracker(INSTANCE_ID));
    }

    @Test
    void processorTrackerIsKeptIfItHasOnlyBeenIdleForAShortTime() throws Exception {
        start(OTHER_WORKER);

        checkAfterIdleMinutes(1);

        assertKept();
    }

    /**
     * Otherwise the last task could be lost, because it is always executed by the worker of the TaskTracker. GitHub#1033
     */
    @Test
    void processorTrackerIsKeptOnTheWorkerOfTheTaskTracker() throws Exception {
        start(WORKER);

        checkAfterIdleMinutes(3);

        assertKept();
    }

    private void assertKept() {
        assertEquals(ProcessorTrackerStatusReportReq.LOAD, reports.remove().getType());
        assertEquals(Collections.singletonList(tracker), ProcessorTrackerManager.removeProcessorTracker(INSTANCE_ID));
    }

    private void start(String taskTrackerAddress) throws Exception {
        InstanceInfo instanceInfo = new InstanceInfo();
        instanceInfo.setInstanceId(INSTANCE_ID);
        instanceInfo.setExecuteType(ExecuteType.MAP_REDUCE.name());
        instanceInfo.setProcessorType(ProcessorType.BUILT_IN.name());
        instanceInfo.setThreadConcurrency(1);
        instanceInfo.setInstanceTimeoutMS(600000);
        TaskTrackerStartTaskReq req = new TaskTrackerStartTaskReq();
        req.setInstanceInfo(instanceInfo);
        req.setTaskTrackerAddress(taskTrackerAddress);

        WorkerRuntime runtime = new WorkerRuntime();
        runtime.setWorkerAddress(WORKER);
        runtime.setProcessorLoader(definition -> null);
        runtime.setTransporter(new RecordingTransporter());
        tracker = ProcessorTrackerManager.getProcessorTracker(INSTANCE_ID, taskTrackerAddress, () -> new ProcessorTracker(req, runtime));

        // The first check is done at once, the next one after 10 s.
        assertNotNull(reports.poll(5, TimeUnit.SECONDS));
    }

    /**
     * Checks the status as if it had been idle for so long, without waiting.
     */
    private void checkAfterIdleMinutes(int minutes) throws Exception {
        Field lastIdleTime = ProcessorTracker.class.getDeclaredField("lastIdleTime");
        lastIdleTime.setAccessible(true);
        lastIdleTime.set(tracker, System.currentTimeMillis() - TimeUnit.MINUTES.toMillis(minutes));

        Constructor<?> checker = Class.forName(ProcessorTracker.class.getName() + "$CheckerAndReporter").getDeclaredConstructor(ProcessorTracker.class);
        checker.setAccessible(true);
        ((Runnable) checker.newInstance(tracker)).run();
    }

    private class RecordingTransporter implements Transporter {

        @Override
        public Protocol getProtocol() {
            throw new UnsupportedOperationException();
        }

        @Override
        public void tell(URL url, PowerSerializable request) {
            reports.add((ProcessorTrackerStatusReportReq) request);
        }

        @Override
        public <T> CompletionStage<T> ask(URL url, PowerSerializable request, Class<T> clz) {
            throw new UnsupportedOperationException();
        }
    }
}

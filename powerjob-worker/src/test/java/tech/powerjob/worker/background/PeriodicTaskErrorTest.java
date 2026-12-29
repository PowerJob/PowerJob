package tech.powerjob.worker.background;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import tech.powerjob.common.enhance.SafeRunnable;
import tech.powerjob.common.enhance.SafeRunnableWrapper;
import tech.powerjob.common.model.WorkerAppInfo;
import tech.powerjob.worker.background.discovery.PowerJobServerDiscoveryService;
import tech.powerjob.worker.background.discovery.ServerDiscoveryService;
import tech.powerjob.worker.background.heartbeat.WorkerHealthReporter;
import tech.powerjob.worker.common.PowerJobWorkerConfig;
import tech.powerjob.worker.common.WorkerRuntime;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/**
 * A thread pool silently cancels a periodic task which throws anything, so an error must not get out of it. GitHub#1075
 *
 * @author Echo009
 * @since 2026/12/29
 */
class PeriodicTaskErrorTest {

    /**
     * Executes periodic tasks every 10 milliseconds, whatever their period is.
     */
    private final ScheduledExecutorService pool = new ScheduledThreadPoolExecutor(1) {
        @Override
        public ScheduledFuture<?> scheduleAtFixedRate(Runnable command, long initialDelay, long period, TimeUnit unit) {
            return super.scheduleAtFixedRate(command, 0, 10, TimeUnit.MILLISECONDS);
        }
    };
    private final CountDownLatch executions = new CountDownLatch(3);

    @AfterEach
    void tearDown() {
        pool.shutdownNow();
    }

    @Test
    void heartbeatGoesOn() throws Exception {
        WorkerRuntime runtime = new WorkerRuntime();
        runtime.setServerDiscoveryService(new ServerDiscoveryService() {
            @Override
            public WorkerAppInfo assertApp() {
                throw new UnsupportedOperationException();
            }

            @Override
            public String getCurrentServerAddress() {
                failFirstTime();
                return null;
            }

            @Override
            public void timingCheck(ScheduledExecutorService timingPool) {
                throw new UnsupportedOperationException();
            }
        });

        assertGoesOnAndLogsError(SafeRunnable.class, () -> pool.scheduleAtFixedRate(new WorkerHealthReporter(runtime), 0, 10, TimeUnit.SECONDS));
    }

    @Test
    void wrappedTaskGoesOn() throws Exception {
        assertGoesOnAndLogsError(SafeRunnableWrapper.class, () -> pool.scheduleAtFixedRate(new SafeRunnableWrapper(this::failFirstTime), 0, 1, TimeUnit.SECONDS));
    }

    @Test
    void serverDiscoveryGoesOn() throws Exception {
        PowerJobWorkerConfig config = new PowerJobWorkerConfig() {
            private boolean started;

            @Override
            public String getAppName() {
                // The first discovery is executed by the thread which starts the worker.
                if (started) {
                    failFirstTime();
                }
                started = true;
                return null;
            }
        };
        config.setAllowLazyConnectServer(true);

        assertGoesOnAndLogsError(PowerJobServerDiscoveryService.class, () -> new PowerJobServerDiscoveryService(config).timingCheck(pool));
    }

    private void failFirstTime() {
        boolean first = executions.getCount() == 3;
        executions.countDown();
        if (first) {
            throw new NoClassDefFoundError("first execution");
        }
    }

    private void assertGoesOnAndLogsError(Class<?> loggedBy, Runnable start) throws Exception {
        Logger logger = (Logger) LoggerFactory.getLogger(loggedBy);
        ListAppender<ILoggingEvent> logs = new ListAppender<>();
        logs.start();
        logger.addAppender(logs);
        try {
            start.run();
            assertTrue(executions.await(5, TimeUnit.SECONDS), "remaining executions: " + executions.getCount());
        } finally {
            logger.detachAppender(logs);
        }
        pool.shutdownNow();
        assertTrue(pool.awaitTermination(5, TimeUnit.SECONDS));
        assertEquals(1, logs.list.stream().filter(e -> e.getThrowableProxy() != null)
                .filter(e -> NoClassDefFoundError.class.getName().equals(e.getThrowableProxy().getClassName())).count());
    }
}

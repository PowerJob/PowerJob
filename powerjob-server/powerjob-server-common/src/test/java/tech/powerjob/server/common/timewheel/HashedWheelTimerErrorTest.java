package tech.powerjob.server.common.timewheel;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.AppenderBase;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.util.ReflectionTestUtils.getField;
import static org.springframework.test.util.ReflectionTestUtils.setField;

/**
 * The indicator is the only thread which triggers the tasks, it has to survive any error
 *
 * @author Echo009
 * @since 2026-12-29
 */
class HashedWheelTimerErrorTest {

    private static final long TICK_MS = 10;
    private static final int TICKS_PER_WHEEL = 1024;

    private HashedWheelTimer timer;
    private RecordingAppender appender;

    @AfterEach
    void tearDown() {
        if (appender != null) {
            logger().detachAppender(appender);
        }
        ((AtomicBoolean) getField(getField(timer, "indicator"), "stop")).set(true);
        ExecutorService pool = (ExecutorService) getField(timer, "taskProcessPool");
        if (pool != null) {
            pool.shutdownNow();
        }
    }

    @Test
    void errorOfOneTaskIsLoggedAndTheNextTaskStillRuns() throws Exception {
        timer = new HashedWheelTimer(TICK_MS, TICKS_PER_WHEEL);
        recordLogs(false);
        Error error = new NoClassDefFoundError("simulated");

        timer.schedule(() -> { throw error; }, 50, TimeUnit.MILLISECONDS);

        assertNextTaskRuns();
        assertEquals(1, appender.errors.size());
        assertEquals("simulated", appender.errors.get(0).getThrowableProxy().getMessage());
    }

    @Test
    void taskStillRunsAfterThePoolFailedToCreateAThread() throws Exception {
        timer = new HashedWheelTimer(TICK_MS, TICKS_PER_WHEEL, 1);
        CountDownLatch failed = new CountDownLatch(1);
        ((ThreadPoolExecutor) getField(timer, "taskProcessPool")).setThreadFactory(r -> new Thread(r) {
            @Override
            public synchronized void start() {
                if (failed.getCount() > 0) {
                    failed.countDown();
                    throw new OutOfMemoryError("unable to create new native thread");
                }
                super.start();
            }
        });

        timer.schedule(() -> { }, 50, TimeUnit.MILLISECONDS);
        assertTrue(failed.await(5, TimeUnit.SECONDS));

        assertNextTaskRuns();
    }

    /**
     * Logging needs memory too, so it fails as well when the heap is exhausted
     */
    @Test
    void indicatorSurvivesWhenLoggingFailsToo() throws Exception {
        timer = new HashedWheelTimer(TICK_MS, TICKS_PER_WHEEL);
        recordLogs(true);

        timer.schedule(() -> { throw new NoClassDefFoundError("simulated"); }, 50, TimeUnit.MILLISECONDS);

        assertNextTaskRuns();
        assertEquals(1, appender.errors.size());
    }

    /**
     * If the failed tick were skipped, its tasks would have to wait for another revolution, which takes 10 seconds.
     * It is not retried at once, or the log would be flooded while the error persists
     */
    @Test
    void failedTickIsRetriedAfterAPause() throws Exception {
        timer = new HashedWheelTimer(TICK_MS, TICKS_PER_WHEEL);
        Object indicator = getField(timer, "indicator");
        CountDownLatch executed = new CountDownLatch(1);
        AtomicReference<TimerFuture> future = new AtomicReference<>();
        AtomicLong failedAt = new AtomicLong();
        setField(timer, "waitingTasks", new LinkedBlockingQueue<Object>() {
            @Override
            public Object poll() {
                long tick = (long) getField(indicator, "tick");
                // totalTicks is 0 until the task is pushed to its bucket
                if (tick > 0 && future.get() != null && tick == (long) getField(future.get(), "totalTicks")
                        && failedAt.compareAndSet(0, System.nanoTime())) {
                    throw new NoClassDefFoundError("simulated");
                }
                return super.poll();
            }
        });
        future.set(timer.schedule(executed::countDown, 300, TimeUnit.MILLISECONDS));

        assertTrue(executed.await(5, TimeUnit.SECONDS), "the task of the failed tick did not run in time");
        long pauseMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - failedAt.get());
        assertTrue(failedAt.get() != 0 && pauseMs >= 900, "retried after " + pauseMs + " ms");
    }

    private void assertNextTaskRuns() throws InterruptedException {
        // later than the failed task, but on the same wheel revolution
        CountDownLatch executed = new CountDownLatch(1);
        timer.schedule(executed::countDown, 100, TimeUnit.MILLISECONDS);
        assertTrue(executed.await(5, TimeUnit.SECONDS), "the indicator thread is gone");
    }

    private void recordLogs(boolean fail) {
        appender = new RecordingAppender(fail);
        appender.start();
        logger().addAppender(appender);
    }

    private static Logger logger() {
        return (Logger) LoggerFactory.getLogger(HashedWheelTimer.class);
    }

    private static final class RecordingAppender extends AppenderBase<ILoggingEvent> {

        private final List<ILoggingEvent> errors = new CopyOnWriteArrayList<>();
        private final boolean fail;

        private RecordingAppender(boolean fail) {
            this.fail = fail;
        }

        @Override
        protected void append(ILoggingEvent event) {
            errors.add(event);
            if (fail) {
                throw new NoClassDefFoundError("logging failed");
            }
        }
    }
}

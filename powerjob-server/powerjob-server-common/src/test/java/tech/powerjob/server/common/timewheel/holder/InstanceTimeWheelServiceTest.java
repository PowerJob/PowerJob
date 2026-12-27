package tech.powerjob.server.common.timewheel.holder;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import tech.powerjob.server.common.timewheel.TimerFuture;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class InstanceTimeWheelServiceTest {

    private static final AtomicLong IDS = new AtomicLong(900_000_000_000_000_000L);
    private final long instanceId = IDS.incrementAndGet();

    @AfterEach
    void cancelPendingTask() {
        TimerFuture pending = InstanceTimeWheelService.fetchTimerFuture(instanceId);
        if (pending != null) {
            pending.cancel();
        }
    }

    @Test
    void cancelRemovesSlowTimerFutureFromCargo() {
        assertCancellationRemovesFuture(120_000L);
    }

    @Test
    void cancelRemovesFastTimerFutureFromCargo() {
        assertCancellationRemovesFuture(30_000L);
    }

    @Test
    void uncanceledTaskRunsAndIsRemovedFromCargo() throws InterruptedException {
        CountDownLatch executed = new CountDownLatch(1);
        InstanceTimeWheelService.schedule(instanceId, 1_500L, executed::countDown);
        assertNotNull(InstanceTimeWheelService.fetchTimerFuture(instanceId));

        assertTrue(executed.await(10, TimeUnit.SECONDS), "The scheduled task did not run in time");
        assertNull(InstanceTimeWheelService.fetchTimerFuture(instanceId));
    }

    private void assertCancellationRemovesFuture(long delayMs) {
        InstanceTimeWheelService.schedule(instanceId, delayMs, () -> { });
        TimerFuture future = InstanceTimeWheelService.fetchTimerFuture(instanceId);
        assertNotNull(future);

        assertTrue(future.cancel());
        assertNull(InstanceTimeWheelService.fetchTimerFuture(instanceId));
        assertTrue(future.isCancelled());
        assertFalse(future.cancel());
    }
}

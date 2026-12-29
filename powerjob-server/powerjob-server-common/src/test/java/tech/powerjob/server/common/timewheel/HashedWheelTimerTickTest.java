package tech.powerjob.server.common.timewheel;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.springframework.test.util.ReflectionTestUtils.getField;
import static org.springframework.test.util.ReflectionTestUtils.invokeMethod;
import static org.springframework.test.util.ReflectionTestUtils.setField;

class HashedWheelTimerTickTest {

    @ParameterizedTest(name = "target {0} ticks from drain, fires {1} ticks after drain")
    @CsvSource({
            "-1, 0", // the target bucket has already been visited
            " 0, 0", // current tick
            " 1, 1", // next tick
            " 4, 4"  // same bucket on the next revolution
    })
    void runsOnceOnTheFirstEligibleTick(int ticksUntilDue, int expectedDelay) {
        HashedWheelTimer timer = new HashedWheelTimer(1, 4);
        Object indicator = getField(timer, "indicator");
        // Stop and join the indicator before driving the inline timer synchronously.
        ((AtomicBoolean) getField(indicator, "stop")).set(true);
        invokeMethod(indicator, "getUnprocessedTasks");

        AtomicInteger calls = new AtomicInteger();
        TimerFuture future = timer.schedule(calls::incrementAndGet, 100, TimeUnit.MILLISECONDS);
        // One millisecond per tick. Anchor the drain to the actual deadline, independent of wall time.
        long targetTick = (long) getField(future, "targetTime") - (long) getField(timer, "startTime");
        long drainTick = targetTick - ticksUntilDue;
        setField(indicator, "tick", drainTick);
        invokeMethod(indicator, "pushTaskToBucket");

        Object[] wheel = (Object[]) getField(timer, "wheel");
        for (int step = 0; step <= expectedDelay + wheel.length; step++) {
            long tick = drainTick + step;
            invokeMethod(wheel[(int) (tick % wheel.length)], "expireTimerTasks", tick);
            assertEquals(step < expectedDelay ? 0 : 1, calls.get(), "tick " + tick);
        }
    }
}

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import tech.powerjob.common.utils.SegmentLock;

import java.util.concurrent.*;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 分段锁测试
 *
 * @author tjq
 * @since 2020/6/15
 */
public class SegmentLockTest {

    private final SegmentLock lock = new SegmentLock(4);
    private final ExecutorService pool = Executors.newSingleThreadExecutor();

    @AfterEach
    public void tearDown() {
        pool.shutdownNow();
    }

    @Test
    public void testLock() throws Exception {
        lock.lockInterruptibleSafe(1);

        // 其他分段不受影响
        pool.submit(() -> lock.lockInterruptibleSafe(2)).get(5, TimeUnit.SECONDS);
        // 5 与 1 属于同一个分段
        Future<?> sameSegment = pool.submit(() -> lock.lockInterruptibleSafe(5));
        assertThrows(TimeoutException.class, () -> sameSegment.get(50, TimeUnit.MILLISECONDS));
    }

    @Test
    public void testUnLock() throws Exception {
        lock.lockInterruptibleSafe(1);
        Future<?> waiting = pool.submit(() -> lock.lockInterruptibleSafe(1));
        assertThrows(TimeoutException.class, () -> waiting.get(50, TimeUnit.MILLISECONDS));

        lock.unlock(1);
        waiting.get(5, TimeUnit.SECONDS);
    }

    @Test
    public void testInterrupt() throws Exception {
        lock.lockInterruptibleSafe(1);
        Future<?> waiting = pool.submit(() -> {
            assertThrows(InterruptedException.class, () -> lock.lockInterruptible(1));
        });
        assertThrows(TimeoutException.class, () -> waiting.get(50, TimeUnit.MILLISECONDS));

        pool.shutdownNow();
        waiting.get(5, TimeUnit.SECONDS);
    }

}

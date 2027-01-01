package tech.powerjob.server.core.uid;

import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/**
 * @author Echo009
 * @since 2026/12/31
 */
class SnowFlakeIdGeneratorTest {

    /**
     * 每毫秒最多 64 个，数量要足够多，才能覆盖序列号用完的情况
     */
    private static final int COUNT = 1000;

    private static final long MACHINE_ID = 1;

    private final SnowFlakeIdGenerator generator = new SnowFlakeIdGenerator(0, MACHINE_ID);

    @Test
    void idsAreUniqueAndIncreasing() {
        assertIncreasing(generator.nextId());
    }

    /**
     * 让生成器停在一小时后、已经用到第 5 个序列号，相当于之后时钟回拨了一小时
     */
    @Test
    void idsAreUniqueAndIncreasingAfterTheClockMovesBackwards() {
        long timestamp = System.currentTimeMillis() + TimeUnit.HOURS.toMillis(1);
        ReflectionTestUtils.setField(generator, "lastTimestamp", timestamp);
        ReflectionTestUtils.setField(generator, "sequence", 5L);

        // 回拨前的最后一个 ID：时间、机器 ID、序列号
        assertIncreasing((timestamp - 1555776000000L) << 22 | MACHINE_ID << 6 | 5);
    }

    private void assertIncreasing(long last) {
        for (int i = 0; i < COUNT; i++) {
            long id = generator.nextId();
            assertTrue(id > last, id + " is not greater than " + last);
            // 缺少机器 ID 时，不同的 Server 会生成相同的 ID
            assertEquals(MACHINE_ID, id >> 6 & 0x3FFF);
            last = id;
        }
    }
}

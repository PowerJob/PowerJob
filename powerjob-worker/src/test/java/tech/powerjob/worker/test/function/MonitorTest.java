package tech.powerjob.worker.test.function;

import com.google.common.collect.Lists;
import org.junit.jupiter.api.Test;
import tech.powerjob.common.model.SystemMetrics;
import tech.powerjob.worker.common.utils.SystemInfoUtils;

import java.util.Collections;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 测试监控指标
 *
 * @author tjq
 * @since 2020/8/1
 */
public class MonitorTest {

    @Test
    public void testFetchMetrics() {
        SystemMetrics metrics = SystemInfoUtils.getSystemMetrics();

        assertTrue(metrics.getCpuProcessors() > 0, metrics::toString);
        assertTrue(metrics.getJvmUsedMemory() > 0, metrics::toString);
        assertTrue(metrics.getJvmUsedMemory() <= metrics.getJvmMaxMemory(), metrics::toString);
        assertTrue(metrics.getDiskUsed() > 0, metrics::toString);
        assertTrue(metrics.getDiskUsed() <= metrics.getDiskTotal(), metrics::toString);
    }

    /**
     * 评分 = 空闲内存 * 2 + 空闲 CPU，取整
     */
    @Test
    public void testCalculateScore() {
        // (4 - 1.5) * 2 + (8 - 2.5) = 10.5
        assertEquals(10, metrics(2.5).calculateScore());
        // 读不到 CPU 负载时，CPU 部分按 1 计算：(4 - 1.5) * 2 + 1 = 6
        assertEquals(6, metrics(-1).calculateScore());
    }

    @Test
    public void testSortMetrics() {
        SystemMetrics high = metrics(1);
        SystemMetrics low = metrics(7);
        List<SystemMetrics> list = Lists.newArrayList(low, high);

        Collections.sort(list);
        assertSame(high, list.get(0));
        assertSame(low, list.get(1));
    }

    @Test
    public void testAvailable() {
        // 空闲：CPU 5.5 核，内存 2.5 GB，磁盘 60 GB
        SystemMetrics metrics = metrics(2.5);
        assertTrue(metrics.available(5, 2, 50));
        assertFalse(metrics.available(6, 2, 50), "CPU");
        assertFalse(metrics.available(5, 3, 50), "memory");
        assertFalse(metrics.available(5, 2, 70), "disk");

        // 读不到 CPU 负载时，不检查 CPU
        assertTrue(metrics(-1).available(100, 2, 50));
    }

    private static SystemMetrics metrics(double cpuLoad) {
        SystemMetrics metrics = new SystemMetrics();
        metrics.setCpuProcessors(8);
        metrics.setCpuLoad(cpuLoad);
        metrics.setJvmMaxMemory(4);
        metrics.setJvmUsedMemory(1.5);
        metrics.setDiskTotal(100);
        metrics.setDiskUsed(40);
        return metrics;
    }
}

package tech.powerjob.worker.test.function;

import org.junit.jupiter.api.Test;
import tech.powerjob.worker.common.utils.LRUCache;

import java.util.HashSet;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/**
 * LRU cache test
 *
 * @author tjq
 * @since 2020/6/26
 */
public class LRUCacheTest {

    @Test
    public void testCache() {
        LRUCache<Long, String> cache = new LRUCache<>(10);
        for (long i = 0; i < 10; i++) {
            cache.put(i, "STR:" + i);
        }
        // 0 变成最近使用的，最久未使用的是 1
        assertEquals("STR:0", cache.get(0L));
        cache.put(10L, "STR:10");

        assertNull(cache.get(1L));
        assertEquals("STR:0", cache.get(0L));

        Set<Long> keys = new HashSet<>();
        cache.forEach((x, y) -> {
            assertEquals("STR:" + x, y);
            keys.add(x);
        });
        assertEquals(10, keys.size());
    }

}

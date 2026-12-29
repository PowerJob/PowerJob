package tech.powerjob.server.core.scheduler;

import org.junit.jupiter.api.Test;

import java.lang.reflect.Constructor;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/**
 * @author Echo009
 * @since 2026/12/29
 */
class CoreScheduleTaskManagerTest {

    /**
     * Otherwise the thread ends, and its work isn't done until the server is restarted. GitHub#1075
     */
    @Test
    void threadGoesOnAfterAnErrorAndStopsWhenInterrupted() throws Exception {
        CountDownLatch executions = new CountDownLatch(3);
        Thread thread = new Thread(loop(10L, () -> {
            boolean first = executions.getCount() == 3;
            executions.countDown();
            if (first) {
                throw new NoClassDefFoundError("first execution");
            }
        }));
        thread.start();
        try {
            assertTrue(executions.await(5, TimeUnit.SECONDS), "remaining executions: " + executions.getCount());
        } finally {
            thread.interrupt();
        }
        thread.join(5000);
        assertFalse(thread.isAlive());
    }

    private static Runnable loop(Long interval, Runnable task) throws Exception {
        Class<?> loop = Class.forName(CoreScheduleTaskManager.class.getName() + "$LoopRunnable");
        Constructor<?> constructor = loop.getDeclaredConstructor(String.class, Long.class, Runnable.class);
        constructor.setAccessible(true);
        return (Runnable) constructor.newInstance("test", interval, task);
    }
}

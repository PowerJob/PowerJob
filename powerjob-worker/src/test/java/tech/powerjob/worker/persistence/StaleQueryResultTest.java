package tech.powerjob.worker.persistence;

import org.junit.jupiter.api.Test;
import tech.powerjob.worker.common.constants.StoreStrategy;
import tech.powerjob.worker.common.constants.TaskStatus;

import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.LockSupport;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static tech.powerjob.worker.persistence.InterceptedDatabase.tasks;

/**
 * A query which starts after a commit has to see it. H2 may keep returning an older result to the same connection, if an earlier execution of that query met the commit.
 *
 * @author Echo009
 * @since 2027/01/01
 */
class StaleQueryResultTest {

    private static final long INSTANCE_ID = 3894L;
    /**
     * About one commit in ten meets a query, far fewer if there is only one CPU.
     */
    private static final int TASK_COUNT = 500;

    @Test
    void finishedTasksAreCountedInMemory() throws Exception {
        assertEveryCommitIsVisible(StoreStrategy.MEMORY);
    }

    @Test
    void finishedTasksAreCountedOnDisk() throws Exception {
        assertEveryCommitIsVisible(StoreStrategy.DISK);
    }

    /**
     * One thread finishes the tasks one by one, while another one keeps counting, so that many commits meet a query. The next task is not finished until a query which started after the commit has returned.
     */
    private static void assertEveryCommitIsVisible(StoreStrategy strategy) throws Exception {
        InterceptedDatabase database = new InterceptedDatabase(strategy);
        List<TaskDO> tasks = tasks(INSTANCE_ID, TASK_COUNT);
        database.batchSave(tasks);

        AtomicInteger committed = new AtomicInteger();
        AtomicInteger checked = new AtomicInteger();
        CompletableFuture<Void> counting = CompletableFuture.runAsync(() -> {
            while (checked.get() < TASK_COUNT) {
                int expected = committed.get();
                long counted = database.countTasks(INSTANCE_ID, TaskStatus.WORKER_PROCESS_SUCCESS);
                // The next commit may already be visible.
                assertEquals(expected, Math.min(expected, counted), "finished tasks after " + expected + " commits");
                checked.set(expected);
            }
        });
        for (int i = 0; i < TASK_COUNT && !counting.isDone(); i++) {
            database.updateTaskStatus(INSTANCE_ID, tasks.get(i).getTaskId(), TaskStatus.WORKER_PROCESS_SUCCESS.getValue(), System.currentTimeMillis(), "");
            committed.set(i + 1);
            while (checked.get() <= i && !counting.isDone()) {
                LockSupport.parkNanos(1000);
            }
        }
        counting.get(10, TimeUnit.SECONDS);
    }
}

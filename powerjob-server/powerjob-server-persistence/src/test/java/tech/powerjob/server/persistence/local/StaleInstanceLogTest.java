package tech.powerjob.server.persistence.local;

import org.apache.commons.io.FileUtils;
import org.junit.jupiter.api.Test;
import org.springframework.boot.orm.jpa.EntityManagerFactoryBuilder;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.orm.jpa.vendor.HibernateJpaVendorAdapter;
import org.springframework.transaction.support.TransactionTemplate;
import tech.powerjob.server.persistence.config.LocalJpaConfig;
import tech.powerjob.server.persistence.config.MultiDatasourceConfig;

import javax.sql.DataSource;
import java.io.File;
import java.util.Collections;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.LockSupport;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * A query which starts after a commit has to see it. H2 may keep returning an older result to the same connection, if an earlier execution of that query met the commit.
 *
 * @author Echo009
 * @since 2027/01/01
 */
class StaleInstanceLogTest {

    private static final long INSTANCE_ID = 3894L;
    private static final int LOG_COUNT = 200;

    /**
     * The database, the repository and the transactions are the ones of the server.
     */
    @Test
    void everyCommittedLogIsRead() throws Exception {
        try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext()) {
            context.registerBean(EntityManagerFactoryBuilder.class, () -> new EntityManagerFactoryBuilder(new HibernateJpaVendorAdapter(), Collections.emptyMap(), null));
            context.register(MultiDatasourceConfig.class, LocalJpaConfig.class);
            context.refresh();
            String database = new JdbcTemplate(context.getBean("omsLocalDatasource", DataSource.class)).queryForObject("CALL DATABASE_PATH()", String.class);
            try {
                assertEveryCommitIsVisible(context.getBean(LocalInstanceLogRepository.class), context.getBean("localTransactionTemplate", TransactionTemplate.class));
            } finally {
                context.close();
                FileUtils.deleteDirectory(new File(database).getParentFile());
            }
        }
    }

    /**
     * One thread saves the logs one by one, while another one keeps reading them, so that many commits meet a query. The next log is not saved until a query which started after the commit has returned.
     */
    private static void assertEveryCommitIsVisible(LocalInstanceLogRepository repository, TransactionTemplate transaction) throws Exception {
        AtomicInteger committed = new AtomicInteger();
        AtomicInteger checked = new AtomicInteger();
        CompletableFuture<Void> reading = CompletableFuture.runAsync(() -> {
            while (checked.get() < LOG_COUNT) {
                int expected = committed.get();
                long read = transaction.execute(status -> {
                    try (Stream<LocalInstanceLogDO> logs = repository.findByInstanceIdOrderByLogTime(INSTANCE_ID)) {
                        return logs.count();
                    }
                });
                // The next commit may already be visible.
                assertEquals(expected, Math.min(expected, read), "logs read after " + expected + " commits");
                checked.set(expected);
            }
        });
        for (int i = 0; i < LOG_COUNT && !reading.isDone(); i++) {
            repository.saveAll(Collections.singletonList(new LocalInstanceLogDO(null, INSTANCE_ID, (long) i, 1, "log " + i, "worker:27777")));
            committed.set(i + 1);
            while (checked.get() <= i && !reading.isDone()) {
                LockSupport.parkNanos(1000);
            }
        }
        reading.get(10, TimeUnit.SECONDS);
    }
}

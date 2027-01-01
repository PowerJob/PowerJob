package tech.powerjob.server.persistence.storage.impl;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.apache.commons.lang3.exception.ExceptionUtils;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.context.support.StaticApplicationContext;
import org.springframework.mock.env.MockEnvironment;

import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.*;

class StorageCredentialLoggingTest {
    private static final String CANARY = "synthetic-credential-canary";

    @Test
    void minioValidationFailureDoesNotDiscloseKeys() {
        assertNoCredential(MinioOssService.class, () -> assertThrows(IllegalArgumentException.class,
                () -> new MinioOssService().initOssClient("http://127.0.0.1:1", "", CANARY, CANARY)));
    }

    @Test
    void aliOssValidationFailureDoesNotDiscloseKeysOrSessionToken() {
        assertNoCredential(AliOssService.class, () -> assertThrows(IllegalArgumentException.class,
                () -> new AliOssService().initOssClient("http://127.0.0.1:1", "", "PWD", CANARY, CANARY, CANARY)));
    }

    @Test
    void mongoInitializationDoesNotLogUriWithCredentials() {
        assertNoCredential(GridFsService.class, () -> {
            GridFsService storage = new GridFsService();
            try {
                storage.initMongo("mongodb://synthetic:" + CANARY + "@127.0.0.1:1/test?serverSelectionTimeoutMS=1");
            } finally {
                storage.destroy();
            }
        });
    }

    @Test
    void mysqlInitializationFailureDoesNotLogCredentialsOrUrl() {
        assertNoCredential(MySqlSeriesDfsService.class, () -> assertThrows(RuntimeException.class,
                () -> new MySqlSeriesDfsService().initDatabase(new MySqlSeriesDfsService.MySQLProperty()
                        .setDriver("synthetic.invalid.Driver").setUrl("jdbc:synthetic://localhost/test?password=" + CANARY)
                        .setUsername(CANARY).setPassword(CANARY))));
    }

    @Test
    void mongoInvalidUriFailureDoesNotDiscloseCredentials() {
        // 密码里的 / 没有编码时，驱动会把密码当成端口写进异常信息
        assertNoCredential(GridFsService.class, () -> {
            Exception e = assertThrows(IllegalArgumentException.class,
                    () -> new GridFsService().initMongo("mongodb://synthetic:" + CANARY + "/x@127.0.0.1:1/test"));
            assertFalse(ExceptionUtils.getStackTrace(e).contains(CANARY), "Exception must not disclose credential canaries");
        });
    }

    @Test
    void postgresqlInitializationDoesNotLogCredentials() {
        MockEnvironment environment = new MockEnvironment()
                .withProperty("oms.storage.dfs.postgresql_series.driver", "org.h2.Driver")
                .withProperty("oms.storage.dfs.postgresql_series.url", "jdbc:h2:mem:postgresql_credential;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE")
                .withProperty("oms.storage.dfs.postgresql_series.username", "synthetic")
                .withProperty("oms.storage.dfs.postgresql_series.password", CANARY)
                .withProperty("oms.storage.dfs.postgresql_series.auto_create_table", "true");
        StaticApplicationContext context = new StaticApplicationContext();
        context.setEnvironment(environment);
        assertNoCredential(PostgresqlSeriesDfsService.class, () -> new PostgresqlSeriesDfsService().setApplicationContext(context));
    }

    private static void assertNoCredential(Class<?> type, CheckedAction action) {
        Logger logger = (Logger) LoggerFactory.getLogger(type);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);
        try {
            action.run();
            String messages = appender.list.stream().map(ILoggingEvent::getFormattedMessage).collect(Collectors.joining("\n"));
            assertFalse(messages.contains(CANARY), "Storage initialization must not log credential canaries");
        } catch (Exception e) {
            fail(e);
        } finally {
            logger.detachAppender(appender);
            appender.stop();
        }
    }

    private interface CheckedAction { void run() throws Exception; }
}

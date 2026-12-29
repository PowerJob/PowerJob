package tech.powerjob.server.core.instance;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.task.SimpleAsyncTaskExecutor;
import org.springframework.core.task.SyncTaskExecutor;
import org.springframework.scheduling.annotation.EnableAsync;
import org.springframework.transaction.support.TransactionTemplate;
import tech.powerjob.common.enums.LogLevel;
import tech.powerjob.common.enums.TimeExpressionType;
import tech.powerjob.common.model.InstanceLogContent;
import tech.powerjob.server.common.constants.PJThreadPool;
import tech.powerjob.server.extension.dfs.DFsService;
import tech.powerjob.server.persistence.local.LocalInstanceLogRepository;
import tech.powerjob.server.persistence.remote.model.JobInfoDO;
import tech.powerjob.server.persistence.remote.repository.InstanceInfoRepository;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

/**
 * The check looks at every instance which has reported logs, so it must neither query the database again and again nor overlap with itself.
 *
 * @author Echo009
 * @since 2026/12/29
 */
class InstanceLogTimingCheckTest {

    private static final long CRON_INSTANCE = 1L;
    private static final long FREQUENT_INSTANCE = 2L;

    private final InstanceMetadataService metadata = mock(InstanceMetadataService.class);
    private final LocalInstanceLogRepository localLogs = mock(LocalInstanceLogRepository.class);
    private final InstanceInfoRepository instances = mock(InstanceInfoRepository.class);
    private final AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext();
    private InstanceLogService service;

    @EnableAsync
    static class AsyncConfig {
    }

    @BeforeEach
    void setUp() throws Exception {
        when(metadata.fetchJobInfoByInstanceId(CRON_INSTANCE)).thenReturn(job(TimeExpressionType.CRON));
        when(metadata.fetchJobInfoByInstanceId(FREQUENT_INSTANCE)).thenReturn(job(TimeExpressionType.FIXED_RATE));

        context.getEnvironment().getPropertySources().addFirst(new MapPropertySource("test", Collections.singletonMap("server.port", 7700)));
        context.register(AsyncConfig.class, InstanceLogService.class);
        register("metadata", metadata);
        register("localLogs", localLogs);
        register("instances", instances);
        register("dfs", mock(DFsService.class));
        register("localTransactionTemplate", mock(TransactionTemplate.class));
        // only needed if the check is made asynchronous again
        register(PJThreadPool.TIMING_POOL, new SimpleAsyncTaskExecutor());
        register(PJThreadPool.BACKGROUND_POOL, new SimpleAsyncTaskExecutor());
        register(PJThreadPool.LOCAL_DB_POOL, new SyncTaskExecutor());
        context.refresh();
        service = context.getBean(InstanceLogService.class);
    }

    @AfterEach
    void tearDown() {
        context.close();
    }

    @Test
    void nextCheckCanNotStartBeforeThisOneIsOver() {
        Thread[] checker = new Thread[1];
        when(localLogs.deleteByInstanceIdInAndLogTimeLessThan(anyList(), anyLong())).thenAnswer(call -> {
            checker[0] = Thread.currentThread();
            return 0L;
        });
        report(FREQUENT_INSTANCE);

        service.timingCheck();

        assertSame(Thread.currentThread(), checker[0], "fixedDelay counts from the return of the method, so the check must be over by then");
    }

    @Test
    void typeOfInstanceIsQueriedOnlyOnce() throws Exception {
        report(CRON_INSTANCE, FREQUENT_INSTANCE);

        for (int i = 0; i < 3; i++) {
            service.timingCheck();
            report(CRON_INSTANCE, FREQUENT_INSTANCE);
        }

        verify(metadata, times(1)).fetchJobInfoByInstanceId(CRON_INSTANCE);
        verify(metadata, times(1)).fetchJobInfoByInstanceId(FREQUENT_INSTANCE);
        verify(localLogs, times(3)).deleteByInstanceIdInAndLogTimeLessThan(eq(Collections.singletonList(FREQUENT_INSTANCE)), anyLong());
    }

    @Test
    void typeOfInstanceIsQueriedAgainAfterFailure() throws Exception {
        when(metadata.fetchJobInfoByInstanceId(FREQUENT_INSTANCE))
                .thenThrow(new ExecutionException(new IllegalStateException("database is down")))
                .thenReturn(job(TimeExpressionType.FIXED_RATE));
        report(FREQUENT_INSTANCE);

        service.timingCheck();
        verify(localLogs, never()).deleteByInstanceIdInAndLogTimeLessThan(anyList(), anyLong());

        service.timingCheck();
        verify(localLogs).deleteByInstanceIdInAndLogTimeLessThan(eq(Collections.singletonList(FREQUENT_INSTANCE)), anyLong());
    }

    @Test
    void instanceWhichStillReportsLogsIsNotCleaned() {
        report(CRON_INSTANCE, FREQUENT_INSTANCE);

        service.timingCheck();

        verify(instances, never()).findByInstanceIdInAndStatusInAndGmtModifiedBefore(anyList(), anyList(), any());
        verify(localLogs, never()).deleteByInstanceId(anyLong());
    }

    private void register(String name, Object bean) {
        context.getBeanFactory().registerSingleton(name, bean);
    }

    private void report(Long... instanceIds) {
        List<InstanceLogContent> logs = Arrays.stream(instanceIds)
                .map(id -> new InstanceLogContent(id, System.currentTimeMillis(), LogLevel.INFO.getV(), "log"))
                .collect(Collectors.toList());
        service.submitLogs("127.0.0.1:27777", logs);
    }

    private static JobInfoDO job(TimeExpressionType type) {
        JobInfoDO job = new JobInfoDO();
        job.setTimeExpressionType(type.getV());
        return job;
    }
}

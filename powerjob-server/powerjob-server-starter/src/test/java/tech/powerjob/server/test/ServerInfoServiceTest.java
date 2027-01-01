package tech.powerjob.server.test;

import org.apache.commons.lang3.time.DateUtils;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.context.ApplicationEventPublisher;
import tech.powerjob.common.exception.PowerJobException;
import tech.powerjob.common.utils.NetUtils;
import tech.powerjob.server.extension.LockService;
import tech.powerjob.server.persistence.remote.model.ServerInfoDO;
import tech.powerjob.server.persistence.remote.repository.ServerInfoRepository;
import tech.powerjob.server.remote.server.self.ServerInfoServiceImpl;

import java.util.ArrayList;
import java.util.Date;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Server ID 必须小于 10000，超出后重新分配
 *
 * @author tjq
 * @since 2021/2/21
 */
public class ServerInfoServiceTest {

    private static final int MAX_SERVER_CLUSTER_SIZE = 10000;
    private static final String IP = NetUtils.getLocalHost();

    private final LockService lockService = mock(LockService.class);
    private final ServerInfoRepository repository = mock(ServerInfoRepository.class);
    /**
     * 代替数据库里的记录
     */
    private final List<ServerInfoDO> records = new ArrayList<>();

    @BeforeEach
    void setUp() {
        when(lockService.tryLock(anyString(), anyLong())).thenReturn(true);
        when(repository.findAll()).thenAnswer(ignore -> new ArrayList<>(records));
        when(repository.deleteByGmtModifiedBefore(any())).thenAnswer(invocation -> {
            Date threshold = invocation.getArgument(0);
            int before = records.size();
            records.removeIf(record -> record.getGmtModified().before(threshold));
            return before - records.size();
        });
    }

    @Test
    void idBelowTheLimitIsKept() {
        registerCurrentServer(MAX_SERVER_CLUSTER_SIZE - 1, 0);

        assertEquals(MAX_SERVER_CLUSTER_SIZE - 1, startServer());
        verify(repository, never()).updateIdByIp(anyLong(), anyString());
    }

    @Test
    void idAtTheLimitIsReplacedByTheSmallestFreeOne() {
        addRecord(1, 0);
        addRecord(2, 0);
        addRecord(4, 0);
        registerCurrentServer(MAX_SERVER_CLUSTER_SIZE, 0);

        assertEquals(3, startServer());
        verify(repository).updateIdByIp(eq(3L), eq(IP));
        verify(repository, never()).deleteByGmtModifiedBefore(any());
    }

    @Test
    void nothingIsDeletedWhenTheRecordsJustFit() {
        for (int id = 1; id <= MAX_SERVER_CLUSTER_SIZE; id++) {
            if (id != 3) {
                addRecord(id, 26);
            }
        }
        registerCurrentServer(MAX_SERVER_CLUSTER_SIZE + 1, 0);

        assertEquals(3, startServer());
        verify(repository, never()).deleteByGmtModifiedBefore(any());
    }

    @Test
    void recordsOlderThanOneDayAreDeletedWhenThereAreTooMany() {
        addRecord(1, 22);
        addRecord(2, 22);
        for (int id = 3; id <= MAX_SERVER_CLUSTER_SIZE; id++) {
            addRecord(id, 26);
        }
        // 停机超过一天后重新启动，自己的记录不能被清理
        registerCurrentServer(MAX_SERVER_CLUSTER_SIZE + 1, 26);

        assertEquals(3, startServer());
        verify(repository).updateIdByIp(eq(3L), eq(IP));
        assertEquals(3, records.size());
    }

    @Test
    void startupFailsWhenThereAreStillTooManyRecords() {
        // ID 1 空闲，但记录数已经超出上限
        for (int id = 2; id <= MAX_SERVER_CLUSTER_SIZE + 1; id++) {
            addRecord(id, 0);
        }
        registerCurrentServer(MAX_SERVER_CLUSTER_SIZE + 2, 0);

        assertThrows(PowerJobException.class, this::startServer);
        verify(repository, never()).updateIdByIp(anyLong(), anyString());
        verify(lockService).unlock(anyString());
    }

    private long startServer() {
        return new ServerInfoServiceImpl(lockService, repository, mock(ApplicationEventPublisher.class)).fetchCurrentServerInfo().getId();
    }

    private void registerCurrentServer(long id, int hoursAgo) {
        ServerInfoDO record = addRecord(id, hoursAgo);
        when(repository.findByIp(IP)).thenReturn(record);
        when(repository.updateGmtModifiedByIp(eq(IP), any())).thenAnswer(invocation -> {
            record.setGmtModified(invocation.getArgument(1));
            return 1;
        });
    }

    private ServerInfoDO addRecord(long id, int hoursAgo) {
        ServerInfoDO record = new ServerInfoDO("T-" + id);
        record.setId(id);
        record.setGmtModified(DateUtils.addHours(new Date(), -hoursAgo));
        records.add(record);
        return record;
    }
}

package tech.powerjob.server.remote.server.self;

import org.junit.jupiter.api.Test;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.dao.DataAccessResourceFailureException;
import tech.powerjob.server.extension.LockService;
import tech.powerjob.server.persistence.remote.model.ServerInfoDO;
import tech.powerjob.server.persistence.remote.repository.ServerInfoRepository;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * @author Echo009
 * @since 2026/12/26
 */
class ServerHeartbeatTest {

    private final LockService lockService = mock(LockService.class);
    private final ServerInfoRepository servers = mock(ServerInfoRepository.class);
    private final ApplicationEventPublisher publisher = mock(ApplicationEventPublisher.class);

    @Test
    void heartbeatIsOnlyPublishedOnceWrittenToTheDatabase() {
        ServerInfoDO server = new ServerInfoDO("127.0.0.1");
        server.setId(1L);
        when(lockService.tryLock(anyString(), anyLong())).thenReturn(true);
        when(servers.findByIp(anyString())).thenReturn(server);
        ServerInfoServiceImpl service = new ServerInfoServiceImpl(lockService, servers, publisher);

        when(servers.updateGmtModifiedByIp(anyString(), any())).thenThrow(new DataAccessResourceFailureException("connection refused"));
        assertThrows(DataAccessResourceFailureException.class, service::heartbeat);
        verify(publisher, never()).publishEvent(any(ServerHeartbeatEvent.class));

        doReturn(1).when(servers).updateGmtModifiedByIp(anyString(), any());
        service.heartbeat();
        verify(publisher).publishEvent(any(ServerHeartbeatEvent.class));
    }
}

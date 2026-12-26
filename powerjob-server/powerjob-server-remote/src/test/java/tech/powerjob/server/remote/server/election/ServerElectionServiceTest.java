package tech.powerjob.server.remote.server.election;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.stubbing.OngoingStubbing;
import org.springframework.test.util.ReflectionTestUtils;
import tech.powerjob.common.request.ServerDiscoveryRequest;
import tech.powerjob.common.response.AskResponse;
import tech.powerjob.server.extension.LockService;
import tech.powerjob.server.persistence.remote.model.AppInfoDO;
import tech.powerjob.server.persistence.remote.repository.AppInfoRepository;
import tech.powerjob.server.remote.transporter.ProtocolInfo;
import tech.powerjob.server.remote.transporter.TransportService;

import java.time.Duration;
import java.util.Collections;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * @author Echo009
 * @since 2026/12/26
 */
class ServerElectionServiceTest {

    private static final String LOCAL = "local-server:10010";
    private static final String OWNER = "owner-server:10010";

    private final LockService lockService = mock(LockService.class);
    private final TransportService transport = mock(TransportService.class);
    private final AppInfoRepository apps = mock(AppInfoRepository.class);
    private final AppOwnershipService ownership = new AppOwnershipService(transport, apps);
    private final ServerElectionService election = new ServerElectionService(lockService, transport, apps, ownership, 100);
    private final AppInfoDO app = new AppInfoDO();

    @BeforeEach
    void setUp() {
        app.setId(1L);
        app.setAppName("app");
        app.setCurrentServer(OWNER);
        when(apps.findById(1L)).thenReturn(Optional.of(app));
        when(lockService.tryLock(anyString(), anyLong())).thenReturn(true);
        ProtocolInfo local = protocol(LOCAL);
        when(transport.defaultProtocol()).thenReturn(local);
        when(transport.allProtocols()).thenReturn(Collections.singletonMap("HTTP", local));
    }

    @Test
    void ownerPausedLongerThanOnePingKeepsItsApp() {
        // The first ping is never answered, like a server in the middle of a long GC pause.
        whenPinged().thenReturn(new CompletableFuture<>(), alive("HTTP"));
        assertEquals(OWNER, elect());
        assertEquals(OWNER, app.getCurrentServer());
    }

    @Test
    void ownerIsReplacedAfterConsecutivePingFailures() {
        whenPinged().thenAnswer(call -> refused());
        assertEquals(LOCAL, elect());
        assertEquals(LOCAL, app.getCurrentServer());
        verify(transport, times(2)).ask(any(), any(), any(), any());
    }

    @Test
    void ownerWithoutRequiredProtocolIsReplacedWithoutRetry() {
        whenPinged().thenReturn(alive("AKKA"));
        assertEquals(LOCAL, elect());
        verify(transport, times(1)).ask(any(), any(), any(), any());
    }

    @Test
    void ownershipIsNotStableOnceTakeoverBecomesVisible() {
        ReflectionTestUtils.setField(ownership, "readyTime", 0L);
        whenPinged().thenAnswer(call -> refused());
        AtomicBoolean stableWhenVisible = new AtomicBoolean(true);
        when(apps.saveAndFlush(app)).thenAnswer(call -> {
            stableWhenVisible.set(ownership.isStableOwner(1L, System.currentTimeMillis()));
            return app;
        });

        assertEquals(LOCAL, elect());

        assertFalse(stableWhenVisible.get());
        assertTrue(ownership.isStableOwner(1L, System.currentTimeMillis() + Duration.ofMinutes(2).toMillis()));
    }

    @Test
    void ownershipStaysStableWhenServerFailsToPingItself() {
        ReflectionTestUtils.setField(ownership, "readyTime", 0L);
        app.setCurrentServer(LOCAL);
        whenPinged().thenAnswer(call -> refused());

        assertEquals(LOCAL, elect());

        assertTrue(ownership.isStableOwner(1L, System.currentTimeMillis()));
    }

    private OngoingStubbing<CompletionStage<AskResponse>> whenPinged() {
        return when(transport.ask(any(), any(), any(Ping.class), eq(AskResponse.class)));
    }

    private String elect() {
        return election.elect(new ServerDiscoveryRequest().setAppId(1L).setProtocol("HTTP").setCurrentServer(OWNER));
    }

    private static CompletableFuture<AskResponse> alive(String protocol) {
        return CompletableFuture.completedFuture(AskResponse.succeed(Collections.singletonMap(protocol, protocol(OWNER))));
    }

    private static CompletableFuture<AskResponse> refused() {
        CompletableFuture<AskResponse> future = new CompletableFuture<>();
        future.completeExceptionally(new IllegalStateException("connection refused"));
        return future;
    }

    private static ProtocolInfo protocol(String address) {
        ProtocolInfo info = new ProtocolInfo();
        info.setAddress(address);
        info.setExternalAddress(address);
        return info;
    }
}

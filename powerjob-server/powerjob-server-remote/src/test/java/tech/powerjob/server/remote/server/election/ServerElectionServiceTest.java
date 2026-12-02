package tech.powerjob.server.remote.server.election;

import com.alibaba.fastjson.JSONObject;
import org.junit.jupiter.api.Test;
import tech.powerjob.common.exception.PowerJobException;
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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Tests for {@link ServerElectionService} ping retry and failover tolerance.
 *
 * @author Echo009
 * @since 2026-12-02
 */
class ServerElectionServiceTest {

    @Test
    void transientPingTimeoutRetriesBeforeFailingOver() {
        LockService lockService = mock(LockService.class);
        TransportService transport = mock(TransportService.class);
        AppInfoRepository apps = mock(AppInfoRepository.class);

        ProtocolInfo localDefault = protocol("server-b:10010");
        when(transport.defaultProtocol()).thenReturn(localDefault);
        when(transport.allProtocols()).thenReturn(Collections.singletonMap("HTTP", localDefault));

        AppInfoDO app = new AppInfoDO();
        app.setId(10L);
        app.setAppName("app-10");
        app.setCurrentServer("server-a:10010");
        when(apps.findById(10L)).thenReturn(Optional.of(app));

        ProtocolInfo remoteHttp = protocol("server-a:10010");
        JSONObject protocolPayload = new JSONObject();
        protocolPayload.put("HTTP", remoteHttp);
        AskResponse activeResponse = AskResponse.succeed(protocolPayload);

        CompletableFuture<AskResponse> neverCompletes = new CompletableFuture<>();
        CompletableFuture<AskResponse> healthyFuture = CompletableFuture.completedFuture(activeResponse);
        when(transport.ask(eq("HTTP"), any(), any(Ping.class), eq(AskResponse.class)))
                .thenReturn(neverCompletes, healthyFuture);

        ServerElectionService electionService = new ServerElectionService(
                lockService, transport, apps, 100, 50L, 2, 0L);

        ServerDiscoveryRequest request = new ServerDiscoveryRequest()
                .setAppId(10L)
                .setProtocol("HTTP")
                .setCurrentServer("server-a:10010");

        String elected = electionService.elect(request);

        assertEquals("server-a:10010", elected);
        verify(transport, times(2)).ask(eq("HTTP"), any(), any(Ping.class), eq(AskResponse.class));
        verify(lockService, never()).tryLock(anyString(), anyLong());
        verify(apps, never()).saveAndFlush(any());
    }

    @Test
    void consecutivePingTimeoutsTriggerFailoverToLocalServer() {
        LockService lockService = mock(LockService.class);
        TransportService transport = mock(TransportService.class);
        AppInfoRepository apps = mock(AppInfoRepository.class);

        ProtocolInfo localDefault = protocol("server-b:10010");
        when(transport.defaultProtocol()).thenReturn(localDefault);
        when(transport.allProtocols()).thenReturn(Collections.singletonMap("HTTP", localDefault));

        AppInfoDO app = new AppInfoDO();
        app.setId(10L);
        app.setAppName("app-10");
        app.setCurrentServer("server-a:10010");
        when(apps.findById(10L)).thenReturn(Optional.of(app));
        when(lockService.tryLock("server_elect_10", 30000L)).thenReturn(true);

        CompletableFuture<AskResponse> neverCompletes = new CompletableFuture<>();
        when(transport.ask(eq("HTTP"), any(), any(Ping.class), eq(AskResponse.class)))
                .thenReturn(neverCompletes);

        ServerElectionService electionService = new ServerElectionService(
                lockService, transport, apps, 100, 50L, 2, 0L);

        ServerDiscoveryRequest request = new ServerDiscoveryRequest()
                .setAppId(10L)
                .setProtocol("HTTP")
                .setCurrentServer("server-a:10010");

        String elected = electionService.elect(request);

        assertEquals("server-b:10010", elected);
        assertEquals("server-b:10010", app.getCurrentServer());
        verify(transport, times(2)).ask(eq("HTTP"), any(), any(Ping.class), eq(AskResponse.class));
        verify(apps).saveAndFlush(app);
        verify(lockService).unlock("server_elect_10");
    }

    @Test
    void missingTargetProtocolBreaksImmediatelyWithoutWastingRetries() {
        LockService lockService = mock(LockService.class);
        TransportService transport = mock(TransportService.class);
        AppInfoRepository apps = mock(AppInfoRepository.class);

        ProtocolInfo localDefault = protocol("server-b:10010");
        when(transport.defaultProtocol()).thenReturn(localDefault);
        when(transport.allProtocols()).thenReturn(Collections.singletonMap("HTTP", localDefault));

        AppInfoDO app = new AppInfoDO();
        app.setId(10L);
        app.setAppName("app-10");
        app.setCurrentServer("server-a:10010");
        when(apps.findById(10L)).thenReturn(Optional.of(app));
        when(lockService.tryLock("server_elect_10", 30000L)).thenReturn(true);

        // Remote server is alive, but lacks requested HTTP protocol.
        AskResponse missingProtocol = AskResponse.succeed(new JSONObject());
        when(transport.ask(eq("HTTP"), any(), any(Ping.class), eq(AskResponse.class)))
                .thenReturn(CompletableFuture.completedFuture(missingProtocol));

        ServerElectionService electionService = new ServerElectionService(
                lockService, transport, apps, 100, 50L, 3, 0L);

        ServerDiscoveryRequest request = new ServerDiscoveryRequest()
                .setAppId(10L)
                .setProtocol("HTTP")
                .setCurrentServer("server-a:10010");

        String elected = electionService.elect(request);

        assertEquals("server-b:10010", elected);
        verify(transport, times(1)).ask(eq("HTTP"), any(), any(Ping.class), eq(AskResponse.class));
    }

    @Test
    void electionRespectsMaxDurationBudgetDuringLockContention() {
        LockService lockService = mock(LockService.class);
        TransportService transport = mock(TransportService.class);
        AppInfoRepository apps = mock(AppInfoRepository.class);

        ProtocolInfo localDefault = protocol("server-b:10010");
        when(transport.defaultProtocol()).thenReturn(localDefault);

        AppInfoDO app = new AppInfoDO();
        app.setId(10L);
        app.setAppName("app-10");
        app.setCurrentServer("server-a:10010");
        when(apps.findById(10L)).thenReturn(Optional.of(app));
        when(lockService.tryLock("server_elect_10", 30000L)).thenReturn(false);

        CompletableFuture<AskResponse> neverCompletes = new CompletableFuture<>();
        when(transport.ask(eq("HTTP"), any(), any(Ping.class), eq(AskResponse.class)))
                .thenReturn(neverCompletes);

        ServerElectionService electionService = new ServerElectionService(
                lockService, transport, apps, 100, 50L, 2, 0L, 180L);

        ServerDiscoveryRequest request = new ServerDiscoveryRequest()
                .setAppId(10L)
                .setProtocol("HTTP")
                .setCurrentServer("server-a:10010");

        assertTimeoutPreemptively(Duration.ofSeconds(1), () ->
                assertThrows(PowerJobException.class, () -> electionService.elect(request)));
    }

    @Test
    void lockReCheckSkipsTakeoverWhenNewServerAppearsAfterBudgetExhausted() {
        LockService lockService = mock(LockService.class);
        TransportService transport = mock(TransportService.class);
        AppInfoRepository apps = mock(AppInfoRepository.class);

        ProtocolInfo localDefault = protocol("server-b:10010");
        when(transport.defaultProtocol()).thenReturn(localDefault);
        when(transport.allProtocols()).thenReturn(Collections.singletonMap("HTTP", localDefault));

        AppInfoDO initialApp = new AppInfoDO();
        initialApp.setId(10L);
        initialApp.setAppName("app-10");
        initialApp.setCurrentServer("server-a:10010");

        AppInfoDO updatedByServerC = new AppInfoDO();
        updatedByServerC.setId(10L);
        updatedByServerC.setAppName("app-10");
        updatedByServerC.setCurrentServer("server-c:10010");

        // Initial check sees dead server-a (spends ~30ms); tryLock succeeds after ~60ms (budget now exhausted),
        // and lock re-check sees healthy server-c.
        when(apps.findById(10L)).thenReturn(Optional.of(initialApp), Optional.of(updatedByServerC));
        when(lockService.tryLock("server_elect_10", 30000L)).thenAnswer(call -> {
            Thread.sleep(60L);
            return true;
        });

        CompletableFuture<AskResponse> neverCompletes = new CompletableFuture<>();
        when(transport.ask(eq("HTTP"), any(), any(Ping.class), eq(AskResponse.class)))
                .thenReturn(neverCompletes);

        ServerElectionService electionService = new ServerElectionService(
                lockService, transport, apps, 100, 30L, 1, 0L, 70L);

        ServerDiscoveryRequest request = new ServerDiscoveryRequest()
                .setAppId(10L)
                .setProtocol("HTTP")
                .setCurrentServer("server-a:10010");

        assertThrows(PowerJobException.class, () -> electionService.elect(request));
        assertEquals("server-c:10010", updatedByServerC.getCurrentServer());
        verify(apps, never()).saveAndFlush(any());
        verify(lockService).unlock("server_elect_10");
    }

    @Test
    void interruptedThreadAbortsElectionWithoutTakeoverAndPreservesInterruptFlag() {
        LockService lockService = mock(LockService.class);
        TransportService transport = mock(TransportService.class);
        AppInfoRepository apps = mock(AppInfoRepository.class);

        ProtocolInfo localDefault = protocol("server-b:10010");
        when(transport.defaultProtocol()).thenReturn(localDefault);
        when(transport.allProtocols()).thenReturn(Collections.singletonMap("HTTP", localDefault));

        AppInfoDO app = new AppInfoDO();
        app.setId(10L);
        app.setAppName("app-10");
        app.setCurrentServer("server-a:10010");
        when(apps.findById(10L)).thenReturn(Optional.of(app));

        ServerElectionService electionService = new ServerElectionService(
                lockService, transport, apps, 100, 100L, 2, 0L, 500L);

        ServerDiscoveryRequest request = new ServerDiscoveryRequest()
                .setAppId(10L)
                .setProtocol("HTTP")
                .setCurrentServer("server-a:10010");

        try {
            Thread.currentThread().interrupt();
            assertThrows(PowerJobException.class, () -> electionService.elect(request));
            assertTrue(Thread.currentThread().isInterrupted());
            verify(apps, never()).saveAndFlush(any());
            verify(lockService, never()).tryLock(anyString(), anyLong());
        } finally {
            // Clear interrupt status so subsequent tests on this thread are unaffected.
            assertFalse(Thread.interrupted() && Thread.currentThread().isInterrupted());
        }
    }

    @Test
    void nonSuccessResponseRetriesAndRecoversWithoutFailover() {
        LockService lockService = mock(LockService.class);
        TransportService transport = mock(TransportService.class);
        AppInfoRepository apps = mock(AppInfoRepository.class);

        ProtocolInfo localDefault = protocol("server-b:10010");
        when(transport.defaultProtocol()).thenReturn(localDefault);

        AppInfoDO app = new AppInfoDO();
        app.setId(10L);
        app.setAppName("app-10");
        app.setCurrentServer("server-a:10010");
        when(apps.findById(10L)).thenReturn(Optional.of(app));

        ProtocolInfo remoteHttp = protocol("server-a:10010");
        JSONObject protocolPayload = new JSONObject();
        protocolPayload.put("HTTP", remoteHttp);
        AskResponse failedResponse = AskResponse.failed("busy");
        AskResponse activeResponse = AskResponse.succeed(protocolPayload);

        when(transport.ask(eq("HTTP"), any(), any(Ping.class), eq(AskResponse.class)))
                .thenReturn(CompletableFuture.completedFuture(failedResponse), CompletableFuture.completedFuture(activeResponse));

        ServerElectionService electionService = new ServerElectionService(
                lockService, transport, apps, 100, 100L, 2, 0L, 500L);

        ServerDiscoveryRequest request = new ServerDiscoveryRequest()
                .setAppId(10L)
                .setProtocol("HTTP")
                .setCurrentServer("server-a:10010");

        String elected = electionService.elect(request);

        assertEquals("server-a:10010", elected);
        verify(transport, times(2)).ask(eq("HTTP"), any(), any(Ping.class), eq(AskResponse.class));
        verify(lockService, never()).tryLock(anyString(), anyLong());
    }

    @Test
    void insufficientRemainingBudgetSkipsShortenedTimeoutAndAvoidsFalseFailover() {
        LockService lockService = mock(LockService.class);
        TransportService transport = mock(TransportService.class);
        AppInfoRepository apps = mock(AppInfoRepository.class);

        ProtocolInfo localDefault = protocol("server-b:10010");
        when(transport.defaultProtocol()).thenReturn(localDefault);
        when(transport.allProtocols()).thenReturn(Collections.singletonMap("HTTP", localDefault));

        AppInfoDO initialApp = new AppInfoDO();
        initialApp.setId(10L);
        initialApp.setAppName("app-10");
        initialApp.setCurrentServer("server-a:10010");

        AppInfoDO updatedByServerC = new AppInfoDO();
        updatedByServerC.setId(10L);
        updatedByServerC.setAppName("app-10");
        updatedByServerC.setCurrentServer("server-c:10010");

        // Initial check consumes ~120ms for server-a; lock recheck still has ~80ms > 0 (but < 120ms pingTimeoutMs)
        // when server-c becomes currentServer. It must NOT issue a shortened 80ms ping or take over server-c.
        when(apps.findById(10L)).thenReturn(Optional.of(initialApp), Optional.of(updatedByServerC));
        when(lockService.tryLock("server_elect_10", 30000L)).thenReturn(true);

        CompletableFuture<AskResponse> neverCompletes = new CompletableFuture<>();
        when(transport.ask(eq("HTTP"), any(), any(Ping.class), eq(AskResponse.class)))
                .thenReturn(neverCompletes);

        ServerElectionService electionService = new ServerElectionService(
                lockService, transport, apps, 100, 120L, 1, 0L, 200L);

        ServerDiscoveryRequest request = new ServerDiscoveryRequest()
                .setAppId(10L)
                .setProtocol("HTTP")
                .setCurrentServer("server-a:10010");

        assertThrows(PowerJobException.class, () -> electionService.elect(request));
        assertEquals("server-c:10010", updatedByServerC.getCurrentServer());
        verify(transport, times(1)).ask(eq("HTTP"), any(), any(Ping.class), eq(AskResponse.class));
        verify(apps, never()).saveAndFlush(any());
        verify(lockService).unlock("server_elect_10");
    }

    private static ProtocolInfo protocol(String address) {
        ProtocolInfo protocol = new ProtocolInfo();
        protocol.setAddress(address);
        protocol.setExternalAddress(address);
        protocol.setProtocol("HTTP");
        return protocol;
    }
}

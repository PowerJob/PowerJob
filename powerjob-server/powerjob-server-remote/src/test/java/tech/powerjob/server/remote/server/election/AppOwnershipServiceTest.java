package tech.powerjob.server.remote.server.election;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.test.util.ReflectionTestUtils;
import tech.powerjob.server.persistence.remote.model.AppInfoDO;
import tech.powerjob.server.persistence.remote.repository.AppInfoRepository;
import tech.powerjob.server.remote.server.self.ServerHeartbeatEvent;
import tech.powerjob.server.remote.transporter.ProtocolInfo;
import tech.powerjob.server.remote.transporter.TransportService;

import java.time.Duration;
import java.util.Arrays;
import java.util.Collections;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * @author Echo009
 * @since 2026/12/26
 */
class AppOwnershipServiceTest {

    private final TransportService transport = mock(TransportService.class);
    private final AppInfoRepository apps = mock(AppInfoRepository.class);

    @BeforeEach
    void setUp() {
        ProtocolInfo local = new ProtocolInfo();
        local.setAddress("local-server:10010");
        when(transport.defaultProtocol()).thenReturn(local);
        AppInfoDO app = new AppInfoDO();
        app.setCurrentServer(local.getAddress());
        when(apps.findById(1L)).thenReturn(Optional.of(app));
        when(apps.listAppIdByCurrentServer(local.getAddress())).thenReturn(Collections.singletonList(1L));
    }

    @Test
    void ownershipOnlySettlesAfterServerIsReady() {
        try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext()) {
            context.registerBean(AppOwnershipService.class, () -> new AppOwnershipService(transport, apps));
            context.refresh();
            AppOwnershipService ownership = context.getBean(AppOwnershipService.class);
            long later = System.currentTimeMillis() + Duration.ofMinutes(2).toMillis();
            assertFalse(ownership.isStableOwner(1L, later));

            context.publishEvent(new ApplicationReadyEvent(new SpringApplication(Object.class), new String[0], context, Duration.ZERO));

            assertTrue(ownership.isStableOwner(1L, later));
            assertFalse(ownership.isStableOwner(1L, System.currentTimeMillis()));
            assertEquals(Collections.emptyList(), ownership.listStableOwnedAppIds(System.currentTimeMillis()));
            assertEquals(Collections.singletonList(1L), ownership.listStableOwnedAppIds(later));

            // The heartbeat is published by ServerInfoService, and tells that reports can be written to the database again.
            context.publishEvent(new ServerHeartbeatEvent(later));
            assertFalse(ownership.isStableOwner(1L, later));
        }
    }

    @ParameterizedTest(name = "heartbeats {0}s ago -> stable={1}")
    @CsvSource({
            "'90,75,60,45,30,15,0', true", "'90,75,60,45,30,20,0', true",
            // The database is still unavailable.
            "'150,135', false", "'90,75,60,45', false",
            // It has recovered, but workers may not have reported since then.
            "'150,45,30,15,0', false", "'90,75,40,30,15,0', false",
            // Every worker had the time to report again.
            "'150,65,50,35,20,5', true"
    })
    void ownershipIsNotStableWhileReportsMayHaveBeenLost(String heartbeats, boolean stable) {
        AppOwnershipService ownership = new AppOwnershipService(transport, apps);
        ReflectionTestUtils.setField(ownership, "readyTime", 0L);
        long now = System.currentTimeMillis();
        long[] ages = Arrays.stream(heartbeats.split(",")).mapToLong(Long::parseLong).toArray();
        for (long age : ages) {
            ownership.onHeartbeat(new ServerHeartbeatEvent(now - age * 1000));
        }

        assertEquals(stable, ownership.isStableOwner(1L, now));
        assertEquals(stable, !ownership.mayHaveLostReports(now));
        assertEquals(stable ? Collections.singletonList(1L) : Collections.emptyList(), ownership.listStableOwnedAppIds(now));
    }
}

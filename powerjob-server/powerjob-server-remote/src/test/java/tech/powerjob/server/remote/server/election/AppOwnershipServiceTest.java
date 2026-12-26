package tech.powerjob.server.remote.server.election;

import org.junit.jupiter.api.Test;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import tech.powerjob.server.persistence.remote.model.AppInfoDO;
import tech.powerjob.server.persistence.remote.repository.AppInfoRepository;
import tech.powerjob.server.remote.transporter.ProtocolInfo;
import tech.powerjob.server.remote.transporter.TransportService;

import java.time.Duration;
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

    @Test
    void ownershipOnlySettlesAfterServerIsReady() {
        TransportService transport = mock(TransportService.class);
        AppInfoRepository apps = mock(AppInfoRepository.class);
        ProtocolInfo local = new ProtocolInfo();
        local.setAddress("local-server:10010");
        when(transport.defaultProtocol()).thenReturn(local);
        AppInfoDO app = new AppInfoDO();
        app.setCurrentServer(local.getAddress());
        when(apps.findById(1L)).thenReturn(Optional.of(app));
        when(apps.listAppIdByCurrentServer(local.getAddress())).thenReturn(Collections.singletonList(1L));

        try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext()) {
            context.registerBean(AppOwnershipService.class, () -> new AppOwnershipService(transport, apps));
            context.refresh();
            AppOwnershipService ownership = context.getBean(AppOwnershipService.class);
            long later = System.currentTimeMillis() + Duration.ofMinutes(2).toMillis();
            assertFalse(ownership.isStableOwner(1L, later));

            context.publishEvent(new ApplicationReadyEvent(new SpringApplication(Object.class), new String[0], context, Duration.ZERO));

            assertTrue(ownership.isStableOwner(1L, later));
            assertFalse(ownership.isStableOwner(1L, System.currentTimeMillis()));
            assertEquals(Collections.emptyList(), ownership.listStableOwnedAppIds());
        }
    }
}

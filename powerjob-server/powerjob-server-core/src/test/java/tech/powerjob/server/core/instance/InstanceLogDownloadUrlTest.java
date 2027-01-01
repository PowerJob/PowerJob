package tech.powerjob.server.core.instance;

import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.Locale;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Some locales have their own digits, a URL with such a port is invalid
 *
 * @author Echo009
 * @since 2027/01/01
 */
class InstanceLogDownloadUrlTest {

    @Test
    void downloadUrlDoesNotDependOnLocale() {
        InstanceLogService service = new InstanceLogService();
        ReflectionTestUtils.setField(service, "port", 7700);

        Locale originalLocale = Locale.getDefault(Locale.Category.FORMAT);
        Locale.setDefault(Locale.Category.FORMAT, Locale.forLanguageTag("hi-IN-u-nu-deva"));
        try {
            String url = service.fetchDownloadUrl(1L, 123L);
            assertTrue(url.endsWith(":7700/instance/downloadLog?instanceId=123"), url);
        } finally {
            Locale.setDefault(Locale.Category.FORMAT, originalLocale);
        }
    }
}

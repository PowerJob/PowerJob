package tech.powerjob.remote.framework.base;

import lombok.extern.slf4j.Slf4j;
import org.junit.jupiter.api.Test;

import java.util.Locale;

import static org.junit.jupiter.api.Assertions.*;

/**
 * test address
 *
 * @author tjq
 * @since 2023/1/20
 */
@Slf4j
class AddressTest {

    @Test
    void testAddress() {
        String ip = "192.168.1.1:10085";
        final Address address = Address.fromIpv4(ip);
        log.info("[AddressTest] parse address: {}", address);
        assert ip.equals(address.toFullAddress());
    }

    /**
     * 印地语等语言环境使用自己的数字，地址中的端口必须是 ASCII 数字
     */
    @Test
    void fullAddressDoesNotDependOnLocale() {
        Locale originalLocale = Locale.getDefault(Locale.Category.FORMAT);
        Locale.setDefault(Locale.Category.FORMAT, Locale.forLanguageTag("hi-IN-u-nu-deva"));
        try {
            assertEquals("192.168.1.1:10085", Address.toFullAddress("192.168.1.1", 10085));
            assertEquals("192.168.1.1:10085", Address.fromIpv4("192.168.1.1:10085").toFullAddress());
        } finally {
            Locale.setDefault(Locale.Category.FORMAT, originalLocale);
        }
    }
}
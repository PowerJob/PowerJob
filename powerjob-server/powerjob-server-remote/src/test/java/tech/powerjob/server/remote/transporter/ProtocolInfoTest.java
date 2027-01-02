package tech.powerjob.server.remote.transporter;

import org.junit.jupiter.api.Test;

import java.util.Locale;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The server finds its apps by comparing its address with the one in the database, so the format must never change
 *
 * @author Echo009
 * @since 2027/01/01
 */
class ProtocolInfoTest {

    @Test
    void addressKeepsTheFormatStoredInTheDatabase() {
        assertAddress("en-US", "192.168.1.1:10010");
        assertAddress("hi-IN-u-nu-deva", "192.168.1.1:१००१०");
    }

    private static void assertAddress(String languageTag, String expected) {
        Locale originalLocale = Locale.getDefault(Locale.Category.FORMAT);
        Locale.setDefault(Locale.Category.FORMAT, Locale.forLanguageTag(languageTag));
        try {
            ProtocolInfo protocolInfo = new ProtocolInfo("HTTP", "192.168.1.1", 10010, null);
            assertEquals(expected, protocolInfo.getAddress());
            assertEquals(expected, protocolInfo.getExternalAddress());
        } finally {
            Locale.setDefault(Locale.Category.FORMAT, originalLocale);
        }
    }
}

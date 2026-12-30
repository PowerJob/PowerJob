import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import tech.powerjob.common.PowerJobDKey;
import tech.powerjob.common.utils.NetUtils;

import java.net.InetAddress;
import java.net.NetworkInterface;
import java.util.Collections;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * NetUtilsTest
 *
 * @author tjq
 * @since 2020/8/8
 */
public class NetUtilsTest {

    @AfterEach
    public void tearDown() {
        System.clearProperty(PowerJobDKey.PREFERRED_NETWORK_INTERFACE);
        System.clearProperty(PowerJobDKey.IGNORED_NETWORK_INTERFACE_REGEX);
    }

    @Test
    public void testOrigin() throws Exception {
        InetAddress address = InetAddress.getByName(NetUtils.getLocalHost4Test());
        assertTrue(address.isLoopbackAddress() || NetworkInterface.getByInetAddress(address) != null, address.toString());
    }

    @Test
    public void testPreferredNetworkInterface() throws Exception {
        for (NetworkInterface networkInterface : Collections.list(NetworkInterface.getNetworkInterfaces())) {
            System.setProperty(PowerJobDKey.PREFERRED_NETWORK_INTERFACE, "not-" + networkInterface.getName());
            assertFalse(NetUtils.isPreferredNetworkInterface(networkInterface));

            System.setProperty(PowerJobDKey.PREFERRED_NETWORK_INTERFACE, networkInterface.getName());
            assertTrue(NetUtils.isPreferredNetworkInterface(networkInterface));
            if (networkInterface.isUp() && !networkInterface.isLoopback() && !networkInterface.isVirtual()) {
                assertEquals(networkInterface, NetUtils.findNetworkInterface(null));
            }
        }
    }

    @Test
    public void testIgnoredNetworkInterface() {
        NetworkInterface origin = NetUtils.findNetworkInterface(null);
        assumeTrue(origin != null, "no network interface available");

        System.setProperty(PowerJobDKey.IGNORED_NETWORK_INTERFACE_REGEX, "utun.|" + Pattern.quote(origin.getName()));
        assertNotEquals(origin, NetUtils.findNetworkInterface(null));

        System.setProperty(PowerJobDKey.IGNORED_NETWORK_INTERFACE_REGEX, ".*");
        assertNull(NetUtils.findNetworkInterface(null));
    }

}

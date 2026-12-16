package tech.powerjob.server.auth.plugin;

import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import tech.powerjob.server.auth.Permission;

import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Regression tests for the UTF-8 BOM parsing differential in
 * {@link ModifyOrCreateDynamicPermission}: Spring MVC skips a leading BOM when
 * binding {@code @RequestBody} from the raw stream, so the permission check
 * must not fail (and must never fail open) on the same body.
 */
class ModifyOrCreateDynamicPermissionTest {

    private final ModifyOrCreateDynamicPermission plugin = new ModifyOrCreateDynamicPermission();

    private Permission calculate(byte[] body) {
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.setCharacterEncoding(StandardCharsets.UTF_8.name());
        request.setContent(body);
        return plugin.calculate(request, null);
    }

    private static byte[] utf8WithBom(String json) {
        byte[] bom = {(byte) 0xEF, (byte) 0xBB, (byte) 0xBF};
        byte[] payload = json.getBytes(StandardCharsets.UTF_8);
        byte[] body = new byte[bom.length + payload.length];
        System.arraycopy(bom, 0, body, 0, bom.length);
        System.arraycopy(payload, 0, body, bom.length, payload.length);
        return body;
    }

    @Test
    void modifyRequestRequiresWrite() {
        assertEquals(Permission.WRITE, calculate("{\"id\":1}".getBytes(StandardCharsets.UTF_8)));
    }

    @Test
    void bomPrefixedModifyRequestRequiresWrite() {
        assertEquals(Permission.WRITE, calculate(utf8WithBom("{\"id\":1}")));
    }

    @Test
    void createRequestRequiresNoPermission() {
        assertEquals(Permission.NONE, calculate("{\"appName\":\"demo\"}".getBytes(StandardCharsets.UTF_8)));
        assertEquals(Permission.NONE, calculate("{\"id\":null}".getBytes(StandardCharsets.UTF_8)));
    }

    @Test
    void bomPrefixedCreateRequestRequiresNoPermission() {
        assertEquals(Permission.NONE, calculate(utf8WithBom("{\"appName\":\"demo\"}")));
    }

    @Test
    void unparseableBodyFailsClosed() {
        assertEquals(Permission.WRITE, calculate("not-json".getBytes(StandardCharsets.UTF_8)));
        assertEquals(Permission.WRITE, calculate(utf8WithBom("not-json")));
    }
}

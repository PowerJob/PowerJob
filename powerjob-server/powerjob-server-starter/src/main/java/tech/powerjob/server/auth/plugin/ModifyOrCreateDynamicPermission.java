package tech.powerjob.server.auth.plugin;

import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.util.StreamUtils;
import tech.powerjob.common.serialize.JsonUtils;
import tech.powerjob.server.auth.Permission;
import tech.powerjob.server.auth.interceptor.DynamicPermissionPlugin;

import javax.servlet.http.HttpServletRequest;
import java.nio.charset.StandardCharsets;
import java.util.Map;

/**
 * 针对 namespace 和 app 两大鉴权纬度，创建不需要任何权限，但任何修改操作都需要 WRITE 权限
 * 创建不需要权限，修改需要校验权限
 *
 * @author tjq
 * @since 2023/9/3
 */
@Slf4j
public class ModifyOrCreateDynamicPermission implements DynamicPermissionPlugin {
    @Override
    public Permission calculate(HttpServletRequest request, Object handler) {

        try {
            //获取请求body
            byte[] bodyBytes = StreamUtils.copyToByteArray(request.getInputStream());
            String encoding = request.getCharacterEncoding();
            String body = new String(bodyBytes, StringUtils.isBlank(encoding) ? StandardCharsets.UTF_8.name() : encoding);

            // Spring MVC 从 InputStream 绑定 @RequestBody 时会跳过 UTF-8 BOM，
            // 但 JsonUtils.parseMap(String) 不接受以 U+FEFF 开头的文本。
            // 若不先去掉 BOM，带 id 的修改请求会在这里解析失败，
            // 而 controller 仍能正常绑定并按 header 中的目标 id 执行修改。
            if (body.startsWith("\uFEFF")) {
                body = body.substring(1);
            }

            Map<String, Object> inputParams = JsonUtils.parseMap(body);

            Object id = inputParams == null ? null : inputParams.get("id");

            // 创建，不需要权限
            if (id == null) {
                return Permission.NONE;
            }

            return Permission.WRITE;
        } catch (Exception e) {
            log.error("[ModifyOrCreateDynamicPermission] check permission failed, require WRITE permission instead of allowing the request!", e);
        }

        // 无法确认是创建还是修改时必须 fail-closed：
        // 解析失败不等于创建，放行会让任何已登录用户绕过 WRITE 校验修改他人的 app / namespace。
        return Permission.WRITE;
    }
}

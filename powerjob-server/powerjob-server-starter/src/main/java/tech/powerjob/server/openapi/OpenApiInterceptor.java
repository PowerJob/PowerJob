package tech.powerjob.server.openapi;

import com.google.common.collect.Sets;
import lombok.SneakyThrows;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.lang.NonNull;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.HandlerInterceptor;
import tech.powerjob.common.OmsConstant;
import tech.powerjob.common.OpenAPIConstant;
import tech.powerjob.common.exception.PowerJobException;
import tech.powerjob.common.response.PowerResultDTO;
import tech.powerjob.common.serialize.JsonUtils;
import tech.powerjob.server.openapi.security.OpenApiSecurityService;

import javax.annotation.Resource;
import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;
import java.io.PrintWriter;
import java.util.Set;

/**
 * OpenAPI 拦截器
 *
 * @author 程序帕鲁
 * @since 2024/2/19
 */
@Slf4j
@Component
public class OpenApiInterceptor implements HandlerInterceptor {

    @Resource
    private OpenApiSecurityService openApiSecurityService;

    /**
     * 4.x 及前序版本的 OpenAPI 均为携带 auth 的必要参数，因此保留了关闭鉴权的开关供旧客户端过渡。
     * 但关闭鉴权只适用于只读接口：写接口会创建/执行作业，必须始终验证调用方身份。
     */
    @Value("${oms.auth.openapi.enable:true}")
    private boolean enableOpenApiAuth = true;

    private static final Set<String> IGNORE_OPEN_API_PATH = Sets.newHashSet(OpenAPIConstant.ASSERT, OpenAPIConstant.AUTH_APP);

    private static final Set<String> MUTATING_OPEN_API_PATH = Sets.newHashSet(
            OpenAPIConstant.SAVE_JOB, OpenAPIConstant.COPY_JOB, OpenAPIConstant.DISABLE_JOB,
            OpenAPIConstant.ENABLE_JOB, OpenAPIConstant.DELETE_JOB, OpenAPIConstant.RUN_JOB,
            OpenAPIConstant.RUN_JOB2, OpenAPIConstant.STOP_INSTANCE, OpenAPIConstant.CANCEL_INSTANCE,
            OpenAPIConstant.RETRY_INSTANCE, OpenAPIConstant.SAVE_WORKFLOW, OpenAPIConstant.COPY_WORKFLOW,
            OpenAPIConstant.DISABLE_WORKFLOW, OpenAPIConstant.ENABLE_WORKFLOW, OpenAPIConstant.DELETE_WORKFLOW,
            OpenAPIConstant.RUN_WORKFLOW, OpenAPIConstant.SAVE_WORKFLOW_NODE,
            OpenAPIConstant.STOP_WORKFLOW_INSTANCE, OpenAPIConstant.RETRY_WORKFLOW_INSTANCE,
            OpenAPIConstant.MARK_WORKFLOW_NODE_AS_SUCCESS);

    @Override
    public boolean preHandle(@NonNull HttpServletRequest request, @NonNull HttpServletResponse response, @NonNull Object handler) throws Exception {

        String requestURI = request.getRequestURI();

        // 关闭鉴权仅对旧版只读调用生效；写接口始终要求鉴权
        if (!enableOpenApiAuth && !isMutatingPath(requestURI)) {
            response.addHeader(OpenAPIConstant.RESPONSE_HEADER_AUTH_STATUS, Boolean.TRUE.toString());
            return true;
        }

        // 鉴权类请求跳过拦截
        for (String endPath : IGNORE_OPEN_API_PATH) {
            if (requestURI.endsWith(endPath)) {
                return true;
            }
        }

        try {
            openApiSecurityService.authAppByToken(request);
            response.addHeader(OpenAPIConstant.RESPONSE_HEADER_AUTH_STATUS, Boolean.TRUE.toString());
        } catch (PowerJobException pje) {
            response.addHeader(OpenAPIConstant.RESPONSE_HEADER_AUTH_STATUS, Boolean.FALSE.toString());
            writeResponse(PowerResultDTO.f(pje), response);
            return false;
        } catch (Exception e) {
            response.setStatus(HttpServletResponse.SC_INTERNAL_SERVER_ERROR);
            writeResponse(PowerResultDTO.f(e), response);

            log.error("[OpenApiInterceptor] unknown exception when auth app by token", e);

            return false;
        }

        return true;
    }

    private boolean isMutatingPath(String requestURI) {
        for (String path : MUTATING_OPEN_API_PATH) {
            if (requestURI.endsWith(path)) {
                return true;
            }
        }
        return false;
    }

    @SneakyThrows
    private void writeResponse( PowerResultDTO<Object> powerResult, HttpServletResponse response) {

        // 设置响应的 Content-Type
        response.setContentType(OmsConstant.JSON_MEDIA_TYPE);

        // 将 JSON 写入响应
        PrintWriter writer = response.getWriter();
        writer.write(JsonUtils.toJSONString(powerResult));
        writer.flush();
    }

}

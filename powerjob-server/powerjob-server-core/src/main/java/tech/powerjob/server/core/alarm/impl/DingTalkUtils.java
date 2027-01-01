package tech.powerjob.server.core.alarm.impl;

import com.dingtalk.api.DefaultDingTalkClient;
import com.dingtalk.api.DingTalkClient;
import com.dingtalk.api.request.OapiGettokenRequest;
import com.dingtalk.api.request.OapiMessageCorpconversationAsyncsendV2Request;
import com.dingtalk.api.request.OapiUserGetByMobileRequest;
import com.dingtalk.api.response.OapiGettokenResponse;
import com.dingtalk.api.response.OapiMessageCorpconversationAsyncsendV2Response;
import com.dingtalk.api.response.OapiUserGetByMobileResponse;
import com.taobao.api.internal.util.TaobaoLogger;
import tech.powerjob.common.exception.PowerJobException;
import lombok.AllArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.http.HttpMethod;

import java.io.Closeable;
import java.io.IOException;
import java.util.List;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/**
 * 钉钉工具类
 * 工作通知消息：https://ding-doc.dingtalk.com/doc#/serverapi2/pgoxpy
 *
 * @author tjq
 * @since 2020/8/8
 */
@Slf4j
public class DingTalkUtils implements Closeable {

    private volatile String accessToken;

    private final DingTalkClient sendMsgClient;
    private final DingTalkClient accessTokenClient;
    private final DingTalkClient userIdClient;
    private final ScheduledThreadPoolExecutor scheduledPool;

    private static final long FLUSH_ACCESS_TOKEN_RATE = 6000;
    /**
     * 获取失败后的重试间隔，AccessToken 过期前还能再试一次
     */
    private static final long RETRY_ACCESS_TOKEN_RATE = 600;
    private static final String GET_TOKEN_URL = "https://oapi.dingtalk.com/gettoken";
    private static final String SEND_URL = "https://oapi.dingtalk.com/topapi/message/corpconversation/asyncsend_v2";
    private static final String GET_USER_ID_URL = "https://oapi.dingtalk.com/user/get_by_mobile";

    static {
        // SDK 会把失败请求的全部参数写进日志，包括 appSecret 和 accessToken，失败原因由 PowerJob 自己记录
        TaobaoLogger.setNeedEnableLogger(false);
    }

    public DingTalkUtils(String appKey, String appSecret) {
        this(new DefaultDingTalkClient(GET_TOKEN_URL), appKey, appSecret);
    }

    DingTalkUtils(DingTalkClient accessTokenClient, String appKey, String appSecret) {

        this.sendMsgClient = new DefaultDingTalkClient(SEND_URL);
        this.accessTokenClient = accessTokenClient;
        this.userIdClient = new DefaultDingTalkClient(GET_USER_ID_URL);

        scheduledPool = new ScheduledThreadPoolExecutor(1);
        keepAccessTokenFresh(appKey, appSecret);
    }

    /**
     * 是否已经获取到 AccessToken，没有则无法调用其他接口
     */
    public boolean isAvailable() {
        return accessToken != null;
    }

    private void keepAccessTokenFresh(String appKey, String appSecret) {
        long delay = refreshAccessToken(appKey, appSecret) ? FLUSH_ACCESS_TOKEN_RATE : RETRY_ACCESS_TOKEN_RATE;
        scheduledPool.schedule(() -> keepAccessTokenFresh(appKey, appSecret), delay, TimeUnit.SECONDS);
    }

    /**
     * 获取 AccessToken，AccessToken 是调用其他接口的基础，有效期 7200 秒，需要不断刷新
     * @param appKey 应用 appKey
     * @param appSecret 应用 appSecret
     * @return 是否成功
     */
    private boolean refreshAccessToken(String appKey, String appSecret) {
        try {
            OapiGettokenRequest req = new OapiGettokenRequest();
            req.setAppkey(appKey);
            req.setAppsecret(appSecret);
            req.setHttpMethod(HttpMethod.GET.name());
            OapiGettokenResponse rsp = accessTokenClient.execute(req);

            if (rsp.isSuccess() && !StringUtils.isEmpty(rsp.getAccessToken())) {
                accessToken = rsp.getAccessToken();
                return true;
            }else {
                log.warn("[DingTalkUtils] flush accessToken failed with appKey={},code={},msg={}.", appKey, rsp.getErrcode(), rsp.getErrmsg());
            }
        } catch (Throwable e) {
            log.warn("[DingTalkUtils] flush accessToken failed.", e);
        }
        return false;
    }

    public String fetchUserIdByMobile(String mobile) throws Exception {
        OapiUserGetByMobileRequest request = new OapiUserGetByMobileRequest();
        request.setMobile(mobile);

        OapiUserGetByMobileResponse execute = userIdClient.execute(request, accessToken);
        if (execute.isSuccess()) {
            return execute.getUserid();
        }
        log.info("[DingTalkUtils] fetch userId by mobile({}) failed,code={},reason is {}.", mobile, execute.getErrcode(), execute.getErrmsg());
        throw new PowerJobException("fetch userId by phone number failed, reason is " + execute.getErrmsg());
    }

    public void sendMarkdownAsync(String title, List<MarkdownEntity> entities, String userList, Long agentId) throws Exception {
        OapiMessageCorpconversationAsyncsendV2Request request = new OapiMessageCorpconversationAsyncsendV2Request();
        request.setUseridList(userList);
        request.setAgentId(agentId);
        request.setToAllUser(false);

        OapiMessageCorpconversationAsyncsendV2Request.Msg msg = new OapiMessageCorpconversationAsyncsendV2Request.Msg();

        StringBuilder mdBuilder=new StringBuilder();
        mdBuilder.append("## ").append(title).append("\n");
        for (MarkdownEntity entity:entities){
            mdBuilder.append("#### ").append(entity.title).append("\n");
            mdBuilder.append("> ").append(entity.detail).append("\n\n");
        }

        msg.setMsgtype("markdown");
        msg.setMarkdown(new OapiMessageCorpconversationAsyncsendV2Request.Markdown());
        msg.getMarkdown().setTitle(title);
        msg.getMarkdown().setText(mdBuilder.toString());
        request.setMsg(msg);

        OapiMessageCorpconversationAsyncsendV2Response rsp = sendMsgClient.execute(request, accessToken);
        if (!rsp.isSuccess()) {
            log.error("[DingTalkUtils] send message failed with agentId={},code={},msg={}.", agentId, rsp.getErrcode(), rsp.getErrmsg());
        }
    }

    @Override
    public void close() throws IOException {
        scheduledPool.shutdownNow();
    }

    @AllArgsConstructor
    public static final class MarkdownEntity {
        private final String title;
        private final String detail;
    }
}

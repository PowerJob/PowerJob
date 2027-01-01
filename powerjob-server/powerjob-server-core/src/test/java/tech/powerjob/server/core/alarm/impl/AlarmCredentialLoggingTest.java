package tech.powerjob.server.core.alarm.impl;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.classic.spi.ThrowableProxyUtil;
import ch.qos.logback.core.read.ListAppender;
import com.dingtalk.api.DefaultDingTalkClient;
import com.google.common.cache.CacheBuilder;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.test.util.ReflectionTestUtils;
import tech.powerjob.server.common.PowerJobServerConfigKey;
import tech.powerjob.server.core.alarm.module.JobInstanceAlarm;
import tech.powerjob.server.extension.alarm.AlarmTarget;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Alarm services must not write credentials to any log, including the logs of the libraries they use.
 * All requests go to a local server.
 *
 * @author Echo009
 * @since 2027/01/01
 */
class AlarmCredentialLoggingTest {

    private static final String CANARY = "synthetic-credential-canary";
    private static final String REJECTED = "{\"errcode\":40089,\"errmsg\":\"synthetic rejection\"}";

    private final Logger root = (Logger) LoggerFactory.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME);
    private final ListAppender<ILoggingEvent> appender = new ListAppender<>();
    private HttpServer server;
    private String address;

    @BeforeEach
    void setUp() throws IOException {
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.start();
        address = "127.0.0.1:" + server.getAddress().getPort();
        appender.start();
        root.addAppender(appender);
    }

    @AfterEach
    void tearDown() {
        root.detachAppender(appender);
        server.stop(0);
    }

    @Test
    void dingTalkInitDoesNotLogAppSecret() {
        // The invalid agentId ends the initialization before the first request.
        new DingTalkAlarmService(new MockEnvironment()
                .withProperty(PowerJobServerConfigKey.DING_AGENT_ID, "synthetic-agent")
                .withProperty(PowerJobServerConfigKey.DING_APP_KEY, "synthetic-key")
                .withProperty(PowerJobServerConfigKey.DING_APP_SECRET, CANARY)).init();

        assertLogged("appKey:synthetic-key,agentId:synthetic-agent");
    }

    @Test
    void rejectedDingTalkTokenRequestDoesNotLogAppSecret() throws Exception {
        respond("/gettoken", 200, REJECTED);

        dingTalkUtils(CANARY).close();

        assertLogged("appKey=synthetic-key,code=40089,msg=synthetic rejection");
    }

    @Test
    void failedDingTalkTokenRequestDoesNotLogAppSecret() throws Exception {
        respond("/gettoken", 500, "");

        dingTalkUtils(CANARY).close();

        assertLogged("java.io.IOException: 500");
    }

    @Test
    void rejectedDingTalkMessageDoesNotLogAccessToken() throws Exception {
        respond("/user", 200, "{\"errcode\":0,\"userid\":\"synthetic-user\"}");
        respond("/send", 200, REJECTED);

        sendDingTalkAlarm();

        assertLogged("agentId=1,code=40089,msg=synthetic rejection");
    }

    @Test
    void failedDingTalkMessageDoesNotLogAccessToken() throws Exception {
        respond("/user", 200, "{\"errcode\":0,\"userid\":\"synthetic-user\"}");
        respond("/send", 500, "");

        sendDingTalkAlarm();

        assertLogged("send ding message failed, reason is java.io.IOException: 500");
    }

    @Test
    void rejectedDingTalkUserRequestDoesNotLogAccessToken() throws Exception {
        respond("/user", 200, REJECTED);

        sendDingTalkAlarm();

        assertLogged("failed,code=40089,reason is synthetic rejection");
    }

    @Test
    void failedDingTalkUserRequestDoesNotLogAccessToken() throws Exception {
        respond("/user", 500, "");

        sendDingTalkAlarm();

        assertLogged("fetch userId failed, reason is java.io.IOException: 500");
    }

    @Test
    void webHookDoesNotLogTokenInUrl() {
        respond("/success", 200, "ok");
        respond("/failure", 500, "");

        // Some platforms put the token in the query, others in the path.
        sendWebHookAlarm("http://" + address + "/success?access_token=" + CANARY);
        sendWebHookAlarm("http://synthetic:" + CANARY + "@" + address + "/failure/" + CANARY);

        assertLogged("invoke webhook[url=http://" + address + "/...] successfully, response is ok");
        assertLogged("invoke webhook[url=http://" + address + "/...] failed!");
        assertLogged("http request failed,code=500");
    }

    @Test
    void invalidWebHookDoesNotLogCredentialInUrl() {
        // OkHttp takes the password for the port and puts it into the message of the exception.
        sendWebHookAlarm("http://synthetic:" + CANARY + "/x@" + address);

        assertLogged("user[synthetic-name]");
    }

    private void respond(String path, int status, String body) {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        server.createContext(path, exchange -> {
            exchange.sendResponseHeaders(status, bytes.length == 0 ? -1 : bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
    }

    private DingTalkUtils dingTalkUtils(String appSecret) {
        return new DingTalkUtils(new DefaultDingTalkClient("http://" + address + "/gettoken"), "synthetic-key", appSecret);
    }

    private void sendDingTalkAlarm() throws Exception {
        respond("/gettoken", 200, "{\"errcode\":0,\"access_token\":\"" + CANARY + "\"}");
        try (DingTalkUtils dingTalkUtils = dingTalkUtils("synthetic-secret")) {
            assertTrue(dingTalkUtils.isAvailable());
            ReflectionTestUtils.setField(dingTalkUtils, "userIdClient", new DefaultDingTalkClient("http://" + address + "/user"));
            ReflectionTestUtils.setField(dingTalkUtils, "sendMsgClient", new DefaultDingTalkClient("http://" + address + "/send"));
            DingTalkAlarmService service = new DingTalkAlarmService(new MockEnvironment());
            ReflectionTestUtils.setField(service, "agentId", 1L);
            ReflectionTestUtils.setField(service, "dingTalkUtils", dingTalkUtils);
            ReflectionTestUtils.setField(service, "mobile2UserIdCache", CacheBuilder.newBuilder().build());
            service.onFailed(new JobInstanceAlarm(), Collections.singletonList(new AlarmTarget().setPhone("10000000000")));
        }
    }

    private static void sendWebHookAlarm(String url) {
        new WebHookAlarmService().onFailed(new JobInstanceAlarm(), Collections.singletonList(new AlarmTarget().setName("synthetic-name").setWebHook(url)));
    }

    /**
     * The information needed for troubleshooting is still there, the credential is not.
     */
    private void assertLogged(String expected) {
        String logs = appender.list.stream()
                .map(e -> e.getLoggerName() + " - " + e.getFormattedMessage() + (e.getThrowableProxy() == null ? "" : "\n" + ThrowableProxyUtil.asString(e.getThrowableProxy())))
                .collect(Collectors.joining("\n"));
        assertFalse(logs.contains(CANARY), () -> "Credential in logs:\n" + logs);
        assertTrue(logs.contains(expected), () -> "Missing '" + expected + "' in logs:\n" + logs);
    }
}

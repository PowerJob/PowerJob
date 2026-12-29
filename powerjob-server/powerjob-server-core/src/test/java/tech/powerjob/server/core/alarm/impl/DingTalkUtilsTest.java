package tech.powerjob.server.core.alarm.impl;

import com.dingtalk.api.DingTalkClient;
import com.dingtalk.api.response.OapiGettokenResponse;
import com.taobao.api.ApiException;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.concurrent.Delayed;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

/**
 * @author Echo009
 * @since 2026/12/29
 */
class DingTalkUtilsTest {

    /**
     * The access token expires after two hours, and a thread pool silently cancels a periodic task which throws anything. GitHub#1075
     */
    @Test
    void errorDoesNotEndTheRefreshOfTheAccessToken() throws Exception {
        DingTalkClient client = mock(DingTalkClient.class);
        when(client.execute(any())).thenThrow(new NoClassDefFoundError("com/example/Missing"));
        // The constructor needs the network.
        DingTalkUtils dingTalkUtils = mock(DingTalkUtils.class);
        ReflectionTestUtils.setField(dingTalkUtils, "accessTokenClient", client);

        assertDoesNotThrow(() -> ReflectionTestUtils.invokeMethod(dingTalkUtils, "refreshAccessToken", "key", "secret"));

        verify(client).execute(any());
    }

    /**
     * A server without access to the internet has to start nevertheless. GitHub#1137
     */
    @Test
    void failureOfTheFirstRequestIsRetriedSoon() throws Exception {
        DingTalkClient client = mock(DingTalkClient.class);
        when(client.execute(any())).thenThrow(new ApiException("no network"));
        try (DingTalkUtils dingTalkUtils = new DingTalkUtils(client, "key", "secret")) {
            assertFalse(dingTalkUtils.isAvailable());
            assertNextRefresh(dingTalkUtils, 600);

            // Do now what will be done after 10 minutes.
            doReturn(token()).when(client).execute(any());
            pool(dingTalkUtils).getQueue().clear();
            ReflectionTestUtils.invokeMethod(dingTalkUtils, "keepAccessTokenFresh", "key", "secret");

            assertTrue(dingTalkUtils.isAvailable());
            assertNextRefresh(dingTalkUtils, 6000);
        }
    }

    @Test
    void responseWithoutTokenIsAFailure() throws Exception {
        DingTalkClient client = mock(DingTalkClient.class);
        OapiGettokenResponse response = token();
        response.setAccessToken("");
        doReturn(response).when(client).execute(any());
        try (DingTalkUtils dingTalkUtils = new DingTalkUtils(client, "key", "secret")) {
            assertFalse(dingTalkUtils.isAvailable());
            assertNextRefresh(dingTalkUtils, 600);
        }
    }

    private static OapiGettokenResponse token() {
        OapiGettokenResponse response = new OapiGettokenResponse();
        response.setErrcode(0L);
        response.setErrorCode("0");
        response.setAccessToken("token");
        return response;
    }

    private static ScheduledThreadPoolExecutor pool(DingTalkUtils dingTalkUtils) {
        return (ScheduledThreadPoolExecutor) ReflectionTestUtils.getField(dingTalkUtils, "scheduledPool");
    }

    private static void assertNextRefresh(DingTalkUtils dingTalkUtils, long seconds) {
        assertEquals(1, pool(dingTalkUtils).getQueue().size());
        long delay = ((Delayed) pool(dingTalkUtils).getQueue().peek()).getDelay(TimeUnit.SECONDS);
        assertTrue(delay <= seconds && delay > seconds - 60, "delay: " + delay);
    }
}

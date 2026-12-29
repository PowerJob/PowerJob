package tech.powerjob.server.core.alarm.impl;

import com.dingtalk.api.DingTalkClient;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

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
}

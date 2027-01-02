package tech.powerjob.server.test;

import com.google.common.collect.Lists;
import org.apache.commons.collections4.MapUtils;
import org.apache.commons.lang3.StringUtils;
import org.junit.jupiter.api.Test;
import tech.powerjob.server.common.utils.TestUtils;
import tech.powerjob.server.core.alarm.impl.DingTalkUtils;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * 测试钉钉消息工具
 * 测试需要在 ~/.powerjob_test 中配置 dingTalkAppKey、dingTalkAppSecret、phone，发送消息还需要 dingTalkAgentId，没有配置则跳过
 * 发送失败只会记录日志，消息是否送达要在钉钉里确认
 *
 * @author tjq
 * @since 2020/8/8
 */
public class DingTalkTest {

    private static final Map<String, Object> CONFIG = TestUtils.fetchTestConfig();

    @Test
    public void testFetchUserId() throws Exception {
        try (DingTalkUtils dingTalkUtils = createDingTalkUtils()) {
            assertTrue(dingTalkUtils.isAvailable(), "fetch accessToken failed");
            System.out.println(dingTalkUtils.fetchUserIdByMobile(fetchPhone()));
        }
    }

    @Test
    public void testSendMarkdown() throws Exception {
        Long agentId = MapUtils.getLong(CONFIG, "dingTalkAgentId");
        assumeTrue(agentId != null, "dingTalkAgentId is not configured");

        try (DingTalkUtils dingTalkUtils = createDingTalkUtils()) {
            assertTrue(dingTalkUtils.isAvailable(), "fetch accessToken failed");
            String userId = dingTalkUtils.fetchUserIdByMobile(fetchPhone());

            List<DingTalkUtils.MarkdownEntity> mds = Lists.newLinkedList();
            mds.add(new DingTalkUtils.MarkdownEntity("t111","hahahahahahahha1"));
            mds.add(new DingTalkUtils.MarkdownEntity("t2222","hahahahahahahha2"));
            mds.add(new DingTalkUtils.MarkdownEntity("t3333","hahahahahahahha3"));

            dingTalkUtils.sendMarkdownAsync("PowerJob AlarmService", mds, userId, agentId);
        }
    }

    private static String fetchPhone() {
        String phone = MapUtils.getString(CONFIG, TestUtils.KEY_PHONE_NUMBER);
        assumeTrue(StringUtils.isNotEmpty(phone), "phone is not configured");
        return phone;
    }

    private static DingTalkUtils createDingTalkUtils() {
        String appKey = MapUtils.getString(CONFIG, "dingTalkAppKey");
        String appSecret = MapUtils.getString(CONFIG, "dingTalkAppSecret");
        assumeTrue(StringUtils.isNoneEmpty(appKey, appSecret), "DingTalk is not configured");
        // 先确认手机号已配置，避免缺少配置时仍然连接钉钉
        fetchPhone();

        return new DingTalkUtils(appKey, appSecret);
    }

}

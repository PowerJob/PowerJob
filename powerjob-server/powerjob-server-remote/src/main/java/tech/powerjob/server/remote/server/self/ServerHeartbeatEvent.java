package tech.powerjob.server.remote.server.self;

import lombok.AllArgsConstructor;
import lombok.Getter;

/**
 * 本机心跳已成功写入数据库
 *
 * @author Echo009
 * @since 2026/12/26
 */
@Getter
@AllArgsConstructor
public class ServerHeartbeatEvent {

    /**
     * 写入成功的时间
     */
    private final long time;
}

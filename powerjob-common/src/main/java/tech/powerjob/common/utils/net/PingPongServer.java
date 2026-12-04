package tech.powerjob.common.utils.net;

import java.io.Closeable;

/**
 * socket 服务器，用于进行连通性测试
 *
 * @author tjq
 * @since 2024/2/8
 */
public interface PingPongServer extends Closeable {

    void initialize(int port) throws Exception;

    /**
     * 获取当前监听的实际端口（传入 0 时为内核分配的临时端口）。
     * @return 监听端口；未初始化或初始化失败返回 0
     */
    int getBoundPort();
}

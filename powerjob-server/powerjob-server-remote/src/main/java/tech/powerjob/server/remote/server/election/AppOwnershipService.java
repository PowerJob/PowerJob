package tech.powerjob.server.remote.server.election;

import com.google.common.collect.Maps;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Service;
import tech.powerjob.server.common.module.WorkerInfo;
import tech.powerjob.server.persistence.remote.model.AppInfoDO;
import tech.powerjob.server.persistence.remote.repository.AppInfoRepository;
import tech.powerjob.server.remote.transporter.TransportService;

import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * 应用归属权（{@link AppInfoDO#getCurrentServer()}）稳定性判断
 * <p>
 * worker 通过服务发现逐步切换到应用当前归属的 server，并只向该 server 上报心跳和任务状态，因此应用刚切走、刚接管或本机刚启动时，
 * 本机"没有收到 worker 的消息"并不代表 worker 不存在。只有持续归属本机超过一个 worker 心跳超时周期，才能根据"没有收到消息"下终态结论，
 * 否则应保持实例现状，等待归属 server 的 InstanceStatusCheckService 恢复。
 *
 * @author Echo009
 * @since 2026/12/26
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class AppOwnershipService {

    private final TransportService transportService;

    private final AppInfoRepository appInfoRepository;

    /**
     * 本机接管应用的时间，appId -> 时间戳。应用只会由本机接管到本机，因此记录在内存中即可，重启后以 readyTime 为准
     */
    private final Map<Long, Long> appId2TakeoverTime = Maps.newConcurrentMap();

    /**
     * 本机就绪时间，此时服务发现和通讯端口均已可用，worker 能够连接到本机
     */
    private volatile long readyTime = Long.MAX_VALUE;

    @EventListener(ApplicationReadyEvent.class)
    public void onApplicationReady() {
        readyTime = System.currentTimeMillis();
    }

    /**
     * 记录本机接管应用的时间，必须在归属权写入数据库之前调用，否则其他线程可能在两者之间误判归属权已经稳定
     */
    public void onTakeover(Long appId, long time) {
        appId2TakeoverTime.put(appId, time);
    }

    /**
     * 截至指定时间，本机对该应用的归属权是否已经稳定
     *
     * @param appId 应用 ID
     * @param time  得出"没有收到消息"这一结论的时间
     * @return true -> 可以根据"没有收到消息"下终态结论
     */
    public boolean isStableOwner(Long appId, long time) {
        String currentServer = appInfoRepository.findById(appId).map(AppInfoDO::getCurrentServer).orElse(null);
        // 从未有 worker 接入的应用没有归属 server，不存在切换问题
        if (StringUtils.isEmpty(currentServer)) {
            return true;
        }
        if (!localAddress().equals(currentServer)) {
            log.info("[AppOwnershipService] app({}) is owned by another server[{}] now", appId, currentServer);
            return false;
        }
        return isStable(appId, time);
    }

    /**
     * 查询归属于本机，且归属权已经稳定的应用
     *
     * @return 应用 ID 列表
     */
    public List<Long> listStableOwnedAppIds() {
        long now = System.currentTimeMillis();
        return appInfoRepository.listAppIdByCurrentServer(localAddress()).stream()
                .filter(appId -> isStable(appId, now))
                .collect(Collectors.toList());
    }

    private boolean isStable(Long appId, long time) {
        long ownedSince = Math.max(readyTime, appId2TakeoverTime.getOrDefault(appId, 0L));
        return ownedSince < time - WorkerInfo.WORKER_TIMEOUT_MS;
    }

    private String localAddress() {
        return transportService.defaultProtocol().getAddress();
    }
}

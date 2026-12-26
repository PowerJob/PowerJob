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
import tech.powerjob.server.remote.server.self.ServerHeartbeatEvent;
import tech.powerjob.server.remote.transporter.TransportService;

import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * 应用归属权（{@link AppInfoDO#getCurrentServer()}）稳定性判断
 * <p>
 * worker 通过服务发现逐步切换到应用当前归属的 server，并只向该 server 上报心跳和任务状态，因此应用刚切走、刚接管或本机刚启动时，
 * 本机"没有收到 worker 的消息"并不代表 worker 不存在。数据库故障或本机停顿（比如 GC）时同理：上报只有写入数据库才会生效，期间的上报都会丢失。
 * 只有持续归属本机、且持续能够记录上报超过一个 worker 心跳超时周期，才能根据"没有收到消息"下终态结论，
 * 否则应保持实例现状，等待归属 server 的 InstanceStatusCheckService 恢复。
 *
 * @author Echo009
 * @since 2026/12/26
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class AppOwnershipService {

    /**
     * 本机心跳（写入数据库）的最大间隔。worker 默认最长每 15s 上报一次任务状态，若超过 30s 无法记录上报，正常运行的实例就可能超过 60s 没有刷新
     */
    private static final long MAX_HEARTBEAT_INTERVAL_MS = 30000;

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

    /**
     * 本机心跳最近一次写入数据库的时间
     */
    private long lastHeartbeatTime = Long.MAX_VALUE;

    /**
     * 本机心跳最近一次从中断中恢复的时间，0 代表没有中断过
     */
    private long recoveredTime;

    @EventListener(ApplicationReadyEvent.class)
    public synchronized void onApplicationReady() {
        readyTime = System.currentTimeMillis();
        lastHeartbeatTime = readyTime;
    }

    @EventListener
    public synchronized void onHeartbeat(ServerHeartbeatEvent event) {
        long interval = event.getTime() - lastHeartbeatTime;
        if (interval > MAX_HEARTBEAT_INTERVAL_MS) {
            log.warn("[AppOwnershipService] this server couldn't write to database for {} ms, reports of workers may have been lost, wait for them to report again", interval);
            recoveredTime = event.getTime();
        }
        lastHeartbeatTime = event.getTime();
    }

    /**
     * 截至指定时间的最近一个 worker 心跳超时周期内，本机是否可能因为数据库故障或停顿而丢失 worker 的上报
     *
     * @param time 得出"没有收到消息"这一结论的时间
     * @return true -> 不能根据"没有收到消息"下终态结论，与应用归属无关
     */
    public synchronized boolean mayHaveLostReports(long time) {
        // 故障恢复后，检查线程可能先于心跳线程执行，因此还需要判断心跳当前是否处于中断状态
        return System.currentTimeMillis() - lastHeartbeatTime > MAX_HEARTBEAT_INTERVAL_MS || recoveredTime >= time - WorkerInfo.WORKER_TIMEOUT_MS;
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
     * 查询归属于本机，且截至指定时间归属权已经稳定的应用
     *
     * @param time 得出"没有收到消息"这一结论的时间
     * @return 应用 ID 列表
     */
    public List<Long> listStableOwnedAppIds(long time) {
        return appInfoRepository.listAppIdByCurrentServer(localAddress()).stream()
                .filter(appId -> isStable(appId, time))
                .collect(Collectors.toList());
    }

    private boolean isStable(Long appId, long time) {
        long ownedSince = Math.max(readyTime, appId2TakeoverTime.getOrDefault(appId, 0L));
        return ownedSince < time - WorkerInfo.WORKER_TIMEOUT_MS && !mayHaveLostReports(time);
    }

    private String localAddress() {
        return transportService.defaultProtocol().getAddress();
    }
}

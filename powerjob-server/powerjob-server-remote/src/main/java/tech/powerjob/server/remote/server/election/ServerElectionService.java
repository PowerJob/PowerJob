package tech.powerjob.server.remote.server.election;

import com.alibaba.fastjson.JSONObject;
import com.google.common.collect.Sets;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import tech.powerjob.common.exception.PowerJobException;
import tech.powerjob.common.request.ServerDiscoveryRequest;
import tech.powerjob.common.response.AskResponse;
import tech.powerjob.common.serialize.JsonUtils;
import tech.powerjob.remote.framework.base.URL;
import tech.powerjob.server.extension.LockService;
import tech.powerjob.server.persistence.remote.model.AppInfoDO;
import tech.powerjob.server.persistence.remote.repository.AppInfoRepository;
import tech.powerjob.server.remote.transporter.ProtocolInfo;
import tech.powerjob.server.remote.transporter.TransportService;
import tech.powerjob.server.remote.transporter.impl.ServerURLFactory;

import java.util.Date;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * Default server election policy, first-come, first-served, no load balancing capability
 *
 * @author tjq
 * @since 2021/2/9
 */
@Slf4j
@Service
public class ServerElectionService {

    private final LockService lockService;

    private final TransportService transportService;

    private final AppInfoRepository appInfoRepository;

    private final int accurateSelectServerPercentage;

    private final long pingTimeoutMs;

    private final int pingMaxAttempts;

    private final long pingRetryIntervalMs;

    private final long electionMaxDurationMs;

    private static final int RETRY_TIMES = 10;
    private static final long DEFAULT_PING_TIMEOUT_MS = 1000;
    private static final int DEFAULT_PING_MAX_ATTEMPTS = 2;
    private static final long DEFAULT_PING_RETRY_INTERVAL_MS = 200;
    private static final long DEFAULT_ELECTION_MAX_DURATION_MS = 4000;
    private static final String SERVER_ELECT_LOCK = "server_elect_%d";

    public ServerElectionService(LockService lockService, TransportService transportService, AppInfoRepository appInfoRepository, int accurateSelectServerPercentage) {
        this(lockService, transportService, appInfoRepository, accurateSelectServerPercentage,
                DEFAULT_PING_TIMEOUT_MS, DEFAULT_PING_MAX_ATTEMPTS, DEFAULT_PING_RETRY_INTERVAL_MS, DEFAULT_ELECTION_MAX_DURATION_MS);
    }

    public ServerElectionService(LockService lockService,
                                 TransportService transportService,
                                 AppInfoRepository appInfoRepository,
                                 int accurateSelectServerPercentage,
                                 long pingTimeoutMs,
                                 int pingMaxAttempts,
                                 long pingRetryIntervalMs) {
        this(lockService, transportService, appInfoRepository, accurateSelectServerPercentage,
                pingTimeoutMs, pingMaxAttempts, pingRetryIntervalMs, DEFAULT_ELECTION_MAX_DURATION_MS);
    }

    @Autowired
    public ServerElectionService(LockService lockService,
                                 TransportService transportService,
                                 AppInfoRepository appInfoRepository,
                                 @Value("${oms.accurate.select.server.percentage}") int accurateSelectServerPercentage,
                                 @Value("${oms.server.election.ping-timeout-ms:1000}") long pingTimeoutMs,
                                 @Value("${oms.server.election.ping-max-attempts:2}") int pingMaxAttempts,
                                 @Value("${oms.server.election.ping-retry-interval-ms:200}") long pingRetryIntervalMs,
                                 @Value("${oms.server.election.max-duration-ms:4000}") long electionMaxDurationMs) {
        this.lockService = lockService;
        this.transportService = transportService;
        this.appInfoRepository = appInfoRepository;
        this.accurateSelectServerPercentage = accurateSelectServerPercentage;
        this.pingTimeoutMs = pingTimeoutMs > 0 ? pingTimeoutMs : DEFAULT_PING_TIMEOUT_MS;
        this.pingMaxAttempts = pingMaxAttempts > 0 ? pingMaxAttempts : DEFAULT_PING_MAX_ATTEMPTS;
        this.pingRetryIntervalMs = Math.max(0, pingRetryIntervalMs);
        this.electionMaxDurationMs = electionMaxDurationMs > 0 ? electionMaxDurationMs : DEFAULT_ELECTION_MAX_DURATION_MS;
    }

    public String elect(ServerDiscoveryRequest request) {
        if (!accurate()) {
            final String currentServer = request.getCurrentServer();
            // 如果是本机，就不需要查数据库那么复杂的操作了，直接返回成功
            Optional<ProtocolInfo> localProtocolInfoOpt = Optional.ofNullable(transportService.allProtocols().get(request.getProtocol()));
            if (localProtocolInfoOpt.isPresent()) {
                if (localProtocolInfoOpt.get().getExternalAddress().equals(currentServer) || localProtocolInfoOpt.get().getAddress().equals(currentServer)) {
                    log.info("[ServerElection] this server[{}] is worker[appId={}]'s current server, skip check", currentServer, request.getAppId());
                    return currentServer;
                }
            }
        }
        return getServer0(request);
    }

    private String getServer0(ServerDiscoveryRequest discoveryRequest) {

        final Long appId = discoveryRequest.getAppId();
        final String protocol = discoveryRequest.getProtocol();
        Set<String> downServerCache = Sets.newHashSet();
        final long deadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(electionMaxDurationMs);

        for (int i = 0; i < RETRY_TIMES; i++) {
            if (Thread.currentThread().isInterrupted() || (i > 0 && remainingMs(deadlineNanos) <= 0)) {
                break;
            }

            // 无锁获取当前数据库中的Server
            Optional<AppInfoDO> appInfoOpt = appInfoRepository.findById(appId);
            if (!appInfoOpt.isPresent()) {
                throw new PowerJobException(appId + " is not registered!");
            }
            String appName = appInfoOpt.get().getAppName();
            String originServer = appInfoOpt.get().getCurrentServer();
            String activeAddress = activeAddress(originServer, downServerCache, protocol, deadlineNanos);
            if (StringUtils.isNotEmpty(activeAddress)) {
                return activeAddress;
            }
            if (Thread.currentThread().isInterrupted() || remainingMs(deadlineNanos) <= 0) {
                break;
            }

            // 无可用Server，重新进行Server选举，需要加锁
            String lockName = String.format(SERVER_ELECT_LOCK, appId);
            boolean lockStatus = lockService.tryLock(lockName, 30000);
            if (!lockStatus) {
                long sleepMs = Math.min(500L, remainingMs(deadlineNanos));
                if (sleepMs <= 0) {
                    break;
                }
                try {
                    Thread.sleep(sleepMs);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    break;
                }
                continue;
            }
            try {

                // 可能上一台机器已经完成了Server选举，需要再次判断
                AppInfoDO appInfo = appInfoRepository.findById(appId).orElseThrow(() -> new RuntimeException("impossible, unless we just lost our database."));
                String currentServer = appInfo.getCurrentServer();
                String address = activeAddress(currentServer, downServerCache, protocol, deadlineNanos);
                if (StringUtils.isNotEmpty(address)) {
                    return address;
                }
                if (Thread.currentThread().isInterrupted()) {
                    break;
                }
                if (StringUtils.isNotEmpty(currentServer) && !downServerCache.contains(currentServer)) {
                    log.warn("[ServerElection] skip takeover for app(appId={}) because server[{}] was not confirmed down before budget exhaustion.", appId, currentServer);
                    break;
                }

                // 篡位，如果本机存在协议，则作为Server调度该 worker
                final ProtocolInfo targetProtocolInfo = transportService.allProtocols().get(protocol);
                if (targetProtocolInfo != null) {
                    // 注意，写入 AppInfoDO#currentServer 的永远是 default 的绑定地址，仅在返回的时候特殊处理为协议地址
                    appInfo.setCurrentServer(transportService.defaultProtocol().getAddress());
                    appInfo.setGmtModified(new Date());

                    appInfoRepository.saveAndFlush(appInfo);
                    log.info("[ServerElection] this server({}) become the new server for app(appId={}).", appInfo.getCurrentServer(), appId);
                    return targetProtocolInfo.getExternalAddress();
                }
            }catch (Exception e) {
                log.error("[ServerElection] write new server to db failed for app {}.", appName, e);
            } finally {
                lockService.unlock(lockName);
            }
        }
        throw new PowerJobException("server elect failed for app " + appId);
    }

    /**
     * 判断指定server是否存活
     * @param serverAddress 需要检测的server地址（绑定的内网地址）
     * @param downServerCache 缓存，防止多次发送PING（这个QPS其实还蛮爆表的...）
     * @param protocol 协议，用于返回指定的地址
     * @return null or address（外部地址）
     */
    private String activeAddress(String serverAddress, Set<String> downServerCache, String protocol, long deadlineNanos) {

        if (downServerCache.contains(serverAddress)) {
            return null;
        }
        if (StringUtils.isEmpty(serverAddress)) {
            return null;
        }

        URL targetUrl = ServerURLFactory.ping2Friend(serverAddress);
        int completeAttempts = 0;
        boolean deterministicFailure = false;
        for (int attempt = 1; attempt <= pingMaxAttempts; attempt++) {
            if (Thread.currentThread().isInterrupted()) {
                break;
            }
            long budgetMs = remainingMs(deadlineNanos);
            if (budgetMs < pingTimeoutMs) {
                log.warn("[ServerElection] server[{}] ping aborted due to insufficient remaining election budget({}ms < {}ms)",
                        serverAddress, budgetMs, pingTimeoutMs);
                break;
            }
            Ping ping = new Ping();
            ping.setCurrentTime(System.currentTimeMillis());
            try {
                AskResponse response = transportService.ask(transportService.defaultProtocol().getProtocol(), targetUrl, ping, AskResponse.class)
                        .toCompletableFuture()
                        .get(pingTimeoutMs, TimeUnit.MILLISECONDS);
                if (response.isSuccess()) {
                    // 检测通过的是远程 server 的暴露地址，需要返回 worker 需要的协议地址
                    final JSONObject protocolInfo = JsonUtils.parseObject(response.getData(), JSONObject.class).getJSONObject(protocol);
                    if (protocolInfo != null) {
                        downServerCache.remove(serverAddress);
                        ProtocolInfo remoteProtocol = protocolInfo.toJavaObject(ProtocolInfo.class);
                        log.info("[ServerElection] server[{}] is active, it will be the master, final protocol={}", serverAddress, remoteProtocol);
                        // 4.3.3 升级 4.3.4 过程中，未升级的 server 还不存在 externalAddress，需要使用 address 兼容
                        return Optional.ofNullable(remoteProtocol.getExternalAddress()).orElse(remoteProtocol.getAddress());
                    } else {
                        log.warn("[ServerElection] server[{}] is active but don't have target protocol", serverAddress);
                        deterministicFailure = true;
                        break;
                    }
                }
                completeAttempts++;
                log.warn("[ServerElection] ping server[{}] failed on attempt {}/{}, response message={}", serverAddress, attempt, pingMaxAttempts, response.getMessage());
            } catch (TimeoutException te) {
                completeAttempts++;
                log.warn("[ServerElection] server[{}] was down due to ping timeout on attempt {}/{}!", serverAddress, attempt, pingMaxAttempts);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                log.warn("[ServerElection] server[{}] ping interrupted!", serverAddress, ie);
                break;
            } catch (Exception e) {
                completeAttempts++;
                log.warn("[ServerElection] server[{}] was down with unknown case on attempt {}/{}!", serverAddress, attempt, pingMaxAttempts, e);
            }
            if (attempt < pingMaxAttempts && pingRetryIntervalMs > 0) {
                long sleepMs = Math.min(pingRetryIntervalMs, remainingMs(deadlineNanos));
                if (sleepMs <= 0) {
                    break;
                }
                try {
                    Thread.sleep(sleepMs);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
        }
        if (deterministicFailure || completeAttempts >= pingMaxAttempts) {
            downServerCache.add(serverAddress);
        }
        return null;
    }

    private long remainingMs(long deadlineNanos) {
        return TimeUnit.NANOSECONDS.toMillis(deadlineNanos - System.nanoTime());
    }

    private boolean accurate() {
        return ThreadLocalRandom.current().nextInt(100) < accurateSelectServerPercentage;
    }
}

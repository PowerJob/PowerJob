package tech.powerjob.worker.common.utils;

import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import tech.powerjob.common.response.ResultDTO;
import tech.powerjob.common.serialize.JsonUtils;
import tech.powerjob.common.utils.HttpUtils;
import tech.powerjob.common.utils.NetUtils;
import tech.powerjob.common.utils.net.PingPongServer;
import tech.powerjob.common.utils.net.PingPongSocketServer;

import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.net.SocketException;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * PowerJob Worker 专用的网络工具类
 *
 * @author tjq
 * @since 2024/2/8
 */
@Slf4j
public class WorkerNetUtils {

    private static final String SERVER_CONNECTIVITY_CHECK_URL_PATTERN = "http://%s/server/checkConnectivity?targetIp=%s&targetPort=%d";
    /**
     * @return
     * @throws SocketException
     * @描述 获取IP
     * @author ZhangYi
     * @时间 2019-06-20 14:43:34
     */
    public static String getLocalHost() throws SocketException {
        String local = "127.0.0.1";
        // networks
        Map<String, NetworkInterface> networks = networks();
        // networks entrySet
        for (Map.Entry<String, NetworkInterface> entry : networks.entrySet()) {
            String host = entry.getKey();
            NetworkInterface network = entry.getValue();
            // 网卡名称
            String netname = System.getProperty("network.name");
            if (StringUtils.isBlank(netname)) {
                netname = System.getenv("network.name");
            }
            if (StringUtils.isBlank(netname)) {
                netname = System.getProperty("NETWORK_NAME");
            }
            if (StringUtils.isBlank(netname)) {
                netname = System.getenv("NETWORK_NAME");
            }
            log.info("==>>>netname:{},host:{},name:{},displayName:{}", netname, host, network.getName(), network.getDisplayName());
            if (StringUtils.isNotBlank(netname) && (netname.equalsIgnoreCase(network.getName()) || netname.equalsIgnoreCase(network.getDisplayName()))) {
                local = host;
                log.info("++>>>netname:{},host:{},name:{},displayName:{}", netname, host, network.getName(), network.getDisplayName());
                break;
            }
            if (network.isLoopback() || network.isVirtual()) {
                continue;
            }
            String[] splits = host.split("\\.");
            if (splits.length != 4) {
                continue;
            }
            if (!(host.startsWith("192.168") || host.startsWith("172.") && Integer.valueOf(splits[1]) >= 16 && Integer.valueOf(splits[1]) <= 31 || host.startsWith("10.") && Integer.valueOf(splits[1]) >= 0 && Integer.valueOf(splits[1]) <= 255)) {
                continue;
            }
            if (host.endsWith(".0") || host.endsWith(".1") || host.endsWith(".255") || host.endsWith(".254")) {
                continue;
            }
            if (StringUtils.isNotBlank(network.getDisplayName()) && network.getDisplayName().toLowerCase().contains("loopback")) {
                continue;
            }
            local = host;
        }
        return local;
    }

    /**
     * @return
     * @描述 获取所有网卡
     * @author ZhangYi
     * @时间 2019-06-20 14:44:07
     */
    public static Map<String, NetworkInterface> networks() {
        Map<String, NetworkInterface> networks = new HashMap<>();
        try {
            // NetworkInterface
            Enumeration<NetworkInterface> networkInterfaces = NetworkInterface.getNetworkInterfaces();
            NetworkInterface network;
            Enumeration<InetAddress> inetAddresses;
            InetAddress inetAddress;
            String host;
            // while networkInterfaces
            while (networkInterfaces.hasMoreElements()) {
                network = networkInterfaces.nextElement();
                inetAddresses = network.getInetAddresses();
                while (inetAddresses.hasMoreElements()) {
                    inetAddress = inetAddresses.nextElement();
                    if (inetAddress instanceof Inet4Address) { // IPV4
                        host = inetAddress.getHostAddress();
                        networks.put(host, network);
                        log.info("--host:{},name:{},displayName:{},Loopback:{},PointToPoint:{},Up:{},Virtual:{},Index:{},MTU:{}", host, network.getName(), network.getDisplayName(), network.isLoopback(), network.isPointToPoint(), network.isUp(), network.isVirtual(), network.getIndex(), network.getMTU());
                    }
                }
            }
        } catch (SocketException e) {
            log.error("--Get networks Error!", e);
        }
        return networks;
    }
    /**
     * 多网卡情况下，解析可与 server 通讯的本地 IP 地址
     * @param port 目标端口
     * @param serverAddress server 服务地址
     * @return 本机IP
     */
    public static String parseLocalBindIp(int port, List<String> serverAddress) {
        PingPongServer pingPongServer = null;

        try {
            pingPongServer = new PingPongSocketServer();
            pingPongServer.initialize(port);
            log.info("[WorkerNetUtils] initialize PingPongSocketServer successfully~");

            return NetUtils.getLocalHostWithNetworkInterfaceChecker(((networkInterface, inetAddress) -> {

                if (inetAddress == null) {
                    log.info("[WorkerNetUtils] [networkInterface:{}] skip due to inetAddress is null!", networkInterface);
                    return false;
                }

                String workerIp = inetAddress.getHostAddress();
                for (String address : serverAddress) {
                    String url = String.format(SERVER_CONNECTIVITY_CHECK_URL_PATTERN, address, workerIp, port);
                    try {
                        String resp = HttpUtils.get(url);
                        log.info("[WorkerNetUtils] [networkInterface:{},inetAddress:{}] check connectivity by url[{}], response: {}", networkInterface, inetAddress, url, resp);
                        if (StringUtils.isNotEmpty(resp)) {
                            ResultDTO<?> resultDTO = JsonUtils.parseObject(resp, ResultDTO.class);
                            boolean ret = Boolean.TRUE.toString().equalsIgnoreCase(String.valueOf(resultDTO.getData()));
                            if (ret) {
                                return true;
                            }
                        }
                    } catch (Exception ignore) {
                    }
                }
                return false;
            }));

        } catch (Exception e) {
            log.warn("[WorkerNetUtils] PingPongSocketServer failed to start, which may result in an incorrectly bound IP, please pay attention to the initialize log.", e);
        } finally {
            if (pingPongServer != null) {
                try {
                    pingPongServer.close();
                    log.info("[WorkerNetUtils] close PingPongSocketServer successfully~");
                } catch (Exception e) {
                    log.warn("[WorkerNetUtils] close PingPongSocketServer failed!", e);
                }
            }
        }

        return NetUtils.getLocalHostWithNetworkInterfaceChecker(null);
    }

}

package tech.powerjob.server.web.controller;

import java.time.Clock;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.Map;

import javax.servlet.http.HttpServletRequest;

import org.apache.commons.lang3.StringUtils;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import com.google.common.collect.Maps;

import tech.powerjob.common.utils.NetUtils;

/**
 * @project SF_Common_Service
 * @description Docket健康检查
 * @author ZhangYi
 * @date 2019/09/23 16:47:57
 * @version 1.0.0 
 * @Jdk 1.8
 */
@RestController
@RequestMapping(value = "/docket")
public class DocketController{
	protected static final String DEFAULT_API_TAG_NAME = "系统默认接口";
	/**
     * 请求头未知信息
     */
	public static final String HEADER_UNKNOWN = "unknown";
	/**
	 * 分隔符:冒号符(:)
	 */
	public static final String DELIMITER_COLON = ":";
	
    @GetMapping(value = "/health")
	public ResponseEntity<Object> health() throws Exception {
    	String host = getHostAddr();
    	Map<String,Object> result = Maps.newHashMap();
    	result.put("clientIP", host);
    	result.put("serverIP", NetUtils.getLocalHost());
    	result.put("serverIPv6", NetUtils.getLocalHost(true));
    	result.put("status", HttpStatus.OK);
    	result.put("timestamp", Clock.systemUTC().millis());
    	result.put("datetime", LocalDateTime.now());
    	Map<String, String> zones = ZoneId.SHORT_IDS;
    	String zoneId = ZoneId.systemDefault().getId();
    	result.put("timezone", zones.containsKey(zoneId)?zones.get(zoneId):ZoneId.systemDefault());
    	return new ResponseEntity<>(result,HttpStatus.OK);
    }
    /**
     * 描述:获取客户端IP地址
     * 
     * @author ZhangYi 时间:2016年2月3日 上午10:43:55 参数：(参数列表)
     * 
     * @param request
     * @return
     */
    public static String getHostAddr() {
    	HttpServletRequest request = ((ServletRequestAttributes)RequestContextHolder.currentRequestAttributes()).getRequest();
    	return httpRequestAddr(request);
    }
    /**
	 * @描述		获取客户端IP地址
	 * @author	ZhangYi
	 * @时间		2024年12月30日 上午10:54:57
	 * @param 	request	
	 * @return
	 */
    public static String httpRequestAddr(HttpServletRequest request) {
    	if(request == null) {
    		return "0.0.0.0";
    	}
    	String host = request.getHeader(HttpHeaders.HOST);
        if(StringUtils.isNotBlank(host)&&host.indexOf(DELIMITER_COLON)>1) {
        	host= host.substring(0, host.indexOf(DELIMITER_COLON));
        }
        if (StringUtils.isEmpty(host) || HEADER_UNKNOWN.equalsIgnoreCase(host)) {
        	host = request.getHeader("X-Real-IP");
        }
        if (StringUtils.isEmpty(host) || HEADER_UNKNOWN.equalsIgnoreCase(host)) {
        	host = request.getHeader("X-FORWARDED-FOR");
        }
        if (StringUtils.isEmpty(host) || HEADER_UNKNOWN.equalsIgnoreCase(host)) {
        	host = request.getHeader("X-Forwarded-For");
        }
        if (StringUtils.isEmpty(host) || HEADER_UNKNOWN.equalsIgnoreCase(host)) {
        	host = request.getHeader("Proxy-Client-IP");
        }
        if (StringUtils.isEmpty(host) || HEADER_UNKNOWN.equalsIgnoreCase(host)) {
        	host = request.getHeader("WL-Proxy-Client-IP");
        }
        if (StringUtils.isEmpty(host) || HEADER_UNKNOWN.equalsIgnoreCase(host)) {
        	host = request.getHeader("HTTP_CLIENT_IP");
        }
        if (StringUtils.isEmpty(host) || HEADER_UNKNOWN.equalsIgnoreCase(host)) {
        	host = request.getHeader("HTTP_X_FORWARDED_FOR");
        }
        if (StringUtils.isEmpty(host) || HEADER_UNKNOWN.equalsIgnoreCase(host)) {
        	host = request.getRemoteAddr();
        }
        if (!StringUtils.isEmpty(host) && host.indexOf(",") != -1) {
        	host = host.substring(host.lastIndexOf(",") + 1, host.length()).trim();
        }
        if (StringUtils.isEmpty(host) || host.equals("0:0:0:0:0:0:0:1")) {
            host = request.getServerName();
        }
        return StringUtils.isEmpty(host) || host.equals("localhost") ? "127.0.0.1" : host;
    }
}
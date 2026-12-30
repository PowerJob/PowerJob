package tech.powerjob.official.processors.impl;

import com.alibaba.fastjson.JSONObject;
import com.sun.net.httpserver.HttpServer;
import org.apache.commons.io.IOUtils;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tech.powerjob.official.processors.TestUtils;
import tech.powerjob.worker.core.processor.ProcessResult;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Collections;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import static org.junit.jupiter.api.Assertions.*;

/**
 * HttpProcessorTest
 *
 * @author tjq
 * @since 2021/1/31
 */
class HttpProcessorTest {

    private final ExecutorService executor = Executors.newCachedThreadPool();
    private final CountDownLatch stopped = new CountDownLatch(1);
    private HttpServer server;

    @BeforeEach
    void setUp() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        // answers with everything the processor has sent
        server.createContext("/echo", exchange -> {
            String request = String.join("|", exchange.getRequestMethod(),
                    String.valueOf(exchange.getRequestHeaders().getFirst("Content-Type")),
                    String.valueOf(exchange.getRequestHeaders().getFirst("X-Test")),
                    IOUtils.toString(exchange.getRequestBody(), StandardCharsets.UTF_8));
            byte[] response = request.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, response.length);
            exchange.getResponseBody().write(response);
            exchange.close();
        });
        server.createContext("/error", exchange -> {
            exchange.sendResponseHeaders(500, -1);
            exchange.close();
        });
        server.createContext("/never", exchange -> {
            try {
                stopped.await();
            } catch (InterruptedException ignore) {
                // the test is over
            }
            exchange.close();
        });
        server.setExecutor(executor);
        server.start();
    }

    @AfterEach
    void tearDown() {
        stopped.countDown();
        server.stop(0);
        executor.shutdownNow();
    }

    @Test
    void testDefaultMethod() throws Exception {
        assertSent("GET|null|null|", params("/echo"));
    }

    @Test
    void testGet() throws Exception {
        JSONObject params = params("/echo");
        params.put("method", "get");
        params.put("headers", Collections.singletonMap("X-Test", "header"));
        assertSent("GET|null|header|", params);
    }

    @Test
    void testPost() throws Exception {
        JSONObject params = params("/echo");
        params.put("method", "POST");
        params.put("mediaType", "text/plain; charset=utf-8");
        params.put("body", "内容");
        assertSent("POST|text/plain; charset=utf-8|null|内容", params);
    }

    @Test
    void testPostDefaultJson() throws Exception {
        JSONObject params = params("/echo");
        params.put("method", "POST");
        assertSent("POST|application/json; charset=utf-8|null|{}", params);
    }

    @Test
    void testPostDefaultWithMediaType() throws Exception {
        JSONObject params = params("/echo");
        params.put("method", "POST");
        params.put("mediaType", "application/json");
        assertSent("POST|application/json; charset=utf-8|null|{}", params);
    }

    @Test
    void testErrorStatus() throws Exception {
        ProcessResult result = process(params("/error"));
        assertFalse(result.isSuccess());
        assertTrue(result.getMsg().startsWith("code:500"), result.getMsg());
    }

    /**
     * GitHub#200
     */
    @Test
    void testTimeout() throws Exception {
        JSONObject params = params("/never");
        params.put("timeout", 1);
        ProcessResult result = assertTimeoutPreemptively(Duration.ofSeconds(20), () -> process(params));
        assertFalse(result.isSuccess());
        assertTrue(result.getMsg().contains("timeout"), result.getMsg());
    }

    private JSONObject params(String path) {
        JSONObject params = new JSONObject();
        params.put("url", "http://127.0.0.1:" + server.getAddress().getPort() + path);
        return params;
    }

    private static ProcessResult process(JSONObject params) throws Exception {
        return new HttpProcessor().process(TestUtils.genTaskContext(params.toJSONString()));
    }

    private static void assertSent(String expected, JSONObject params) throws Exception {
        ProcessResult result = process(params);
        assertTrue(result.isSuccess(), result.getMsg());
        assertEquals("code:200, body:" + expected, result.getMsg());
    }
}

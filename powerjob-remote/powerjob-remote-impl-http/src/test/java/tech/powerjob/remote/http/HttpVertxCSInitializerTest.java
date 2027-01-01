package tech.powerjob.remote.http;

import com.google.common.collect.Lists;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import tech.powerjob.common.enums.Protocol;
import tech.powerjob.remote.framework.BenchmarkActor;
import tech.powerjob.remote.framework.actor.Actor;
import tech.powerjob.remote.framework.actor.Handler;
import tech.powerjob.remote.framework.base.Address;
import tech.powerjob.remote.framework.base.HandlerLocation;
import tech.powerjob.remote.framework.base.RemotingException;
import tech.powerjob.remote.framework.base.URL;
import tech.powerjob.remote.framework.engine.EngineConfig;
import tech.powerjob.remote.framework.engine.RemoteEngine;
import tech.powerjob.remote.framework.engine.impl.PowerJobRemoteEngine;
import tech.powerjob.remote.framework.transporter.Transporter;

import java.io.IOException;
import java.net.ServerSocket;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/**
 * HttpVertxCSInitializerTest
 *
 * @author tjq
 * @since 2023/1/2
 */
class HttpVertxCSInitializerTest {

    private static final int RESPONSE_SIZE = 10240;

    private static final RemoteEngine ENGINE = new PowerJobRemoteEngine();
    private static final CallbackActor CALLBACK_ACTOR = new CallbackActor();

    private static Address address;
    private static Transporter transporter;

    @BeforeAll
    static void startEngine() throws IOException {
        address = new Address().setHost("127.0.0.1").setPort(findFreePort());
        transporter = ENGINE.start(new EngineConfig()
                .setType(Protocol.HTTP.name())
                .setBindAddress(address)
                .setActorList(Lists.newArrayList(new BenchmarkActor(), CALLBACK_ACTOR))).getTransporter();
    }

    @AfterAll
    static void closeEngine() throws IOException {
        ENGINE.close();
    }

    @Test
    void askReturnsTheObject() throws Exception {
        BenchmarkActor.BenchmarkResponse response = ask("benchmark", "standard", BenchmarkActor.BenchmarkResponse.class);
        assertTrue(response.isSuccess());
        assertEquals("request from test", response.getContent());
        assertEquals(RESPONSE_SIZE, response.getExtra().length());
    }

    @Test
    void askReturnsTheString() throws Exception {
        assertEquals(RESPONSE_SIZE, ask("benchmark", "stringReturn", String.class).length());
    }

    @Test
    void askCompletesWhenTheHandlerReturnsNothing() throws Exception {
        assertEquals("", ask("benchmark", "emptyReturn", String.class));
    }

    @Test
    void tellReachesTheHandler() throws Exception {
        transporter.tell(url("callback", "receive"), request());
        assertEquals(request(), CALLBACK_ACTOR.received.get(10, TimeUnit.SECONDS));
    }

    @Test
    void askFailsWhenTheHandlerThrows() {
        ExecutionException e = assertThrows(ExecutionException.class, () -> ask("callback", "fail", String.class));
        assertInstanceOf(RemotingException.class, e.getCause());
        assertTrue(e.getCause().getMessage().contains("status: 500"), e.getCause().getMessage());
    }

    private static <T> T ask(String rootPath, String methodPath, Class<T> type) throws Exception {
        return transporter.ask(url(rootPath, methodPath), request(), type).toCompletableFuture().get(10, TimeUnit.SECONDS);
    }

    private static URL url(String rootPath, String methodPath) {
        return new URL().setAddress(address).setLocation(new HandlerLocation().setRootPath(rootPath).setMethodPath(methodPath));
    }

    private static BenchmarkActor.BenchmarkRequest request() {
        return new BenchmarkActor.BenchmarkRequest().setContent("request from test").setResponseSize(RESPONSE_SIZE);
    }

    private static int findFreePort() throws IOException {
        try (ServerSocket socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        }
    }

    @Actor(path = "callback")
    public static class CallbackActor {

        private final CompletableFuture<BenchmarkActor.BenchmarkRequest> received = new CompletableFuture<>();

        @Handler(path = "receive")
        public void receive(BenchmarkActor.BenchmarkRequest request) {
            received.complete(request);
        }

        @Handler(path = "fail")
        public String fail(BenchmarkActor.BenchmarkRequest request) {
            throw new IllegalStateException("expected by the test");
        }
    }
}

package tech.powerjob.remote.mu;

import io.netty.channel.embedded.EmbeddedChannel;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tech.powerjob.common.request.ServerQueryInstanceStatusReq;
import tech.powerjob.common.response.AskResponse;
import tech.powerjob.remote.framework.base.Address;
import tech.powerjob.remote.framework.base.HandlerLocation;
import tech.powerjob.remote.framework.base.RemotingException;
import tech.powerjob.remote.framework.base.ServerType;
import tech.powerjob.remote.framework.base.URL;
import tech.powerjob.remote.framework.cs.CSInitializerConfig;

import java.lang.reflect.Field;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.Delayed;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Every ask needs a timeout, but must not keep a thread or a timeout task after it is completed (#1191)
 *
 * @author Echo009
 * @since 2026-12-27
 */
class MuTransporterTest {

    private static final int WORKER_PORT = 27777;

    private final ChannelManager channelManager = new ChannelManager();
    private final EmbeddedChannel worker = new EmbeddedChannel();
    private final MuTransporter transporter = new MuTransporter(channelManager, ServerType.SERVER, null);

    @BeforeEach
    void registerWorker() {
        channelManager.registerWorkerChannel(address(WORKER_PORT), worker);
    }

    @AfterEach
    void closeWorker() {
        worker.finishAndReleaseAll();
    }

    @Test
    void asksDoNotCreateOneThreadEach() {
        Set<Thread> before = Thread.getAllStackTraces().keySet();
        for (int i = 0; i < 50; i++) {
            CompletableFuture<AskResponse> future = ask(WORKER_PORT);
            channelManager.completePendingRequest(sentRequestId(), AskResponse.succeed(null));
            assertTrue(future.getNow(null).isSuccess());
        }
        Set<Thread> created = new HashSet<>(Thread.getAllStackTraces().keySet());
        created.removeAll(before);
        // one is expected, the others leave room for threads which have nothing to do with this test
        assertTrue(created.size() < 10, () -> "created by 50 asks: " + created);
    }

    @Test
    void completedAsksLeaveNothingBehind() throws Exception {
        CompletableFuture<AskResponse> answered = ask(WORKER_PORT);
        String answeredId = sentRequestId();
        CompletableFuture<AskResponse> refused = ask(WORKER_PORT);
        String refusedId = sentRequestId();
        CompletableFuture<AskResponse> unreachable = ask(WORKER_PORT + 1);
        assertEquals(2, timeoutScheduler(transporter).getQueue().size());

        channelManager.completePendingRequest(answeredId, AskResponse.succeed(null));
        channelManager.completePendingRequestExceptionally(refusedId, new IllegalStateException("refused"));

        assertTrue(answered.getNow(null).isSuccess());
        assertEquals("refused", causeOf(refused).getMessage());
        assertInstanceOf(RemotingException.class, causeOf(unreachable));
        assertTrue(timeoutScheduler(transporter).getQueue().isEmpty());
        assertNoPendingState();
    }

    @Test
    void anUnansweredAskTimesOut() throws Exception {
        CompletableFuture<AskResponse> future = ask(WORKER_PORT);
        assertFalse(future.isDone());

        Runnable timeoutTask = timeoutScheduler(transporter).getQueue().element();
        long delay = ((Delayed) timeoutTask).getDelay(TimeUnit.SECONDS);
        assertTrue(delay > 20 && delay <= 30, () -> "seconds until the timeout: " + delay);
        // run it right now instead of waiting for it
        timeoutTask.run();

        assertInstanceOf(TimeoutException.class, causeOf(future));
        assertNoPendingState();
    }

    @Test
    void closingRejectsNewAsksAndKeepsTheTimeoutOfPendingOnes() throws Exception {
        CompletableFuture<AskResponse> pending = ask(WORKER_PORT);
        String pendingId = sentRequestId();

        transporter.close();

        assertThrows(RemotingException.class, () -> ask(WORKER_PORT));
        assertFalse(pending.isDone());
        assertEquals(1, timeoutScheduler(transporter).getQueue().size());

        channelManager.completePendingRequest(pendingId, AskResponse.succeed(null));
        assertTrue(pending.getNow(null).isSuccess());
        assertNoPendingState();
        assertTrue(timeoutScheduler(transporter).awaitTermination(3, TimeUnit.SECONDS), "the timeout thread is still alive");
    }

    @Test
    void closingTheInitializerClosesItsTransporter() throws Exception {
        MuCSInitializer initializer = new MuCSInitializer();
        initializer.init(new CSInitializerConfig().setServerType(ServerType.WORKER).setBindAddress(address(0)));
        ScheduledThreadPoolExecutor scheduler = timeoutScheduler(initializer.buildTransporter());

        initializer.close();

        assertTrue(scheduler.isShutdown());
    }

    private CompletableFuture<AskResponse> ask(int port) {
        URL url = new URL().setServerType(ServerType.WORKER).setAddress(address(port))
                .setLocation(new HandlerLocation().setRootPath("test").setMethodPath("ask"));
        return transporter.ask(url, new ServerQueryInstanceStatusReq(1L, null), AskResponse.class).toCompletableFuture();
    }

    private String sentRequestId() {
        MuMessage message = worker.readOutbound();
        return message.getRequestId();
    }

    private static Address address(int port) {
        return new Address().setHost("127.0.0.1").setPort(port);
    }

    private static Throwable causeOf(CompletableFuture<?> future) {
        assertTrue(future.isDone());
        return assertThrows(CompletionException.class, future::join).getCause();
    }

    private static ScheduledThreadPoolExecutor timeoutScheduler(Object transporter) throws Exception {
        return (ScheduledThreadPoolExecutor) read(transporter, "timeoutScheduler");
    }

    private void assertNoPendingState() throws Exception {
        for (String name : new String[]{"pendingRequests", "requestResponseTypes"}) {
            assertTrue(((Map<?, ?>) read(channelManager, name)).isEmpty(), name);
        }
    }

    private static Object read(Object target, String name) throws Exception {
        Field field = target.getClass().getDeclaredField(name);
        field.setAccessible(true);
        return field.get(target);
    }
}

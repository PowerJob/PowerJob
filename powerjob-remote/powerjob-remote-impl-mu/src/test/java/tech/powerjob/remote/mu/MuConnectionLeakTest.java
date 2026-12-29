package tech.powerjob.remote.mu;

import io.netty.bootstrap.ServerBootstrap;
import io.netty.channel.Channel;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.channel.nio.NioEventLoopGroup;
import io.netty.channel.socket.SocketChannel;
import io.netty.channel.socket.nio.NioServerSocketChannel;
import io.netty.util.concurrent.DefaultPromise;
import org.junit.jupiter.api.Test;
import tech.powerjob.remote.framework.base.Address;

import java.lang.reflect.Field;
import java.net.InetSocketAddress;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.*;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Connections and their listeners must not pile up
 *
 * @author Echo009
 * @since 2026/12/29
 */
class MuConnectionLeakTest {

    private static final int THREADS = 16;
    private static final int ROUNDS = 300;

    @Test
    void concurrentCallersShareOneConnection() throws Exception {
        EventLoopGroup boss = new NioEventLoopGroup(1);
        EventLoopGroup workers = new NioEventLoopGroup(4);
        ExecutorService callers = Executors.newFixedThreadPool(THREADS);
        try {
            Channel peer = new ServerBootstrap().group(boss, workers).channel(NioServerSocketChannel.class)
                    .childHandler(new ChannelInitializer<SocketChannel>() {
                        @Override
                        protected void initChannel(SocketChannel channel) { }
                    }).bind("127.0.0.1", 0).sync().channel();
            Address address = new Address().setHost("127.0.0.1").setPort(((InetSocketAddress) peer.localAddress()).getPort());

            int duplicated = 0;
            for (int round = 0; round < ROUNDS; round++) {
                MuConnectionManager manager = new MuConnectionManager(workers, new ChannelManager(), new SharedHandler(), address);
                CyclicBarrier start = new CyclicBarrier(THREADS);
                List<Future<CompletableFuture<Channel>>> calls = new ArrayList<>();
                for (int i = 0; i < THREADS; i++) {
                    calls.add(callers.submit(() -> {
                        start.await(5, TimeUnit.SECONDS);
                        return manager.getOrCreateConnection(address);
                    }));
                }
                Set<Channel> channels = ConcurrentHashMap.newKeySet();
                for (Future<CompletableFuture<Channel>> call : calls) {
                    channels.add(call.get(5, TimeUnit.SECONDS).get(5, TimeUnit.SECONDS));
                }
                duplicated += channels.size() > 1 ? 1 : 0;
                for (Channel channel : channels) {
                    channel.close().sync();
                }
            }
            assertEquals(0, duplicated, "rounds with more than one connection");
        } finally {
            callers.shutdownNow();
            boss.shutdownGracefully(0, 2, TimeUnit.SECONDS);
            workers.shutdownGracefully(0, 2, TimeUnit.SECONDS).await(3, TimeUnit.SECONDS);
        }
    }

    @Test
    void closedConnectionIsReplaced() throws Exception {
        EventLoopGroup workers = new NioEventLoopGroup(2);
        try {
            Channel peer = new ServerBootstrap().group(workers).channel(NioServerSocketChannel.class)
                    .childHandler(new SharedHandler()).bind("127.0.0.1", 0).sync().channel();
            Address address = new Address().setHost("127.0.0.1").setPort(((InetSocketAddress) peer.localAddress()).getPort());
            MuConnectionManager manager = new MuConnectionManager(workers, new ChannelManager(), new SharedHandler(), address);
            Channel first = manager.getOrCreateConnection(address).get(5, TimeUnit.SECONDS);
            assertSame(first, manager.getOrCreateConnection(address).get(5, TimeUnit.SECONDS));

            first.close().sync();

            Channel second = manager.getOrCreateConnection(address).get(5, TimeUnit.SECONDS);
            assertNotSame(first, second);
            assertTrue(second.isActive());
        } finally {
            workers.shutdownGracefully(0, 2, TimeUnit.SECONDS).await(3, TimeUnit.SECONDS);
        }
    }

    @Test
    void failedConnectionIsNotReused() throws Exception {
        EventLoopGroup workers = new NioEventLoopGroup(1);
        try {
            Address nobody = new Address().setHost("127.0.0.1").setPort(1);
            MuConnectionManager manager = new MuConnectionManager(workers, new ChannelManager(), new SharedHandler(), nobody);
            CompletableFuture<Channel> first = manager.getOrCreateConnection(nobody);
            assertThrows(ExecutionException.class, () -> first.get(5, TimeUnit.SECONDS));
            assertNotSame(first, manager.getOrCreateConnection(nobody));
        } finally {
            workers.shutdownGracefully(0, 2, TimeUnit.SECONDS).await(3, TimeUnit.SECONDS);
        }
    }

    /**
     * A heartbeat may have been read together with the message which caused the channel to be closed.
     */
    @Test
    void heartbeatOfAClosedChannelIsIgnored() {
        ChannelManager manager = new ChannelManager();
        Address address = new Address().setHost("127.0.0.1").setPort(19003);
        EmbeddedChannel channel = new EmbeddedChannel();
        manager.registerWorkerChannel(address, channel);
        channel.close();

        manager.registerWorkerChannel(address, channel);

        assertNull(manager.getWorkerChannel(address));
        channel.finishAndReleaseAll();
    }

    @Test
    void heartbeatsDoNotAddListeners() throws Exception {
        ChannelManager manager = new ChannelManager();
        Address address = new Address().setHost("127.0.0.1").setPort(19003);
        EmbeddedChannel channel = new EmbeddedChannel();
        EmbeddedChannel duplicate = new EmbeddedChannel();
        try {
            manager.registerWorkerChannel(address, channel);
            manager.registerWorkerChannel(address, duplicate);
            int listeners = countListeners(channel);
            for (int i = 0; i < 100; i++) {
                manager.registerWorkerChannel(address, duplicate);
                manager.registerWorkerChannel(address, channel);
            }
            assertEquals(listeners, countListeners(channel));
            assertSame(channel, manager.getWorkerChannel(address), "the last heartbeat decides");

            channel.close();
            assertNull(manager.getWorkerChannel(address));
            manager.registerWorkerChannel(address, duplicate);
            assertSame(duplicate, manager.getWorkerChannel(address));
            duplicate.close();
            assertNull(manager.getWorkerChannel(address));
        } finally {
            channel.finishAndReleaseAll();
            duplicate.finishAndReleaseAll();
        }
    }

    /**
     * Netty keeps a single listener in a field of its own, more of them in an array.
     */
    private static int countListeners(Channel channel) throws Exception {
        int count = 0;
        for (Field field : DefaultPromise.class.getDeclaredFields()) {
            if (!field.getName().startsWith("listener")) {
                continue;
            }
            field.setAccessible(true);
            Object value = field.get(channel.closeFuture());
            if (value == null) {
                continue;
            }
            if (value.getClass().getSimpleName().equals("DefaultFutureListeners")) {
                Field size = value.getClass().getDeclaredField("size");
                size.setAccessible(true);
                count += size.getInt(value);
            } else {
                count++;
            }
        }
        return count;
    }

    @io.netty.channel.ChannelHandler.Sharable
    private static class SharedHandler extends ChannelInboundHandlerAdapter {
    }
}

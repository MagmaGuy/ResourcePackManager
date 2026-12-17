package com.magmaguy.resourcepackmanager.http.delivery;

import com.magmaguy.resourcepackmanager.http.MagmaguyRspClient.ProbeResult;
import com.magmaguy.resourcepackmanager.http.gameport.GamePortPackService;
import com.magmaguy.resourcepackmanager.http.gameport.ServerChannelInjector;
import io.netty.bootstrap.ServerBootstrap;
import io.netty.channel.Channel;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.nio.NioEventLoopGroup;
import io.netty.channel.socket.nio.NioServerSocketChannel;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Addresses claimed by clients, checked against a real same-port listener on loopback. */
class PlayerHostRoutesTest {

    private final RouteVerifier verifier = new RouteVerifier();
    private EventLoopGroup group;
    private Channel listener;
    private GamePortPackService service;
    private int port;

    @BeforeEach
    void start() throws Exception {
        service = new GamePortPackService(verifier::observe);
        group = new NioEventLoopGroup(1);
        listener = new ServerBootstrap().group(group).channel(NioServerSocketChannel.class)
                .childHandler(new ChannelInitializer<Channel>() {
                    @Override
                    protected void initChannel(Channel channel) {
                        channel.pipeline().addLast(new ChannelInboundHandlerAdapter());
                    }
                }).bind(new InetSocketAddress("127.0.0.1", 0)).sync().channel();
        port = ((InetSocketAddress) listener.localAddress()).getPort();
        ServerChannelInjector.inject(listener, service);
    }

    @AfterEach
    void stop() throws Exception {
        service.close();
        listener.close().sync();
        group.shutdownGracefully(0, 1, java.util.concurrent.TimeUnit.SECONDS).sync();
    }

    @Test
    void anAddressIsUsedOnlyOnceARequestToItArrivedHere() {
        PlayerHostRoutes routes = new PlayerHostRoutes(verifier, Runnable::run, null);
        HostPort ours = HostPort.parse("127.0.0.1", port);
        assertNull(routes.trustedBase(ours), "a claim alone is never put in a URL");
        routes.prepare(ours);
        assertEquals("http://127.0.0.1:" + port, routes.trustedBase(ours));
        assertEquals(PlayerHostRoutes.Trust.TRUSTED, routes.snapshot().get(0).trust());
    }

    @Test
    void anAddressThatLeadsElsewhereIsNeverUsed() throws Exception {
        // Another service entirely: it accepts the connection but is not this server.
        try (ServerSocket other = new ServerSocket(0, 5, java.net.InetAddress.getByName("127.0.0.1"))) {
            PlayerHostRoutes routes = new PlayerHostRoutes(verifier, Runnable::run, null);
            HostPort elsewhere = HostPort.parse("127.0.0.1", other.getLocalPort());
            Thread closer = new Thread(() -> {
                try {
                    other.accept().close();
                } catch (Exception ignored) {
                }
            });
            closer.start();
            routes.prepare(elsewhere);
            closer.join(3000);
            assertNull(routes.trustedBase(elsewhere));
            assertEquals(PlayerHostRoutes.Trust.UNTRUSTED, routes.snapshot().get(0).trust());
        }
    }

    @Test
    void anAddressThisServerCannotReachIsConfirmedByTheOutsideProbe() {
        // No hairpin: this server's own request goes nowhere, but the outside request arrives.
        HostPort unreachableFromHere = HostPort.parse("192.0.2.1", 9);
        PlayerHostRoutes routes = new PlayerHostRoutes(verifier, Runnable::run, url -> {
            String nonce = url.substring(url.lastIndexOf('-') + 1);
            assertTrue(verifier.observe(nonce));
            return new ProbeResult(true, 200, 20, null);
        });
        routes.prepare(unreachableFromHere);
        assertEquals("http://192.0.2.1:9", routes.trustedBase(unreachableFromHere));
    }

    @Test
    void checksAreBoundedAndNotRepeatedPerAddress() {
        AtomicInteger outside = new AtomicInteger();
        PlayerHostRoutes routes = new PlayerHostRoutes(verifier, task -> { }, url -> {
            outside.incrementAndGet();
            return new ProbeResult(false, 0, 0, "CONNECT_TIMEOUT");
        });
        for (int index = 0; index < 200; index++) routes.prepare(HostPort.parse("h" + index + ".example.com", 25565));
        assertEquals(PlayerHostRoutes.MAX_CHECKS_PER_WINDOW, routes.snapshot().size(),
                "a flood of invented host names starts a fixed number of checks");
        routes.prepare(HostPort.parse("h0.example.com", 25565));
        assertEquals(PlayerHostRoutes.MAX_CHECKS_PER_WINDOW, routes.snapshot().size());
        assertEquals(0, outside.get());
    }
}

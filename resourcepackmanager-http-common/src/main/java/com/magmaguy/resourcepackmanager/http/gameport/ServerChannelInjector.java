package com.magmaguy.resourcepackmanager.http.gameport;

import io.netty.channel.Channel;
import io.netty.channel.ChannelHandler;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.ChannelPipeline;

/**
 * Puts a {@link GamePortSniffer} at the head of every connection a listening
 * channel accepts.
 *
 * <p>The listening channel's own pipeline receives each accepted connection as
 * a message before the platform's initializer runs. Adding the sniffer there
 * places it ahead of everything the platform and other plugins install
 * later.</p>
 */
public final class ServerChannelInjector {

    private static final String ACCEPTOR_NAME = "rspm-gameport-acceptor";

    private ServerChannelInjector() {
    }

    /**
     * @return true when the listener now hands connections to the service,
     * false when it already did or the listener is closed
     */
    public static boolean inject(Channel listener, GamePortPackService service) {
        if (!injectWithoutWaiting(listener, service)) return false;
        awaitAttached(listener);
        return true;
    }

    /** As {@link #inject}, for a caller holding a lock that the listener's own thread may need. */
    public static boolean injectWithoutWaiting(Channel listener, GamePortPackService service) {
        if (listener == null || service == null || !listener.isOpen()) return false;
        ChannelPipeline pipeline = listener.pipeline();
        if (pipeline.get(ACCEPTOR_NAME) != null) return false;
        try {
            pipeline.addFirst(ACCEPTOR_NAME, new Acceptor(service));
            return true;
        } catch (RuntimeException raced) {
            return false;
        }
    }

    /**
     * Netty passes a handler by until the listener's own thread has finished adding it. A connection
     * accepted in that moment would miss it, and on a server that is still starting that can be this
     * plugin's own check of the port.
     */
    private static void awaitAttached(Channel listener) {
        if (listener.eventLoop().inEventLoop()) return;
        try {
            listener.eventLoop().submit(() -> { }).awaitUninterruptibly(1_000L);
        } catch (java.util.concurrent.RejectedExecutionException closing) {
            // Nothing is accepted any more.
        }
    }

    /** Stops handing new connections of this listener to the service. */
    public static void eject(Channel listener) {
        if (listener == null) return;
        try {
            ChannelPipeline pipeline = listener.pipeline();
            if (pipeline.get(ACCEPTOR_NAME) != null) pipeline.remove(ACCEPTOR_NAME);
        } catch (RuntimeException alreadyGone) {
            // The listener closed first.
        }
    }

    /** Adds the sniffer to one accepted connection; for platforms that expose their initializer. */
    public static void addSniffer(Channel connection, GamePortPackService service) {
        try {
            if (connection.pipeline().get(GamePortSniffer.NAME) == null) {
                connection.pipeline().addFirst(GamePortSniffer.NAME, service.newSniffer());
            }
        } catch (RuntimeException failure) {
            // Never let pack hosting cost a player their connection.
        }
    }

    @ChannelHandler.Sharable
    private static final class Acceptor extends ChannelInboundHandlerAdapter {
        private final GamePortPackService service;

        private Acceptor(GamePortPackService service) {
            this.service = service;
        }

        @Override
        public void channelRead(ChannelHandlerContext ctx, Object msg) {
            if (msg instanceof Channel connection && !service.isClosed()) addSniffer(connection, service);
            ctx.fireChannelRead(msg);
        }
    }
}

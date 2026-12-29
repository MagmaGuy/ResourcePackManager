package com.magmaguy.resourcepackmanager.http.gameport;

import io.netty.channel.Channel;
import io.netty.channel.ChannelHandler;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.ChannelPipeline;

import java.util.function.Consumer;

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
    private static final String LINK_ACCEPTOR_NAME = "rspm-link-acceptor";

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
        return service != null && addAcceptor(listener, ACCEPTOR_NAME, connection -> {
            if (!service.isClosed()) addSniffer(connection, service);
        });
    }

    /** Lets {@code check} look at the connections this listener accepts from now on. */
    public static boolean inject(Channel listener, LinkCheck check) {
        if (!addAcceptor(listener, LINK_ACCEPTOR_NAME, check::accepted)) return false;
        awaitAttached(listener);
        return true;
    }

    private static boolean addAcceptor(Channel listener, String name, Consumer<Channel> accepted) {
        if (listener == null || !listener.isOpen()) return false;
        ChannelPipeline pipeline = listener.pipeline();
        if (pipeline.get(name) != null) return false;
        try {
            pipeline.addFirst(name, new Acceptor(accepted));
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
        removeAcceptor(listener, ACCEPTOR_NAME);
    }

    public static void ejectLinkCheck(Channel listener) {
        removeAcceptor(listener, LINK_ACCEPTOR_NAME);
    }

    private static void removeAcceptor(Channel listener, String name) {
        if (listener == null) return;
        try {
            ChannelPipeline pipeline = listener.pipeline();
            if (pipeline.get(name) != null) pipeline.remove(name);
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
        private final Consumer<Channel> accepted;

        private Acceptor(Consumer<Channel> accepted) {
            this.accepted = accepted;
        }

        @Override
        public void channelRead(ChannelHandlerContext ctx, Object msg) {
            try {
                if (msg instanceof Channel connection) accepted.accept(connection);
            } catch (RuntimeException failure) {
                // Never let this cost a player their connection.
            }
            ctx.fireChannelRead(msg);
        }
    }
}

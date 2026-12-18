package com.magmaguy.resourcepackmanager.velocity;

import com.magmaguy.resourcepackmanager.http.gameport.GamePortPackService;
import com.magmaguy.resourcepackmanager.http.gameport.ServerChannelInjector;
import com.velocitypowered.api.proxy.ProxyServer;
import io.netty.channel.Channel;
import io.netty.channel.ChannelInitializer;

import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;

/**
 * Attaches Java pack hosting to Velocity's player listener.
 *
 * <p>Velocity keeps the initializer of every accepted connection in a holder that it reads
 * when it binds. Wrapping that initializer during proxy initialization, before the bind, puts
 * the pack handler at the head of each connection. The API does not expose the holder, so it
 * is reached by type rather than by name; if this Velocity build is laid out differently the
 * hook reports why and nothing else changes.</p>
 */
final class VelocityListenerHook {

    private VelocityListenerHook() {
    }

    /**
     * Whether Velocity's listener uses the PROXY protocol ({@code haproxy-protocol} in
     * velocity.toml). The setting is not part of the API; its accessor is reached by name and read
     * each time, so {@code /velocity reload} counts. False when it cannot be read, in which case the
     * decoder on the listener's connections tells pack hosting the same thing.
     */
    static boolean proxyProtocol(ProxyServer proxy) {
        try {
            Object configuration = proxy.getConfiguration();
            Object enabled = configuration.getClass().getMethod("isProxyProtocol").invoke(configuration);
            return Boolean.TRUE.equals(enabled);
        } catch (ReflectiveOperationException | RuntimeException | LinkageError unreadable) {
            return false;
        }
    }

    /** @return null when attached, otherwise the reason it could not be */
    @SuppressWarnings("unchecked")
    static String attach(ProxyServer proxy, GamePortPackService service) {
        try {
            Object connectionManager = null;
            for (Field field : proxy.getClass().getDeclaredFields()) {
                if (field.getType().getSimpleName().equals("ConnectionManager")) {
                    field.setAccessible(true);
                    connectionManager = field.get(proxy);
                    break;
                }
            }
            if (connectionManager == null) return "this proxy build has no connection manager to attach to";
            Object holder = connectionManager.getClass().getMethod("getServerChannelInitializer")
                    .invoke(connectionManager);
            ChannelInitializer<Channel> original =
                    (ChannelInitializer<Channel>) holder.getClass().getMethod("get").invoke(holder);
            Method initChannel = ChannelInitializer.class.getDeclaredMethod("initChannel", Channel.class);
            initChannel.setAccessible(true);
            holder.getClass().getMethod("set", ChannelInitializer.class).invoke(holder,
                    new ChannelInitializer<Channel>() {
                        @Override
                        protected void initChannel(Channel channel) throws Exception {
                            try {
                                initChannel.invoke(original, channel);
                            } catch (InvocationTargetException failure) {
                                if (failure.getCause() instanceof Exception cause) throw cause;
                                throw failure;
                            }
                            ServerChannelInjector.addSniffer(channel, service);
                        }
                    });
            return null;
        } catch (ReflectiveOperationException | RuntimeException failure) {
            return "could not attach to the proxy's listener (" + failure.getClass().getSimpleName() + ")";
        }
    }
}

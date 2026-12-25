package com.magmaguy.resourcepackmanager.bungee;

import net.md_5.bungee.api.connection.ProxiedPlayer;
import net.md_5.bungee.api.connection.Server;
import net.md_5.bungee.api.event.PluginMessageEvent;
import net.md_5.bungee.event.EventBus;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.lang.reflect.Proxy;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** A modified client can send anything, and a server without a confirmed key would take one from it. */
class PlayerMessagesToServersTest {
    private final EventBus events = new EventBus();

    /** With java-pack-delivery off, the plugin does not register the listener for Java packs. */
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void aPlayersMessageOnThePluginsChannelReachesNoServer(boolean javaPackDelivery) {
        events.register(new BungeeNetworkKeyGrantListener(null, null, "key", () -> null, (server, from) -> { }));
        if (javaPackDelivery) events.register(new BungeeJavaDeliveryListener(null, null));
        ProxiedPlayer player = stub(ProxiedPlayer.class);
        Server server = stub(Server.class);
        assertEquals(true, dropped(new PluginMessageEvent(player, server, "rspm:network", "KEY_GRANT:theirs".getBytes())));
        assertEquals(false, dropped(new PluginMessageEvent(player, server, "minecraft:brand", "vanilla".getBytes())));
        assertEquals(false, dropped(new PluginMessageEvent(server, player, "rspm:network", new byte[0])), "from a server");
    }

    private boolean dropped(PluginMessageEvent event) {
        events.post(event);
        return event.isCancelled();
    }

    private static <T> T stub(Class<T> type) {
        return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type}, (self, method, arguments) ->
                method.getName().equals("toString") ? type.getSimpleName() : null));
    }
}

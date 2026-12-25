package com.magmaguy.resourcepackmanager.playermanager;

import com.magmaguy.resourcepackmanager.StandInServer;
import com.magmaguy.resourcepackmanager.autohost.AutoHost;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.player.PlayerLoginEvent;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.net.InetAddress;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;

class LoginHostListenerTest {

    @AfterEach
    void forget() throws Exception {
        remembered().clear();
    }

    @Test
    void onlyALoginThatIsLetInIsRemembered() throws Exception {
        LoginHostListener listener = new LoginHostListener();
        for (PlayerLoginEvent.Result refused : new PlayerLoginEvent.Result[]{PlayerLoginEvent.Result.KICK_BANNED,
                PlayerLoginEvent.Result.KICK_FULL, PlayerLoginEvent.Result.KICK_WHITELIST, PlayerLoginEvent.Result.KICK_OTHER}) {
            PlayerLoginEvent login = login();
            login.disallow(refused, "no");
            listener.onPlayerLogin(login);
        }
        assertEquals(0, remembered().size(), "nobody who was refused joins or leaves, so these would stay for good");
        listener.onPlayerLogin(login());
        assertEquals(1, remembered().size());
        // After every plugin that can refuse a login has had its say.
        assertEquals(EventPriority.MONITOR, LoginHostListener.class.getMethod("onPlayerLogin", PlayerLoginEvent.class)
                .getAnnotation(EventHandler.class).priority());
    }

    private static PlayerLoginEvent login() {
        Player player = StandInServer.stub(Player.class, Map.of("getUniqueId", UUID.randomUUID()));
        return new PlayerLoginEvent(player, "play.example.com:25565", InetAddress.getLoopbackAddress());
    }

    private static Map<?, ?> remembered() throws Exception {
        Field hosts = AutoHost.class.getDeclaredField("loginHosts");
        hosts.setAccessible(true);
        return (Map<?, ?>) hosts.get(null);
    }
}

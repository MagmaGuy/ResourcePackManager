package com.magmaguy.resourcepackmanager.commands;

import com.magmaguy.magmacore.command.CommandData;
import com.magmaguy.resourcepackmanager.StandInServer;
import com.magmaguy.resourcepackmanager.autohost.AutoHost;
import com.magmaguy.resourcepackmanager.config.DefaultConfig;
import com.magmaguy.resourcepackmanager.http.delivery.HostPort;
import com.magmaguy.resourcepackmanager.http.delivery.PlayerHostRoutes;
import com.magmaguy.resourcepackmanager.http.gameport.GamePortPackService;
import com.magmaguy.resourcepackmanager.mixer.Mix;
import com.magmaguy.resourcepackmanager.network.NetworkMode;
import io.netty.channel.Channel;
import org.bukkit.command.CommandSender;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.lang.reflect.Field;
import java.lang.reflect.Proxy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static com.magmaguy.resourcepackmanager.StandInServer.set;
import static org.junit.jupiter.api.Assertions.*;

/**
 * No address of a server at home works for everyone, and magmaguy.com may be out of reach. Players still get the
 * pack on the address they joined with, and that is what {@code /rspm status} has to say.
 */
class StatusOnAHomeNetworkTest {
    @TempDir
    Path folder;
    private StandInServer server;
    private Class<?> port;

    @BeforeEach
    void start() throws Exception {
        server = new StandInServer(folder.toFile());
        port = Class.forName("com.magmaguy.resourcepackmanager.autohost.GamePortHosting");
        set(NetworkMode.class, "cached", false);
        set(DefaultConfig.class, "autoHost", true);
        set(Mix.class, "finalResourcePack", Files.writeString(folder.resolve("pack.zip"), "the pack").toFile());
        set(Mix.class, "finalSHA1", "0123456789abcdef0123456789abcdef01234567");
        set(port, "service", new GamePortPackService(null));
        connections().add((Channel) Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[]{Channel.class},
                (proxy, method, arguments) -> method.getReturnType() == boolean.class ? false : null));
    }

    @AfterEach
    void stop() throws Exception {
        connections().clear();
        set(port, "service", null);
        set(AutoHost.class, "playerHostRoutes", null);
        set(Mix.class, "finalResourcePack", null);
        set(Mix.class, "finalSHA1", null);
        set(DefaultConfig.class, "autoHost", false);
        set(DefaultConfig.class, "remoteHosting", true);
        set(NetworkMode.class, "cached", null);
        server.close();
    }

    @Test
    void theAddressPlayersJoinedWithIsNamedAsTheRoute() throws Exception {
        for (boolean remoteHosting : new boolean[]{true, false}) {
            set(DefaultConfig.class, "remoteHosting", remoteHosting);
            joined("192.168.1.50");
            String status = status();
            assertTrue(status.contains("Active delivery: SAME PORT"), status);
            assertTrue(status.contains("Route same port, player's address: confirmed for 192.168.1.50:25565"), status);
            assertFalse(status.contains("No route") || status.contains("not yet ready") || status.contains("Check the listener"), status);
        }
    }

    @Test
    void beforeAnybodyJoinedItSaysWhatWillHappen() throws Exception {
        for (boolean remoteHosting : new boolean[]{true, false}) {
            set(DefaultConfig.class, "remoteHosting", remoteHosting);
            set(AutoHost.class, "playerHostRoutes", null);
            String status = status();
            assertTrue(status.contains("the address they join with"), status);
            assertFalse(status.contains("No route is delivering"), status);
        }
    }

    private void joined(String host) throws Exception {
        HostPort address = HostPort.parse(host, 25565);
        PlayerHostRoutes routes = new PlayerHostRoutes(null, Runnable::run, null, null, List::of);
        Field entries = PlayerHostRoutes.class.getDeclaredField("entries");
        entries.setAccessible(true);
        @SuppressWarnings("unchecked") Map<String, PlayerHostRoutes.Entry> known = (Map<String, PlayerHostRoutes.Entry>) entries.get(routes);
        known.put(address.authority(), new PlayerHostRoutes.Entry(address, PlayerHostRoutes.Trust.TRUSTED, "", System.currentTimeMillis()));
        assertNotNull(routes.trustedBase(address));
        set(AutoHost.class, "playerHostRoutes", routes);
    }

    @SuppressWarnings("unchecked")
    private List<Channel> connections() throws Exception {
        Field injected = port.getDeclaredField("injected");
        injected.setAccessible(true);
        return (List<Channel>) injected.get(null);
    }

    private static String status() {
        List<String> lines = new ArrayList<>();
        CommandSender sender = (CommandSender) Proxy.newProxyInstance(StatusOnAHomeNetworkTest.class.getClassLoader(),
                new Class<?>[]{CommandSender.class}, (proxy, method, arguments) -> {
                    if (method.getName().equals("sendMessage") && arguments[0] instanceof String line)
                        lines.add(line.replaceAll("[&\u00a7][0-9a-fk-or]", ""));
                    return method.getReturnType() == boolean.class ? false : null;
                });
        new StatusCommand().execute(new CommandData(sender, new String[]{"status"}, null));
        return String.join("\n", lines);
    }
}

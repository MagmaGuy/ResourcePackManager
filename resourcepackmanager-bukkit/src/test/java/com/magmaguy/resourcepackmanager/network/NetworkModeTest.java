package com.magmaguy.resourcepackmanager.network;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** Where each server version keeps the switch that says it is behind a proxy. */
class NetworkModeTest {
    @TempDir
    Path server;

    @Test
    void theSwitchIsFoundOnEveryServerVersion() throws Exception {
        assertEquals(false, NetworkMode.isForwardingConfigured(server.toFile()));
        // Paper up to 26.3 has the player handling here and the switch itself in spigot.yml.
        write("config/paper-global.yml", "proxies:\n  bungee-cord:\n    online-mode: true\n  velocity:\n    enabled: false\n");
        write("spigot.yml", "settings:\n  bungeecord: false\n");
        assertEquals(false, NetworkMode.isForwardingConfigured(server.toFile()));
        write("spigot.yml", "settings:\n  bungeecord: true\n");
        assertEquals(true, NetworkMode.isForwardingConfigured(server.toFile()));
        // Paper 26.4 has no spigot.yml.
        Files.delete(server.resolve("spigot.yml"));
        write("config/paper-global.yml", "proxies:\n  bungee-cord:\n    enabled: true\n    online-mode: true\n  velocity:\n    enabled: false\n");
        assertEquals(true, NetworkMode.isForwardingConfigured(server.toFile()));
        write("config/paper-global.yml", "proxies:\n  bungee-cord:\n    enabled: false\n  velocity:\n    enabled: true\n");
        assertEquals(true, NetworkMode.isForwardingConfigured(server.toFile()));
    }

    private void write(String name, String content) throws Exception {
        Files.createDirectories(server.resolve(name).getParent());
        Files.writeString(server.resolve(name), content);
    }
}

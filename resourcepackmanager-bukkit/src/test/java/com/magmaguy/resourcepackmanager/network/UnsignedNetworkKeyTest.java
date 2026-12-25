package com.magmaguy.resourcepackmanager.network;

import com.magmaguy.resourcepackmanager.StandInServer;
import com.magmaguy.resourcepackmanager.config.DataConfig;
import org.bukkit.configuration.file.YamlConfiguration;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.lang.reflect.Constructor;
import java.nio.file.Path;

import static com.magmaguy.resourcepackmanager.StandInServer.set;
import static org.junit.jupiter.api.Assertions.*;

/**
 * BungeeCord cannot sign the network key, and without this plugin it also passes on what a player's client sends
 * on the channel. A key that came like that must not keep the proxy's own key out for good.
 */
class UnsignedNetworkKeyTest {
    @TempDir
    Path folder;
    private StandInServer server;
    private File data;
    private NetworkKeyProvisioning listener;

    @BeforeEach
    void start() throws Exception {
        server = new StandInServer(folder.toFile());
        data = folder.resolve("data.yml").toFile();
        StandInServer.dataFile(data);
        set(NetworkMode.class, "cached", true);
        set(NetworkMode.class, "cachedNetworkKey", null);
        set(NetworkMode.class, "resolvedOnce", true);
        Constructor<NetworkKeyProvisioning> constructor = NetworkKeyProvisioning.class.getDeclaredConstructor();
        constructor.setAccessible(true);
        listener = constructor.newInstance();
    }

    @AfterEach
    void stop() throws Exception {
        set(NetworkMode.class, "cached", null);
        set(NetworkMode.class, "cachedNetworkKey", null);
        set(NetworkMode.class, "resolvedOnce", false);
        set(NetworkMode.class, "acceptedNanos", null);
        set(DataConfig.class, "instance", null);
        server.close();
    }

    @Test
    void theProxysKeyReplacesOneThatAPlayerSent() throws Exception {
        granted("chosen-by-a-player");
        time();
        granted("the-real-proxy");
        assertEquals("the-real-proxy", NetworkMode.getNetworkKey());
        assertEquals("the-real-proxy", saved().getString("networkKey"));
        assertTrue(server.warnings.stream().anyMatch(line -> line.contains("another network key")), server.warnings::toString);

        // Also after a restart, as long as no proxy has used it.
        StandInServer.dataFile(data);
        time();
        granted("a-later-one");
        assertEquals("a-later-one", NetworkMode.getNetworkKey());
    }

    @Test
    void aKeyThatAProxyHasUsedStays() throws Exception {
        granted("the-real-proxy");
        NetworkMode.confirmKey();
        assertFalse(saved().contains("networkKeyUnconfirmed"));
        time();
        granted("another-one");
        assertEquals("the-real-proxy", NetworkMode.getNetworkKey());
        assertTrue(server.warnings.stream().anyMatch(line -> line.contains("Keeping the existing key")), server.warnings::toString);
    }

    /** What was saved by the versions so far says nothing about its origin and goes on as it was. */
    @Test
    void theKeyOfAnEarlierVersionStays() throws Exception {
        set(NetworkMode.class, "cachedNetworkKey", "from-an-earlier-version");
        granted("another-one");
        assertEquals("from-an-earlier-version", NetworkMode.getNetworkKey());
    }

    @Test
    void aSignedKeyNeedsNoConfirmationAndConfirmsTheSameUnsignedOne() throws Exception {
        assertTrue(NetworkMode.acceptProvisionedKey("signed", true));
        assertFalse(NetworkMode.isKeyUnconfirmed());

        set(NetworkMode.class, "cachedNetworkKey", null);
        granted("first-unsigned");
        assertTrue(NetworkMode.isKeyUnconfirmed());
        assertTrue(NetworkMode.acceptProvisionedKey("first-unsigned", true));
        assertFalse(NetworkMode.isKeyUnconfirmed());
    }

    @Test
    void aClientThatSendsOneKeyAfterAnotherIsSlowedDown() throws Exception {
        for (int i = 0; i < 50; i++) granted("key-" + i);
        assertEquals("key-0", NetworkMode.getNetworkKey());
        assertTrue(server.warnings.stream().noneMatch(line -> line.contains("network key")), server.warnings::toString);
    }

    private void granted(String key) {
        listener.onPluginMessageReceived(NetworkKeyProvisioning.CHANNEL, null, ("KEY_GRANT:" + key).getBytes());
    }

    /** The pause after a new key is over. */
    private static void time() throws Exception {
        set(NetworkMode.class, "acceptedNanos", System.nanoTime() - java.util.concurrent.TimeUnit.MINUTES.toNanos(1));
    }

    private YamlConfiguration saved() {
        return YamlConfiguration.loadConfiguration(data);
    }
}

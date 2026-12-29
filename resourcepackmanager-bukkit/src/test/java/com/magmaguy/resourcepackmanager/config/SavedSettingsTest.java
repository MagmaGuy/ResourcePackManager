package com.magmaguy.resourcepackmanager.config;

import com.magmaguy.resourcepackmanager.StandInServer;
import com.magmaguy.resourcepackmanager.commands.ReloadCommand;
import org.bukkit.command.CommandSender;
import org.bukkit.configuration.file.YamlConfiguration;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.lang.reflect.Proxy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/** What an admin wrote into the settings has to survive the plugin's own writes, and a typo must not stop delivery. */
class SavedSettingsTest {
    @TempDir
    Path folder;
    private StandInServer server;

    @BeforeEach
    void start() throws Exception {
        server = new StandInServer(folder.toFile());
        StandInServer.disabled = 0;
    }

    @AfterEach
    void stop() throws Exception {
        server.close();
    }

    @Test
    void anEditMadeWhileTheServerRunsSurvivesTheVerboseCommand() throws Exception {
        Path file = folder.resolve("config.yml");
        loaded(DefaultConfig.class, file, "remoteHosting: true\nverboseLogging: false\n");
        Files.writeString(file, "remoteHosting: false\nverboseLogging: false\n");

        assertTrue(DefaultConfig.setVerboseLogging(true));
        YamlConfiguration saved = YamlConfiguration.loadConfiguration(file.toFile());
        assertTrue(saved.getBoolean("verboseLogging"));
        assertTrue(DefaultConfig.isVerboseLogging());
        StandInServer.set(DefaultConfig.class, "verboseLogging", false);
        assumeMagmaCoreKeepsEdits();
        assertFalse(saved.getBoolean("remoteHosting"), "the admin turned this off");
    }

    /** On Linux a new file is readable for every account of the machine. */
    @Test
    void theFileIsClosedToOthersBeforeItHoldsASecret() throws Exception {
        org.junit.jupiter.api.Assumptions.assumeTrue(Files.getFileStore(folder).supportsFileAttributeView("posix"));
        for (String secret : List.of("networkKey", "uploadSecret")) {
            Path file = Files.createFile(folder.resolve(secret + ".yml"));
            loaded(DataConfig.class, file, "");
            if (secret.equals("networkKey")) DataConfig.setNetworkKey(java.util.UUID.randomUUID().toString());
            else DataConfig.getUploadSecret();
            assertTrue(YamlConfiguration.loadConfiguration(file.toFile()).contains(secret));
            var permissions = Files.getPosixFilePermissions(file);
            assertFalse(permissions.contains(java.nio.file.attribute.PosixFilePermission.OTHERS_READ), permissions::toString);
        }
    }

    @Test
    void anUnchangedSessionDoesNotRewriteTheFileThatHoldsTheNetworkKey() throws Exception {
        Path file = folder.resolve("data.yml");
        String id = "123e4567-e89b-42d3-a456-426614174000";
        loaded(DataConfig.class, file, "uuid: " + id + "\nnetworkKey: secret\n");
        Files.setLastModifiedTime(file, java.nio.file.attribute.FileTime.fromMillis(1_000_000L));
        DataConfig.setRspUUID(id);
        assertEquals(1_000_000L, Files.getLastModifiedTime(file).toMillis());

        // Another key added by hand meanwhile stays as well.
        Files.writeString(file, "uuid: " + id + "\nnetworkKey: replaced\n");
        DataConfig.setRspUUID("123e4567-e89b-42d3-a456-426614174001");
        YamlConfiguration saved = YamlConfiguration.loadConfiguration(file.toFile());
        assertEquals("123e4567-e89b-42d3-a456-426614174001", saved.getString("uuid"));
        assumeMagmaCoreKeepsEdits();
        assertEquals("replaced", saved.getString("networkKey"));
    }

    @Test
    void theUploadSecretIsMadeOnceAndKept() throws Exception {
        Path file = folder.resolve("data.yml");
        loaded(DataConfig.class, file, "uuid: 123e4567-e89b-42d3-a456-426614174000\nnetworkKey: key\n");
        String secret = DataConfig.getUploadSecret();
        assertTrue(secret.matches("[0-9a-f]{64}"), secret);
        assertEquals(secret, DataConfig.getUploadSecret());
        YamlConfiguration saved = YamlConfiguration.loadConfiguration(file.toFile());
        assertEquals(secret, saved.getString("uploadSecret"));
        assertEquals("key", saved.getString("networkKey"));

        // After a restart it is the same one, and one that the host would refuse is replaced.
        loaded(DataConfig.class, file, Files.readString(file));
        assertEquals(secret, DataConfig.getUploadSecret());
        loaded(DataConfig.class, file, "uploadSecret: 'x y'\n");
        assertNotEquals(secret, DataConfig.getUploadSecret());
    }

    @Test
    void aReloadWithATypoInTheSettingsChangesNothingAndSaysWhere() throws Exception {
        Files.writeString(folder.resolve("config.yml"), "autoHost: true\n  remoteHosting: [false\n");
        List<String> answers = new ArrayList<>();
        CommandSender sender = (CommandSender) Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[]{CommandSender.class},
                (proxy, method, arguments) -> {
                    if (method.getName().equals("sendMessage") && arguments[0] instanceof String line) answers.add(line);
                    return method.getReturnType() == boolean.class ? false : null;
                });
        ReloadCommand.reloadPlugin(sender);
        assertEquals(0, StandInServer.disabled, "hosting, listeners and commands stay as they are");
        assertTrue(answers.stream().anyMatch(line -> line.contains("config.yml") && line.contains("line 2")), answers::toString);
    }

    /** MagmaCore keeps edits made on disk since its commit 9459407; before, it wrote the whole file as it was loaded. */
    private static void assumeMagmaCoreKeepsEdits() {
        org.junit.jupiter.api.Assumptions.assumeTrue(java.util.Arrays.stream(
                com.magmaguy.magmacore.config.ConfigurationEngine.class.getDeclaredMethods())
                .anyMatch(method -> method.getName().equals("saveValue")), "this MagmaCore does not keep them yet");
    }

    /** Gives {@code type} an instance that read {@code content} from {@code file}, without a server. */
    private static void loaded(Class<?> type, Path file, String content) throws Exception {
        Files.writeString(file, content);
        var unsafe = Class.forName("sun.misc.Unsafe").getDeclaredField("theUnsafe");
        unsafe.setAccessible(true);
        Object instance = ((sun.misc.Unsafe) unsafe.get(null)).allocateInstance(type);
        for (var entry : java.util.Map.of("file", file.toFile(), "fileConfiguration", YamlConfiguration.loadConfiguration(file.toFile())).entrySet()) {
            var field = com.magmaguy.magmacore.config.ConfigurationFile.class.getDeclaredField(entry.getKey());
            field.setAccessible(true);
            field.set(instance, entry.getValue());
        }
        StandInServer.set(type, "instance", instance);
    }
}

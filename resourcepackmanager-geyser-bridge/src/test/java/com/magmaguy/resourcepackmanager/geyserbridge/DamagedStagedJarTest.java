package com.magmaguy.resourcepackmanager.geyserbridge;

import com.magmaguy.resourcepackmanager.bridge.UniversalPluginJarInspector;
import com.magmaguy.resourcepackmanager.bridge.UniversalPluginJarInstaller;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

/** An upload by hand to Geyser's update folder that broke off. */
class DamagedStagedJarTest {
    @TempDir
    Path root;

    @Test
    void aDamagedUpdateIsReplacedByAGoodOne() throws Exception {
        Path extensions = root.resolve("extensions");
        UniversalPluginJarInstaller.install(jar("1.0.0"), extensions);
        Path staged = damage(extensions);
        assertEquals(UniversalPluginJarInstaller.State.STAGED_FOR_GEYSER_RESTART,
                UniversalPluginJarInstaller.install(jar("1.1.0"), extensions).state());
        assertEquals("1.1.0", UniversalPluginJarInspector.inspect(staged).version());
    }

    @Test
    void aDamagedUpdateIsRemovedWhenTheInstalledVersionIsCurrent() throws Exception {
        Path extensions = root.resolve("extensions");
        Path current = jar("1.0.0");
        UniversalPluginJarInstaller.install(current, extensions);
        Path staged = damage(extensions);
        assertEquals(UniversalPluginJarInstaller.State.CURRENT, UniversalPluginJarInstaller.install(current, extensions).state());
        assertFalse(Files.exists(staged));
    }

    private static Path damage(Path extensions) throws Exception {
        Files.createDirectories(extensions.resolve("update"));
        return Files.writeString(extensions.resolve("update/ResourcePackManager.jar"), "half an upload");
    }

    private Path jar(String version) throws Exception {
        Path jar = root.resolve(version + ".jar");
        try (ZipOutputStream out = new ZipOutputStream(Files.newOutputStream(jar))) {
            for (String name : new String[]{"plugin.yml", "bungee.yml", "extension.yml"}) put(out, name, "version: " + version + "\n");
            put(out, "velocity-plugin.json", "{\"version\":\"" + version + "\"}");
            for (String name : UniversalPluginJarInspector.ENTRYPOINT_ENTRIES) put(out, name, version);
        }
        return jar;
    }

    private static void put(ZipOutputStream out, String name, String text) throws Exception {
        out.putNextEntry(new ZipEntry(name));
        out.write(text.getBytes());
        out.closeEntry();
    }
}

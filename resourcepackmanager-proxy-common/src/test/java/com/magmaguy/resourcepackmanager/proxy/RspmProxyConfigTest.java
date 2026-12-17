package com.magmaguy.resourcepackmanager.proxy;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

class RspmProxyConfigTest {
    private static String shipped() throws IOException {
        try (var input = RspmProxyConfigTest.class.getResourceAsStream("/proxy-2.4.16.yml")) {
            assertNotNull(input);
            return new String(input.readAllBytes(), StandardCharsets.UTF_8).replace("\r\n", "\n");
        }
    }

    @Test
    void upgradesOnlyOnceAndPreservesOriginalBytesAndKey(@TempDir Path plugins) throws IOException {
        Path data = Files.createDirectory(plugins.resolve("resourcepackmanager"));
        Path key = Files.writeString(data.resolve("network-key"), "keep this identity");
        String old = shipped().replace("\n", "\r\n");
        Path file = Files.writeString(data.resolve("config.yml"), old);
        assertTrue(RspmProxyConfig.loadOrCreate(data).javaPackDelivery());
        String updated = Files.readString(file);
        assertTrue(updated.contains("java-pack-delivery: true"));
        assertTrue(RspmProxyConfig.loadOrCreate(data).javaPackDelivery());
        assertEquals(updated, Files.readString(file));
        assertEquals("keep this identity", Files.readString(key));
        try (var files = Files.walk(plugins.resolve("MagmaCore/outdated files/resourcepackmanager"))) {
            var archives = files.filter(Files::isRegularFile).toList();
            assertEquals(1, archives.size());
            assertEquals(old, Files.readString(archives.get(0)));
        }
    }

    @Test
    void leavesCustomizedConfigInPlaceAndUsesMissingKeyDefault(@TempDir Path plugins) throws IOException {
        Path data = Files.createDirectory(plugins.resolve("ResourcePackManager"));
        String edited = shipped().replace("offset-v2: 1", "offset-v2: 7");
        Path file = Files.writeString(data.resolve("config.yml"), edited);
        var config = RspmProxyConfig.loadOrCreate(data);
        assertEquals(7, config.networkHttpOffset());
        assertTrue(config.javaPackDelivery());
        assertEquals(edited, Files.readString(file));
        Files.writeString(file, edited + "java-pack-delivery: false\n");
        assertFalse(RspmProxyConfig.loadOrCreate(data).javaPackDelivery());
        assertFalse(Files.exists(plugins.resolve("MagmaCore")));
    }
}

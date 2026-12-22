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
    void defaultRemoteServicesAndIndependentOptOuts(@TempDir Path data) throws IOException {
        var defaults = RspmProxyConfig.loadOrCreate(data);
        assertEquals(RspmProxyConfig.defaults(1), defaults);
        Path file = data.resolve("config.yml");
        String shipped = Files.readString(file);
        for (String key : java.util.List.of("remote-hosting", "endpoint-registry", "outside-checks")) {
            assertTrue(shipped.contains(key + ": true"));
            Files.writeString(file, key + ": false\n");
            var config = RspmProxyConfig.loadOrCreate(data);
            assertTrue(config.javaPackDelivery());
            assertEquals(!key.equals("remote-hosting"), config.remoteHosting());
            assertEquals(!key.equals("endpoint-registry"), config.endpointRegistry());
            assertEquals(!key.equals("outside-checks"), config.outsideChecks());
        }
    }

    @Test
    void publicAddressOnlyAcceptsAHostAndPortWhenOutsideChecksAreOff(@TempDir Path data) throws IOException {
        Path file = data.resolve("config.yml");
        Files.writeString(file, "java-pack-address: 'unused.example.org:25565'\n");
        assertNull(RspmProxyConfig.loadOrCreate(data).javaPackAddress());
        String prefix = "outside-checks: false\njava-pack-address: ";
        Files.writeString(file, prefix + "'[2001:db8::1]:25565'\n");
        assertEquals("http://[2001:db8::1]:25565", RspmProxyConfig.loadOrCreate(data).javaPackAddress().httpBase());
        for (String invalid : java.util.List.of("host", "host:0", "host:65536", "user@host:80",
                "host:80/path", "host:80?x", "host:80#x", "https://host:80", "host name:80")) {
            Files.writeString(file, prefix + "'" + invalid + "'\n");
            assertThrows(IOException.class, () -> RspmProxyConfig.loadOrCreate(data), invalid);
        }
        Files.writeString(file, "remote-hosting: typo\n");
        assertThrows(IOException.class, () -> RspmProxyConfig.loadOrCreate(data));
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

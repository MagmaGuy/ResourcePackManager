package com.magmaguy.resourcepackmanager.http;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.logging.Logger;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Every player knows the id of the hosted pack from its link, so each request about it also carries the
 * server's secret. The bodies are recorded by a stand-in on this machine.
 */
class UploadSecretTest {
    private static final String ID = "123e4567-e89b-42d3-a456-426614174000";
    private static final String SECRET = "0123456789abcdef".repeat(4);

    @TempDir
    Path folder;

    @Test
    void everyRequestAboutThePackCarriesTheSecret() throws Exception {
        Map<String, String> bodies = requests(SECRET);
        assertEquals(java.util.Set.of("initialize", "sha1", "upload", "still_alive", "data_compliance"), bodies.keySet());
        bodies.forEach((path, body) -> {
            assertTrue(body.contains("name=\"uuid\"") && body.contains(ID), path);
            assertTrue(body.contains("name=\"secret\"") && body.contains(SECRET), path);
        });
    }

    @Test
    void aClientWithoutASecretSendsNone() throws Exception {
        requests(null).forEach((path, body) -> assertFalse(body.contains("secret"), path));
    }

    private Map<String, String> requests(String secret) throws Exception {
        ByteArrayOutputStream archive = new ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(archive)) {
            zip.putNextEntry(new ZipEntry("a.txt"));
        }
        Map<String, String> bodies = new ConcurrentHashMap<>();
        HttpServer host = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        host.createContext("/rsp/", exchange -> {
            String path = exchange.getRequestURI().getPath().substring("/rsp/".length());
            bodies.put(path, new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.ISO_8859_1));
            byte[] answer = path.equals("data_compliance") ? archive.toByteArray()
                    : ("{\"success\":true,\"uploadNeeded\":true,\"uuid\":\"" + ID + "\"}").getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, answer.length);
            exchange.getResponseBody().write(answer);
            exchange.close();
        });
        host.start();
        URI base = URI.create("http://127.0.0.1:" + host.getAddress().getPort() + "/rsp/");
        try (AutoCloseable ignored = MagmaguyRspClient.useLoopbackBaseUrlForTests(base);
             MagmaguyRspClient client = new MagmaguyRspClient(Logger.getLogger("secret-test"), 10, 10, secret)) {
            Path pack = Files.writeString(folder.resolve("pack.zip"), "pack");
            assertEquals(ID, client.initialize(ID).orElseThrow());
            assertFalse(client.sha1Check(ID, "0".repeat(40)).matched());
            assertTrue(client.upload(ID, pack.toFile(), "0".repeat(40)).success());
            assertTrue(client.stillAlive(ID));
            client.downloadDataCompliance(ID, folder.resolve("data.zip").toFile());
        } finally {
            host.stop(0);
        }
        return bodies;
    }
}

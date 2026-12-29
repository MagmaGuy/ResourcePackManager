package com.magmaguy.resourcepackmanager.autohost;

import com.magmaguy.resourcepackmanager.StandInServer;
import com.magmaguy.resourcepackmanager.config.DataConfig;
import com.magmaguy.resourcepackmanager.http.MagmaguyRspClient;
import com.magmaguy.resourcepackmanager.network.NetworkMode;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.lang.reflect.Method;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static com.magmaguy.resourcepackmanager.StandInServer.set;
import static org.junit.jupiter.api.Assertions.*;

/** /rspm data_compliance_request saves everything magmaguy.com holds, not only the Java pack. */
class DataComplianceRequestTest {
    @TempDir
    Path temp;
    private final Map<String, byte[]> answers = new ConcurrentHashMap<>();
    private StandInServer server;
    private HttpServer hoster;
    private AutoCloseable hosterOverride;

    @BeforeEach
    void start() throws Exception {
        server = new StandInServer(temp.toFile());
        hoster = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        hoster.createContext("/", exchange -> {
            try (exchange) {
                exchange.getRequestBody().readAllBytes();
                byte[] answer = answers.get(exchange.getRequestURI().getPath());
                exchange.sendResponseHeaders(answer == null ? 404 : 200, answer == null ? -1 : answer.length);
                if (answer != null) exchange.getResponseBody().write(answer);
            }
        });
        hoster.start();
        Method override = MagmaguyRspClient.class.getDeclaredMethod("useLoopbackBaseUrlForTests", URI.class);
        override.setAccessible(true);
        hosterOverride = (AutoCloseable) override.invoke(null,
                URI.create("http://127.0.0.1:" + hoster.getAddress().getPort() + "/"));
        set(AutoHost.class, "rspUUID", "11111111-2222-4333-8444-555555555555");
        StandInServer.dataFile(temp.resolve("data.yml").toFile());
        set(NetworkMode.class, "cached", true);
        set(NetworkMode.class, "cachedNetworkKey", "test-network-key");
    }

    @AfterEach
    void stop() throws Exception {
        set(AutoHost.class, "rspUUID", null);
        set(DataConfig.class, "instance", null);
        set(NetworkMode.class, "cached", null);
        set(NetworkMode.class, "cachedNetworkKey", null);
        hosterOverride.close();
        hoster.stop(0);
        server.close();
    }

    @Test
    void thePortTheAddressAndTheBedrockFilesAreSavedToo() throws Exception {
        answers.put("/data_compliance", zip("session.txt"));
        answers.put("/bedrock/endpoint/list", json("""
                {"success":true,"endpoints":[{"backendId":"lobby-id","publicHost":null,"sourceIp":"203.0.113.7",
                "mcPort":25565,"httpPort":25999,"lastAnnouncedAt":"2026-12-23T12:00:00.000Z"}]}"""));
        answers.put("/bedrock/list", json("""
                {"success":true,"entries":[{"backendId":"lobby-id","kind":"zip","sha1":"abc","sizeBytes":12,
                "lastUploadedAt":"2026-12-23T12:00:00.000Z"}]}"""));

        assertEquals(List.of("Java pack data: data.zip",
                "Bedrock files, ports and addresses of this network: 2 entries in network.txt"), AutoHost.dataComplianceRequest());
        assertTrue(Files.isRegularFile(temp.resolve("data_compliance/data.zip")));
        String network = Files.readString(temp.resolve("data_compliance/network.txt"));
        for (String stored : List.of("203.0.113.7", "25565", "25999", "zip", "12 bytes")) {
            assertTrue(network.contains(stored), network);
        }
        assertFalse(network.contains("test-network-key"));
    }

    @Test
    void nothingStoredIsSaidAsSuch() throws Exception {
        answers.put("/data_compliance", zip());
        answers.put("/bedrock/endpoint/list", json("{\"success\":true,\"endpoints\":[]}"));
        answers.put("/bedrock/list", json("{\"success\":true,\"entries\":[]}"));
        assertEquals(List.of("Java pack data: none stored",
                "Bedrock files, ports and addresses of this network: none stored"), AutoHost.dataComplianceRequest());
        assertFalse(Files.exists(temp.resolve("data_compliance/data.zip")));
    }

    private static byte[] json(String text) {
        return text.getBytes(StandardCharsets.UTF_8);
    }

    private static byte[] zip(String... names) throws Exception {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(bytes)) {
            for (String name : names) zip.putNextEntry(new ZipEntry(name));
        }
        return bytes.toByteArray();
    }
}

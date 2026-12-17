package com.magmaguy.resourcepackmanager.http;

import com.magmaguy.resourcepackmanager.http.delivery.RouteVerifier;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;

class PackHttpServerObserverTest {

    @Test
    void reportsVerificationValuesAndFinishedDownloads(@TempDir Path tempDir) throws Exception {
        byte[] pack = new byte[200_000];
        new java.util.Random(7).nextBytes(pack);
        Path file = tempDir.resolve("pack.zip");
        Files.write(file, pack);
        List<String> nonces = new java.util.concurrent.CopyOnWriteArrayList<>();
        List<String> transfers = new java.util.concurrent.CopyOnWriteArrayList<>();
        try (PackHttpServer server = PackHttpServer.start(file.toFile(), 0, "/rspm.zip");
             HttpClient client = HttpClient.newHttpClient()) {
            server.setRequestObserver(new PackHttpServer.RequestObserver() {
                @Override
                public void onVerification(String nonce) {
                    nonces.add(nonce);
                }

                @Override
                public void onTransfer(String routePath, long bytesSent, long size, boolean complete,
                                       boolean minecraftClient, String minecraftUuid) {
                    transfers.add(routePath + " " + bytesSent + "/" + size + " " + complete + " " + minecraftClient);
                }
            });
            String url = RouteVerifier.withQueryNonce(server.urlOn("127.0.0.1"), "abcdefghij0123456789");
            HttpResponse<Void> head = client.send(HttpRequest.newBuilder(URI.create(url))
                    .method("HEAD", HttpRequest.BodyPublishers.noBody()).build(), HttpResponse.BodyHandlers.discarding());
            assertEquals(200, head.statusCode(), "a query string must not change which file is served");
            assertEquals(List.of("abcdefghij0123456789"), nonces);
            assertEquals(List.of(), transfers, "a HEAD transfers nothing");

            HttpResponse<byte[]> get = client.send(HttpRequest.newBuilder(URI.create(server.urlOn("127.0.0.1")))
                    .header("User-Agent", "Minecraft Java/1.21.11").GET().build(), HttpResponse.BodyHandlers.ofByteArray());
            assertArrayEquals(pack, get.body());
            // The server records the download after its last write, a moment after the client has it.
            long deadline = System.currentTimeMillis() + 5000;
            while (transfers.isEmpty() && System.currentTimeMillis() < deadline) Thread.sleep(10);
            assertEquals(List.of("/rspm.zip 200000/200000 true true"), transfers);
        }
    }
}

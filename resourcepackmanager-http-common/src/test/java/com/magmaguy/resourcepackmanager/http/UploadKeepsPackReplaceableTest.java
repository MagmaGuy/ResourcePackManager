package com.magmaguy.resourcepackmanager.http;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Arrays;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * An upload can take minutes. On Windows a file that is open the ordinary way cannot be replaced, so every
 * merge failed for as long as the previous pack was on its way.
 */
class UploadKeepsPackReplaceableTest {
    @TempDir
    Path folder;

    @Test
    void theNextMergeCanPublishWhileThePackIsUploaded() throws Exception {
        byte[] first = new byte[24 << 20];
        Arrays.fill(first, (byte) 1);
        byte[] second = "the next merge".getBytes(StandardCharsets.UTF_8);
        Path pack = Files.write(folder.resolve("pack.zip"), first);

        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch replaced = new CountDownLatch(1);
        CompletableFuture<byte[]> received = new CompletableFuture<>();
        HttpServer host = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        host.createContext("/rsp/upload", exchange -> {
            started.countDown();
            try {
                replaced.await(20, TimeUnit.SECONDS);
                received.complete(exchange.getRequestBody().readAllBytes());
            } catch (InterruptedException | IOException failure) {
                received.completeExceptionally(failure);
            }
            exchange.sendResponseHeaders(200, -1);
            exchange.close();
        });
        host.start();
        URI base = URI.create("http://127.0.0.1:" + host.getAddress().getPort() + "/rsp/");
        try (AutoCloseable ignored = MagmaguyRspClient.useLoopbackBaseUrlForTests(base);
             MagmaguyRspClient client = new MagmaguyRspClient(Logger.getLogger("upload-test"), 30, 30)) {
            CompletableFuture<Boolean> upload = CompletableFuture.supplyAsync(() -> {
                try {
                    return client.upload("123e4567-e89b-42d3-a456-426614174000", pack.toFile()).success();
                } catch (IOException failure) {
                    throw new java.io.UncheckedIOException(failure);
                }
            });
            assertTrue(started.await(20, TimeUnit.SECONDS));
            try {
                // As ZipUtil.publishAtomically does.
                Path next = Files.write(folder.resolve("pack.zip.tmp"), second);
                try {
                    Files.move(next, pack, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
                } catch (IOException notAtomic) {
                    Files.move(next, pack, StandardCopyOption.REPLACE_EXISTING);
                }
            } finally {
                replaced.countDown();
            }
            assertTrue(upload.get(30, TimeUnit.SECONDS));
        } finally {
            host.stop(0);
        }
        assertArrayEquals(second, Files.readAllBytes(pack));
        byte[] body = received.get(1, TimeUnit.SECONDS);
        int at = new String(body, 0, 4096, StandardCharsets.ISO_8859_1).indexOf('\u0001');
        assertArrayEquals(first, Arrays.copyOfRange(body, at, at + first.length), "the upload keeps the pack it began with");
    }
}

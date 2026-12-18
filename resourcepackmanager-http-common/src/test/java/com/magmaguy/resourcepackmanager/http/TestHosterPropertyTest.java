package com.magmaguy.resourcepackmanager.http;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.logging.Handler;
import java.util.logging.LogRecord;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The JVM property that points a test network's magmaguy.com requests at a stand-in on the same
 * machine: what it accepts, that it is read once when the client class loads, and that it warns.
 */
class TestHosterPropertyTest {

    @Test
    void unsetOrBlankKeepsMagmaguyComWithoutAWarning() {
        for (String value : new String[]{null, "", "   "}) {
            MagmaguyRspClient.HosterOverride override = MagmaguyRspClient.HosterOverride.read(value);
            assertEquals(MagmaguyRspClient.BASE_URL, override.baseUrl());
            assertNull(override.warning());
        }
    }

    @Test
    void aLoopbackHttpUrlIsUsedAndWarnedAbout() {
        MagmaguyRspClient.HosterOverride override = MagmaguyRspClient.HosterOverride.read(" http://127.0.0.1:4567 ");
        assertEquals("http://127.0.0.1:4567/", override.baseUrl());
        assertTrue(override.warning().startsWith("TEST OVERRIDE:"), override.warning());
        assertTrue(override.warning().contains(MagmaguyRspClient.TEST_HOSTER_PROPERTY), override.warning());
        assertTrue(override.warning().contains("live server"), override.warning());

        assertEquals("http://[::1]:9000/", MagmaguyRspClient.HosterOverride.read("http://[::1]:9000").baseUrl());
    }

    @Test
    void anythingButLoopbackHttpIsIgnoredAndMagmaguyComKept() {
        String[] refused = {
                "http://203.0.113.9:8080/rsp/",       // another machine
                "http://192.168.1.20/",               // a private address that is not this machine
                "http://magmaguy.com.evil.example/",  // a name
                "http://localhost.evil.example/",     // a name that starts like loopback
                "http://localhost:80/rsp/",           // a name, resolved through the hosts file
                "http://127.0.0.1.nip.io/",           // a name that embeds a loopback address
                "https://127.0.0.1:4567/",            // not plain http
                "ftp://127.0.0.1/",
                "http://user:pass@127.0.0.1:4567/",   // credentials
                "http://127.0.0.1:4567/?x=1",         // a query
                "http://127.0.0.1:4567/#x",           // a fragment
                "127.0.0.1:4567",                     // no scheme
                "http://127.0.0.1:4567/ bad",         // not a URI
        };
        for (String value : refused) {
            MagmaguyRspClient.HosterOverride override = MagmaguyRspClient.HosterOverride.read(value);
            assertEquals(MagmaguyRspClient.BASE_URL, override.baseUrl(), value);
            assertTrue(override.warning() != null && override.warning().startsWith("Ignored the JVM property"),
                    value + ": " + override.warning());
        }
    }

    @Test
    void theScopedTestOverrideStillRefusesNonLoopback() {
        for (String value : new String[]{"http://203.0.113.9/", "https://127.0.0.1/"}) {
            try {
                MagmaguyRspClient.useLoopbackBaseUrlForTests(java.net.URI.create(value));
                throw new AssertionError("accepted " + value);
            } catch (IllegalArgumentException expected) {
                // refused
            }
        }
    }

    /**
     * Loads the client in a class loader of its own with the property set, as a server JVM started
     * with {@code -Drspm.test.hosterBaseUrl=...} would: every client warns, requests reach the
     * stand-in, and a change of the property after the class loaded changes nothing.
     */
    @Test
    void theStartupPropertyRoutesRequestsAndIsReadOnlyOnce() throws Exception {
        AtomicInteger firstHits = new AtomicInteger();
        AtomicInteger secondHits = new AtomicInteger();
        HttpServer first = probeStandIn(firstHits);
        HttpServer second = probeStandIn(secondHits);
        String previous = System.getProperty(MagmaguyRspClient.TEST_HOSTER_PROPERTY);
        try (URLClassLoader isolated = isolatedClientLoader()) {
            System.setProperty(MagmaguyRspClient.TEST_HOSTER_PROPERTY,
                    "http://127.0.0.1:" + first.getAddress().getPort() + "/rsp");
            Class<?> client = Class.forName(MagmaguyRspClient.class.getName(), true, isolated);
            // Read once: what the property says later does not move the requests.
            System.setProperty(MagmaguyRspClient.TEST_HOSTER_PROPERTY,
                    "http://127.0.0.1:" + second.getAddress().getPort() + "/rsp");

            List<LogRecord> records = new ArrayList<>();
            Logger logger = recordingLogger(records);
            for (int round = 0; round < 2; round++) {
                try (AutoCloseable instance = (AutoCloseable) client
                        .getConstructor(Logger.class, int.class, int.class).newInstance(logger, 5, 5)) {
                    Object result = client.getMethod("probe", String.class).invoke(instance, "http://198.51.100.7:1/x");
                    assertEquals(Boolean.TRUE, result.getClass().getMethod("reachable").invoke(result));
                    assertEquals(200, result.getClass().getMethod("status").invoke(result));
                }
            }
            assertEquals(2, firstHits.get());
            assertEquals(0, secondHits.get());
            long warnings = records.stream().filter(record -> record.getLevel() == java.util.logging.Level.WARNING
                    && record.getMessage().startsWith("TEST OVERRIDE:")
                    && record.getMessage().contains("http://127.0.0.1:" + first.getAddress().getPort() + "/rsp/")).count();
            assertEquals(2, warnings, "one warning for each client made");
        } finally {
            if (previous == null) System.clearProperty(MagmaguyRspClient.TEST_HOSTER_PROPERTY);
            else System.setProperty(MagmaguyRspClient.TEST_HOSTER_PROPERTY, previous);
            first.stop(0);
            second.stop(0);
        }
    }

    @Test
    void withoutThePropertyAClientLogsNoOverrideWarning() throws Exception {
        List<LogRecord> records = new ArrayList<>();
        try (MagmaguyRspClient ignored = new MagmaguyRspClient(recordingLogger(records), 1, 1)) {
            assertTrue(records.stream().noneMatch(record -> record.getMessage().contains("TEST OVERRIDE")));
        }
    }

    private static HttpServer probeStandIn(AtomicInteger hits) throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/rsp/probe", exchange -> {
            exchange.getRequestBody().readAllBytes();
            hits.incrementAndGet();
            byte[] body = "{\"success\":true,\"reachable\":true,\"status\":200,\"durationMs\":1,\"reason\":null}"
                    .getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
        return server;
    }

    /** The client's classes and its libraries, without the test class loader's copy of the client. */
    private static URLClassLoader isolatedClientLoader() throws Exception {
        Set<URL> urls = new LinkedHashSet<>();
        for (String name : new String[]{MagmaguyRspClient.class.getName(), "com.google.gson.Gson",
                "org.apache.hc.client5.http.classic.methods.HttpPost",
                "org.apache.hc.client5.http.entity.mime.MultipartEntityBuilder",
                "org.apache.hc.core5.http.ContentType", "org.apache.hc.core5.http2.HttpVersionPolicy",
                "org.slf4j.LoggerFactory"}) {
            try {
                urls.add(Class.forName(name).getProtectionDomain().getCodeSource().getLocation());
            } catch (ClassNotFoundException absent) {
                // A library this build does not use.
            }
        }
        return new URLClassLoader("rspm-client-" + UUID.randomUUID(), urls.toArray(URL[]::new),
                ClassLoader.getPlatformClassLoader());
    }

    private static Logger recordingLogger(List<LogRecord> records) {
        Logger logger = Logger.getLogger("rsp-test-hoster-" + UUID.randomUUID());
        logger.setUseParentHandlers(false);
        logger.addHandler(new Handler() {
            @Override
            public void publish(LogRecord record) {
                synchronized (records) {
                    records.add(record);
                }
            }

            @Override
            public void flush() {
            }

            @Override
            public void close() {
            }
        });
        return logger;
    }

    @Test
    void hostedPackLinksUseTheSameBaseAsEveryRequest() throws Exception {
        assertEquals(MagmaguyRspClient.BASE_URL + "abc", MagmaguyRspClient.hostedPackUrl("abc"));
        try (AutoCloseable ignored = MagmaguyRspClient.useLoopbackBaseUrlForTests(
                java.net.URI.create("http://127.0.0.1:4567/rsp/"))) {
            // A player's remote link must lead to the stand-in too, or a test mixes fake and real hosting.
            assertEquals("http://127.0.0.1:4567/rsp/abc", MagmaguyRspClient.hostedPackUrl("abc"));
        }
        assertEquals(MagmaguyRspClient.BASE_URL + "abc", MagmaguyRspClient.hostedPackUrl("abc"));
    }
}

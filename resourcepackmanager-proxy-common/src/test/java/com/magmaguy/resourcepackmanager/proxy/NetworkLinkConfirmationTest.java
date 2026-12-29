package com.magmaguy.resourcepackmanager.proxy;

import com.magmaguy.resourcepackmanager.http.gameport.LinkCheck.Result;
import org.junit.jupiter.api.Test;

import java.net.InetAddress;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.*;

/** When the proxy asks a server on its Minecraft port, and when it leaves it alone. */
class NetworkLinkConfirmationTest {
    private final List<String> asked = new CopyOnWriteArrayList<>();
    private final List<String> lines = new CopyOnWriteArrayList<>();
    private volatile Result answer = Result.NO_ANSWER;
    private boolean linked;
    private final NetworkLinkConfirmation confirmation = new NetworkLinkConfirmation(new ProxyLogger() {
        @Override public void info(String message) { lines.add(message); }
        @Override public void warn(String message) { lines.add("WARN " + message); }
        @Override public void warn(String message, Throwable failure) { lines.add("WARN " + message); }
    }, "key", (host, port, from, key, timeout) -> {
        asked.add(host + ":" + port + " from " + (from == null ? "anywhere" : from.getHostAddress()) + " " + key);
        return answer;
    });
    private final List<BackendListProvider.Backend> servers = List.of(new BackendListProvider.Backend("lobby", "10.0.0.1", 25566),
            new BackendListProvider.Backend("games", "10.0.0.2", 25567));

    @Test
    void aServerIsAskedOnceAPlayerBroughtTheKeyThere() throws Exception {
        poll(60, true, false);
        assertEquals(List.of(), asked, "no player was there yet");
        confirmation.keySent("lobby", InetAddress.getByName("10.0.0.9"));
        poll(0, true, false);
        assertEquals(List.of(), asked, "the server has to take the key first");
        poll(5, false, false);
        assertEquals(List.of(), asked, "its pack port was not tried yet");
        answer = Result.SAME_KEY;
        poll(5, true, false);
        assertEquals(List.of("10.0.0.1:25566 from 10.0.0.9 key"), asked);
        assertTrue(lines.get(0).contains("lobby"), lines::toString);
        for (int second = 10; second < 500; second += 50) {
            confirmation.keySent("lobby", null);
            poll(second, true, false);
        }
        assertEquals(1, asked.size(), "it has answered");
    }

    @Test
    void aServerWithoutThePluginIsAskedAFewTimesAndThenLeftAlone() throws Exception {
        confirmation.keySent("lobby", null);
        confirmation.keySent("games", null);
        for (int second = 0; second < 590; second += 5) {
            confirmation.keySent("lobby", null);
            poll(second, true, false);
        }
        assertEquals(3, asked.stream().filter(line -> line.startsWith("10.0.0.1")).count(), asked::toString);
        assertEquals(3, asked.stream().filter(line -> line.startsWith("10.0.0.2")).count(), asked::toString);
        assertEquals(List.of(), lines);
    }

    @Test
    void aServerThatHasSeenTheKeyOnItsPackPortIsNotAsked() throws Exception {
        confirmation.keySent("lobby", null);
        poll(5, true, true);
        poll(60, true, false);
        assertEquals(List.of(), asked);
    }

    /** What tells the proxy that a server is linked can be up to half an hour old. */
    @Test
    void aServerListedAsLinkedIsAskedOnlyOnce() throws Exception {
        linked = true;
        for (int second = 0; second < 590; second += 5) {
            confirmation.keySent("lobby", null);
            poll(second, true, false);
        }
        assertEquals(1, asked.size(), asked::toString);
    }

    @Test
    void anotherKeyIsReportedOnce() throws Exception {
        answer = Result.OTHER_KEY;
        confirmation.keySent("lobby", null);
        for (int second = 0; second < 590; second += 5) poll(second, true, false);
        assertEquals(1, lines.size(), lines::toString);
        assertTrue(lines.get(0).startsWith("WARN") && lines.get(0).contains("lobby"));
    }

    private void poll(int secondsFromNow, boolean ready, boolean settled) throws Exception {
        int before = asked.size();
        confirmation.poll(servers, name -> ready, name -> settled, server -> linked, Instant.now().plus(Duration.ofSeconds(secondsFromNow)));
        for (int i = 0; i < 20 && Thread.getAllStackTraces().keySet().stream().anyMatch(thread -> thread.getName().equals("RSPM-LinkCheck")); i++) Thread.sleep(5);
        assertTrue(asked.size() - before <= 1);
    }
}

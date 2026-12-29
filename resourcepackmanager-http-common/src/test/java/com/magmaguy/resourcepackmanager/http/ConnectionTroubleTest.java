package com.magmaguy.resourcepackmanager.http;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.ConnectException;
import java.net.NoRouteToHostException;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

class ConnectionTroubleTest {
    private final List<String> lines = new ArrayList<>();
    private long now = -5L;
    private final ConnectionTrouble trouble = new ConnectionTrouble("Players get no pack.",
            line -> lines.add("WARN " + line), line -> lines.add("INFO " + line), () -> now);

    @Test
    void anOutageIsSaidWhenItStartsOnceAnHourAndWhenItIsOver() {
        trouble.worked();
        assertEquals(List.of(), lines, "nothing was wrong");
        for (int minute = 0; minute < 130; minute++) {
            assertTrue(trouble.failed(minute % 2 == 0 ? new UnknownHostException("magmaguy.com") : new SocketTimeoutException()));
            now += TimeUnit.MINUTES.toNanos(1);
        }
        assertTrue(trouble.isGoingOn());
        trouble.worked();
        trouble.worked();
        assertFalse(trouble.isGoingOn());
        assertEquals(List.of(
                "WARN magmaguy.com cannot be reached (its name was not found). Players get no pack. ResourcePackManager tries again by itself.",
                "WARN magmaguy.com still cannot be reached (its name was not found). Players get no pack. ResourcePackManager tries again by itself.",
                "WARN magmaguy.com still cannot be reached (its name was not found). Players get no pack. ResourcePackManager tries again by itself.",
                "INFO magmaguy.com can be reached again."), lines);
        trouble.failed(new ConnectException("Connection refused"));
        assertTrue(lines.get(4).startsWith("WARN magmaguy.com cannot be reached (Connection refused)"), "the next outage at once");
    }

    @Test
    void aReloadDuringAnOutageSaysItAgain() {
        trouble.failed(new UnknownHostException("magmaguy.com"));
        trouble.forget();
        trouble.failed(new UnknownHostException("magmaguy.com"));
        assertEquals(2, lines.size());
        assertEquals(lines.get(0), lines.get(1));
    }

    @Test
    void onlyOrdinaryFailuresAreTakenAway() {
        for (IOException ordinary : List.of(new UnknownHostException("x"), new ConnectException("refused"), new SocketTimeoutException(),
                new NoRouteToHostException(), new SocketException("Network is unreachable"), new IOException("wrapped", new ConnectException())))
            assertTrue(trouble.failed(ordinary), ordinary::toString);
        lines.clear();
        for (Exception unexpected : List.of(new IOException("disk"), new javax.net.ssl.SSLHandshakeException("certificate"), new IllegalStateException()))
            assertFalse(trouble.failed(unexpected), unexpected::toString);
        assertEquals(List.of(), lines);
    }
}

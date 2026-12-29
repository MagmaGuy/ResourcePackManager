package com.magmaguy.resourcepackmanager.http.delivery;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

class HostPortTest {

    @Test
    void cleansWhatClientsReallySend() {
        assertEquals("http://play.example.com:25565", HostPort.parse("Play.Example.com.", 25565).httpBase());
        assertEquals("play.example.com", HostPort.parse("play.example.com\0FML3\0", 25565).host());
        assertEquals("192.168.1.50:25570", HostPort.parse("192.168.1.50", 25570).authority());
        assertEquals("http://[2001:db8::1]:25565", HostPort.parse("[2001:DB8::1]", 25565).httpBase());
    }

    /** Captured from a 26.4 client: joined by IP with a reverse name, through an SRV record, as name@host. */
    @Test
    void keepsTheConnectedHostOfA264Client() {
        assertEquals("localhost:25565", HostPort.parse("localhost?_o=127.0.0.1%3A25565", 25565).authority());
        assertEquals("node7.host.example.com:25603",
                HostPort.parse("node7.host.example.com?_o=play.example.com%3A25565", 25603).authority());
        assertEquals("http://play.example.com:25565", HostPort.parse("play.example.com?_id=steve", 25565).httpBase());
    }

    @Test
    void rejectsAnythingThatCouldReshapeAUrl() {
        for (String host : new String[]{"", " ", "a b", "evil.com/path", "evil.com/path?x", "?x", "user@evil.com", "evil.com#f",
                "evil.com:80", "-bad.example", "bad-.example", "a..b", "ex\u00e4mple.com", "host\r\nX: y",
                "x".repeat(64) + ".com", "zz:zz::1"}) {
            assertNull(HostPort.parse(host, 25565), host);
        }
        assertNull(HostPort.parse(null, 25565));
        assertNull(HostPort.parse("play.example.com", 0));
        assertNull(HostPort.parse("play.example.com", 70000));
    }
}

package com.magmaguy.resourcepackmanager.autohost;

import com.magmaguy.resourcepackmanager.http.delivery.BackendAddressMessage;
import com.magmaguy.resourcepackmanager.http.delivery.BackendAddressMessage.ProxyPort;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

/** What a backend does with the proxy's signed message naming the address it reaches the backend on. */
class ProxyAddressBookTest {

    private static final String KEY = "network-key-of-this-network";
    private final UUID player = UUID.randomUUID();
    private final long now = 1_800_000_000_000L;
    private final ProxyAddressBook book = new ProxyAddressBook();

    private String signed(String host, ProxyPort port) {
        return new BackendAddressMessage(player, now, host, port).encode(KEY);
    }

    @Test
    void aMessageThatArrivesBeforeTheKeyIsHeldAndCheckedOnceTheKeyIsThere() {
        String payload = signed("198.51.7.20", ProxyPort.NOT_VERIFIED);
        assertEquals(ProxyAddressBook.Outcome.HELD, book.offer(player, payload, null, now));
        assertEquals(ProxyAddressBook.Outcome.HELD, book.offer(player, payload, " ", now));
        assertEquals(List.of(), book.candidates(), "nothing is used before it is checked");
        assertEquals(ProxyPort.UNKNOWN, book.portState());

        ProxyAddressBook.Held held = book.takeHeld();
        assertNotNull(held);
        assertEquals(player, held.player());
        assertNull(book.takeHeld(), "a held message is handed over once");
        assertEquals(ProxyAddressBook.Outcome.NEW_CANDIDATE, book.offer(held.player(), held.payload(), KEY, now));
        assertEquals(List.of("198.51.7.20"), book.candidates());
        assertEquals(ProxyPort.NOT_VERIFIED, book.portState());
    }

    @Test
    void anOverlongPayloadIsNotHeld() {
        assertEquals(ProxyAddressBook.Outcome.REJECTED, book.offer(player, "x".repeat(5000), null, now));
        assertNull(book.takeHeld());
    }

    @Test
    void aMessageNotSignedWithThisNetworksKeyChangesNothing() {
        String forged = new BackendAddressMessage(player, now, "198.51.7.20", ProxyPort.VERIFIED).encode("other-key");
        assertEquals(ProxyAddressBook.Outcome.REJECTED, book.offer(player, forged, KEY, now));
        assertEquals(ProxyAddressBook.Outcome.REJECTED, book.offer(UUID.randomUUID(), signed("198.51.7.20",
                ProxyPort.VERIFIED), KEY, now), "meant for another player");
        assertEquals(List.of(), book.candidates());
        assertNull(book.latestHost());
        assertEquals(ProxyPort.UNKNOWN, book.portState());
    }

    @Test
    void onlyAPublicHostNotSeenBeforeIsANewCandidate() {
        assertEquals(ProxyAddressBook.Outcome.NEW_CANDIDATE, book.offer(player, signed("198.51.7.20", ProxyPort.UNKNOWN), KEY, now));
        assertEquals(ProxyAddressBook.Outcome.KNOWN, book.offer(player, signed("198.51.7.20", ProxyPort.NOT_VERIFIED), KEY, now));
        assertEquals(ProxyPort.NOT_VERIFIED, book.portState(), "the port state follows the latest message");
        assertEquals(ProxyAddressBook.Outcome.NOT_PUBLIC, book.offer(player, signed("172.18.0.3", ProxyPort.UNKNOWN), KEY, now));
        assertEquals("172.18.0.3", book.latestHost());
        assertEquals(List.of("198.51.7.20"), book.candidates(), "a private host is never a candidate");
    }

    @Test
    void twoProxiesListingDifferentHostsDoNotRestartTheChecksOnEveryJoin() {
        String first = signed("198.51.7.20", ProxyPort.NOT_VERIFIED);
        String second = signed("play.example.net", ProxyPort.NOT_VERIFIED);
        assertEquals(ProxyAddressBook.Outcome.NEW_CANDIDATE, book.offer(player, first, KEY, now));
        assertEquals(ProxyAddressBook.Outcome.NEW_CANDIDATE, book.offer(player, second, KEY, now));
        for (int join = 0; join < 20; join++) {
            assertEquals(ProxyAddressBook.Outcome.KNOWN, book.offer(player, join % 2 == 0 ? first : second, KEY, now));
        }
        assertEquals(List.of("198.51.7.20", "play.example.net"), book.candidates(), "both stay candidates");
    }

    @Test
    void aProxyWhosePortFailedIsNotHiddenByAnotherThatJoinedLater() {
        assertEquals(ProxyPort.UNKNOWN, book.portState(), "no proxy has reported");
        book.offer(player, signed("198.51.7.20", ProxyPort.NOT_VERIFIED), KEY, now);
        book.offer(player, signed("play.example.net", ProxyPort.VERIFIED), KEY, now);
        assertEquals(ProxyPort.NOT_VERIFIED, book.portState(), "one proxy's port failed");
        book.offer(player, signed("198.51.7.20", ProxyPort.NOT_VERIFIED), KEY, now);
        book.offer(player, signed("play.example.net", ProxyPort.VERIFIED), KEY, now);
        assertEquals(ProxyPort.NOT_VERIFIED, book.portState(), "the order players join in changes nothing");

        book.offer(player, signed("198.51.7.20", ProxyPort.VERIFIED), KEY, now);
        assertEquals(ProxyPort.VERIFIED, book.portState(), "every reporting proxy passed");
    }

    @Test
    void aProxyWithoutACheckResultDoesNotHideOneThatHasIt() {
        book.offer(player, signed("198.51.7.20", ProxyPort.UNKNOWN), KEY, now);
        assertEquals(ProxyPort.UNKNOWN, book.portState());
        book.offer(player, signed("play.example.net", ProxyPort.VERIFIED), KEY, now);
        book.offer(player, signed("198.51.7.20", ProxyPort.UNKNOWN), KEY, now);
        assertEquals(ProxyPort.VERIFIED, book.portState());
    }

    @Test
    void spellingsOfOneHostShareOneSlot() {
        assertEquals(ProxyAddressBook.Outcome.NEW_CANDIDATE,
                book.offer(player, signed("Play.Example.net", ProxyPort.NOT_VERIFIED), KEY, now));
        assertEquals(ProxyAddressBook.Outcome.KNOWN,
                book.offer(player, signed("play.example.net", ProxyPort.VERIFIED), KEY, now),
                "the same host spelled another way does not restart the retries");
        assertEquals(List.of("play.example.net"), book.candidates());
        assertEquals(1, book.hosts().size());
        assertEquals(ProxyPort.VERIFIED, book.portState(), "its state follows its latest message");

        assertEquals(ProxyAddressBook.Outcome.NOT_PUBLIC,
                book.offer(player, signed("Backend.LAN", ProxyPort.VERIFIED), KEY, now));
        assertEquals(ProxyAddressBook.Outcome.KNOWN,
                book.offer(player, signed("backend.lan", ProxyPort.VERIFIED), KEY, now),
                "a private host is compared without case too");
        assertEquals(2, book.hosts().size());
    }

    @Test
    void aHeldMessageIsDroppedAtShutdown() {
        book.offer(player, signed("198.51.7.20", ProxyPort.NOT_VERIFIED), null, now);
        book.dropHeld();
        assertNull(book.takeHeld());
    }

    @Test
    void atMostFourProxyHostsAreKept() {
        for (int i = 1; i <= ProxyAddressBook.MAX_HOSTS; i++) {
            assertEquals(ProxyAddressBook.Outcome.NEW_CANDIDATE,
                    book.offer(player, signed("198.51.7." + i, ProxyPort.UNKNOWN), KEY, now));
        }
        assertEquals(ProxyAddressBook.Outcome.FULL, book.offer(player, signed("198.51.7.99", ProxyPort.UNKNOWN), KEY, now));
        assertEquals(List.of("198.51.7.1", "198.51.7.2", "198.51.7.3", "198.51.7.4"), book.candidates());
        book.newLifecycle();
        assertEquals(List.of("198.51.7.99"), book.candidates(), "/rspm reload starts over from the host that did not fit");
    }

    @Test
    void aNewLifecycleKeepsOnlyTheLatestHost() {
        book.offer(player, signed("198.51.7.20", ProxyPort.UNKNOWN), KEY, now);
        book.offer(player, signed("play.example.net", ProxyPort.NOT_VERIFIED), KEY, now);
        book.newLifecycle();
        assertEquals(List.of("play.example.net"), book.candidates());
        assertEquals("play.example.net", book.latestHost());
        assertEquals(ProxyPort.NOT_VERIFIED, book.portState());
        assertEquals(ProxyAddressBook.Outcome.NEW_CANDIDATE,
                book.offer(player, signed("198.51.7.20", ProxyPort.UNKNOWN), KEY, now),
                "after /rspm reload an address can be tried again");
    }
}

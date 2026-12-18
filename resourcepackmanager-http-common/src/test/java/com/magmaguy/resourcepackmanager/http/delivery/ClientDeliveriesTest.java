package com.magmaguy.resourcepackmanager.http.delivery;

import com.magmaguy.resourcepackmanager.http.delivery.ClientDeliveries.Decision;
import com.magmaguy.resourcepackmanager.http.delivery.ClientDeliveries.Exhausted;
import com.magmaguy.resourcepackmanager.http.delivery.ClientDeliveries.NoAction;
import com.magmaguy.resourcepackmanager.http.delivery.ClientDeliveries.Route;
import com.magmaguy.resourcepackmanager.http.delivery.ClientDeliveries.Send;
import com.magmaguy.resourcepackmanager.http.delivery.ClientDeliveries.Stop;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ClientDeliveriesTest {

    private static final String SHA = "a".repeat(40);
    private static final long SIZE = 27_700_000L;
    private static final Route SAME_PORT = new Route("self", "same port", "http://a/rspm-pack/x.zip", true);
    private static final Route REMOTE = new Route("remote", "magmaguy.com", "https://magmaguy.com/rsp/u", false);
    private final ClientDeliveries deliveries = new ClientDeliveries();
    private final UUID player = UUID.randomUUID();

    private Decision status(String status) {
        return deliveries.status(player, "Steve", status, 1_000L);
    }

    @Test
    void aFailedDownloadMovesTheClientToTheNextRoute() {
        Send first = assertInstanceOf(Send.class, deliveries.offer(player, SHA, SIZE, List.of(SAME_PORT, REMOTE), true, 0));
        assertEquals(SAME_PORT, first.route());
        status("ACCEPTED");
        Send second = assertInstanceOf(Send.class, status("FAILED_DOWNLOAD"));
        assertEquals(REMOTE, second.route(), "the alternate route carries the same pack");
        assertEquals(2, second.sendNumber());
        status("ACCEPTED");
        status("DOWNLOADED");
        assertInstanceOf(NoAction.class, status("SUCCESSFULLY_LOADED"));
        assertEquals(1, deliveries.stats().get(0).failed());
        assertEquals(1, deliveries.stats().get(1).loaded());
    }

    @Test
    void anInvalidUrlAlsoSwitchesRouteInsteadOfGivingUp() {
        deliveries.offer(player, SHA, SIZE, List.of(SAME_PORT, REMOTE), true, 0);
        assertEquals(REMOTE, assertInstanceOf(Send.class, status("INVALID_URL")).route());
    }

    @Test
    void theOnlyRouteAsksForAnAlternateThenRetriesABoundedNumberOfTimes() {
        deliveries.offer(player, SHA, SIZE, List.of(REMOTE), true, 0);
        assertInstanceOf(Exhausted.class, status("FAILED_DOWNLOAD"));
        // The owner had no other route to add.
        assertInstanceOf(Send.class, deliveries.retryLast(player, 2_000L));
        assertInstanceOf(Send.class, status("FAILED_DOWNLOAD"));
        Stop stop = assertInstanceOf(Stop.class, status("FAILED_DOWNLOAD"));
        assertTrue(stop.warn());
        assertEquals(3, deliveries.stats().get(0).offered(), "one send and two retries, as before");
    }

    @Test
    void anAlternatePreparedAfterExhaustionIsUsedAndKeepsTheFailureHistory() {
        deliveries.offer(player, SHA, SIZE, List.of(SAME_PORT), true, 0);
        assertInstanceOf(Exhausted.class, status("FAILED_DOWNLOAD"));
        Send send = assertInstanceOf(Send.class, deliveries.offer(player, SHA, SIZE, List.of(SAME_PORT, REMOTE), false, 2_000L));
        assertEquals(REMOTE, send.route(), "the route that already failed for this client is skipped");
    }

    @Test
    void aDeclineIsNotOfferedAgainForTheSamePack() {
        deliveries.offer(player, SHA, SIZE, List.of(SAME_PORT, REMOTE), true, 0);
        Stop stop = assertInstanceOf(Stop.class, status("DECLINED"));
        assertFalse(stop.warn());
        assertInstanceOf(Stop.class, deliveries.offer(player, SHA, SIZE, List.of(SAME_PORT, REMOTE), true, 5_000L));
        // A different pack is a new question for the player.
        assertInstanceOf(Send.class, deliveries.offer(player, "b".repeat(40), SIZE, List.of(SAME_PORT), true, 6_000L));
    }

    @Test
    void aDeclineIsForgottenWhenThePlayerLeaves() {
        deliveries.offer(player, SHA, SIZE, List.of(REMOTE), true, 0);
        status("DECLINED");
        deliveries.forget(player);
        assertInstanceOf(Send.class, deliveries.offer(player, SHA, SIZE, List.of(REMOTE), true, 9_000L));
    }

    @Test
    void aReloadFailureIsNotAnsweredWithAnotherDownload() {
        deliveries.offer(player, SHA, SIZE, List.of(SAME_PORT, REMOTE), true, 0);
        status("ACCEPTED");
        status("DOWNLOADED");
        Stop stop = assertInstanceOf(Stop.class, status("FAILED_RELOAD"));
        assertTrue(stop.warn());
        assertInstanceOf(Stop.class, deliveries.offer(player, SHA, SIZE, List.of(SAME_PORT, REMOTE), true, 9_000L),
                "the same bytes would fail the same way");
    }

    @Test
    void aPackAlreadyLoadedOrOnItsWayIsNotSentTwice() {
        deliveries.offer(player, SHA, SIZE, List.of(SAME_PORT, REMOTE), true, 0);
        assertInstanceOf(NoAction.class, deliveries.offer(player, SHA, SIZE, List.of(SAME_PORT, REMOTE), true, 100L));
        status("ACCEPTED");
        status("DOWNLOADED");
        status("SUCCESSFULLY_LOADED");
        assertInstanceOf(NoAction.class, deliveries.offer(player, SHA, SIZE, List.of(SAME_PORT, REMOTE), true, 200L));
        assertEquals(1, deliveries.stats().get(0).offered());
        // A rebuilt pack is sent.
        assertInstanceOf(Send.class, deliveries.offer(player, "c".repeat(40), SIZE, List.of(SAME_PORT), true, 300L));
    }

    /**
     * A player's own address is confirmed first and the pack goes out on it. Then the server's own address is
     * confirmed, it is the very same endpoint, and the route comes back under another id. That is the download
     * already in progress: nothing is sent again, whatever the client has reported so far, and a failure
     * afterwards moves on to another route instead of the same URL once more.
     */
    @Test
    void theSameUrlUnderAnotherRouteIdIsTheDownloadInProgress() {
        Route byAddress = new Route("address:http://a", "player's address", SAME_PORT.url(), true);
        for (String reached : new String[]{"OFFERED", "ACCEPTED", "DOWNLOADED"}) {
            ClientDeliveries fresh = new ClientDeliveries();
            assertInstanceOf(Send.class, fresh.offer(player, SHA, SIZE, List.of(byAddress), true, 0), reached);
            if (!reached.equals("OFFERED")) fresh.status(player, "Steve", "ACCEPTED", 10L);
            if (reached.equals("DOWNLOADED")) fresh.status(player, "Steve", "DOWNLOADED", 20L);

            assertInstanceOf(NoAction.class,
                    fresh.offer(player, SHA, SIZE, List.of(SAME_PORT, REMOTE), true, 100L), reached);

            Send next = assertInstanceOf(Send.class, fresh.status(player, "Steve", "FAILED_DOWNLOAD", 200L), reached);
            assertEquals(REMOTE, next.route(), reached);
        }
    }

    /** A route that failed has failed whatever it is called: its URL is not sent again as if it were new. */
    @Test
    void aUrlThatFailedIsNotTriedAgainUnderAnotherRouteId() {
        Route byAddress = new Route("address:http://a", "player's address", SAME_PORT.url(), true);
        assertInstanceOf(Send.class, deliveries.offer(player, SHA, SIZE, List.of(byAddress), true, 0));
        assertInstanceOf(Exhausted.class, status("FAILED_DOWNLOAD"));

        // The server's own address is confirmed afterwards: the same URL under another id, and a second route.
        Send next = assertInstanceOf(Send.class,
                deliveries.offer(player, SHA, SIZE, List.of(SAME_PORT, REMOTE), true, 1_000L));
        assertEquals(REMOTE, next.route());

        // Two names for one URL in the same list fail together too.
        ClientDeliveries both = new ClientDeliveries();
        assertEquals(SAME_PORT, assertInstanceOf(Send.class,
                both.offer(player, SHA, SIZE, List.of(SAME_PORT, byAddress, REMOTE), true, 0)).route());
        assertEquals(REMOTE, assertInstanceOf(Send.class, both.status(player, "Steve", "FAILED_DOWNLOAD", 100L)).route());
    }

    /** A route that turns up while a download is in progress is there to fall back on when that download fails. */
    @Test
    void aRouteAddedDuringADownloadIsUsedWhenThatDownloadFails() {
        assertInstanceOf(Send.class, deliveries.offer(player, SHA, SIZE, List.of(SAME_PORT), true, 0));
        assertInstanceOf(NoAction.class, deliveries.offer(player, SHA, SIZE, List.of(SAME_PORT, REMOTE), true, 100L));

        assertEquals(REMOTE, assertInstanceOf(Send.class, status("FAILED_DOWNLOAD")).route());
    }

    /**
     * Every route failed and the owner went to prepare another. Before it comes back to retry, a new offer sends the
     * pack on a route that appeared meanwhile. The owner's retry is then about a delivery that has moved on.
     */
    @Test
    void aRetryForAnExhaustedDeliveryIsDroppedOnceAnotherSendWentOut() {
        for (String reached : new String[]{"OFFERED", "ACCEPTED", "SUCCESSFULLY_LOADED"}) {
            ClientDeliveries fresh = new ClientDeliveries();
            assertInstanceOf(Send.class, fresh.offer(player, SHA, SIZE, List.of(SAME_PORT), true, 0));
            assertInstanceOf(Exhausted.class, fresh.status(player, "Steve", "FAILED_DOWNLOAD", 100L));
            assertEquals(REMOTE, assertInstanceOf(Send.class,
                    fresh.offer(player, SHA, SIZE, List.of(SAME_PORT, REMOTE), true, 1_000L)).route());
            if (!reached.equals("OFFERED")) fresh.status(player, "Steve", "ACCEPTED", 1_100L);
            if (reached.equals("SUCCESSFULLY_LOADED")) {
                fresh.status(player, "Steve", "DOWNLOADED", 1_200L);
                fresh.status(player, "Steve", "SUCCESSFULLY_LOADED", 1_300L);
            }

            assertInstanceOf(NoAction.class, fresh.retryLast(player, 2_000L), reached);
        }
    }

    @Test
    void aRouteThatDisappearedIsReplacedForADownloadInProgress() {
        deliveries.offer(player, SHA, SIZE, List.of(SAME_PORT, REMOTE), true, 0);
        Send send = assertInstanceOf(Send.class, deliveries.offer(player, SHA, SIZE, List.of(REMOTE), true, 100L));
        assertEquals(REMOTE, send.route());
    }

    @Test
    void aStalledRemoteDownloadSwitchesOnceAndThenStops() {
        deliveries.offer(player, SHA, SIZE, List.of(REMOTE, SAME_PORT), true, 0);
        status("ACCEPTED");
        long limit = 60_000L + SIZE * 1000L / (40L * 1024L);
        assertInstanceOf(NoAction.class, deliveries.tick(player, "Steve", 1_000L + limit - 1, false, false));
        Send send = assertInstanceOf(Send.class, deliveries.tick(player, "Steve", 1_000L + limit + 1, false, false));
        assertEquals(SAME_PORT, send.route());
        deliveries.status(player, "Steve", "ACCEPTED", 2_000_000L);
        // Bytes are moving: not stalled however long it takes.
        assertInstanceOf(NoAction.class, deliveries.tick(player, "Steve", 9_000_000L, true, false));
        // The download broke off and nothing followed.
        assertInstanceOf(Stop.class, deliveries.tick(player, "Steve", 2_000_000L + 46_000L, false, true));
    }

    @Test
    void aPromptLeftUnansweredIsNeverAStall() {
        deliveries.offer(player, SHA, SIZE, List.of(REMOTE), true, 0);
        assertInstanceOf(NoAction.class, deliveries.tick(player, "Steve", 86_400_000L, false, false));
        assertTrue(deliveries.downloading().isEmpty());
    }

    @Test
    void sendsPerSessionAreCapped() {
        List<Route> many = List.of(new Route("1", "r1", "u1", false), new Route("2", "r2", "u2", false),
                new Route("3", "r3", "u3", false), new Route("4", "r4", "u4", false),
                new Route("5", "r5", "u5", false), new Route("6", "r6", "u6", false),
                new Route("7", "r7", "u7", false));
        deliveries.offer(player, SHA, SIZE, many, true, 0);
        Decision last = null;
        int sends = 1;
        for (int index = 0; index < 10; index++) {
            last = status("FAILED_DOWNLOAD");
            if (last instanceof Send) sends++;
            else break;
        }
        assertEquals(ClientDeliveries.MAX_SENDS, sends);
        assertInstanceOf(Stop.class, last);
    }

    @Test
    void aDiscardedPackIsResentOnTheSameRouteABoundedNumberOfTimes() {
        deliveries.offer(player, SHA, SIZE, List.of(SAME_PORT, REMOTE), true, 0);
        assertEquals(SAME_PORT, assertInstanceOf(Send.class, status("DISCARDED")).route());
        assertEquals(SAME_PORT, assertInstanceOf(Send.class, status("DISCARDED")).route());
        assertInstanceOf(Stop.class, status("DISCARDED"));
    }

    @Test
    void aReloadSendsThePackAgainExceptToPlayersWhoDeclined() {
        UUID loaded = UUID.randomUUID();
        UUID refused = UUID.randomUUID();
        deliveries.offer(loaded, SHA, SIZE, List.of(REMOTE), true, 0);
        deliveries.status(loaded, "A", "SUCCESSFULLY_LOADED", 1);
        deliveries.offer(refused, SHA, SIZE, List.of(REMOTE), true, 0);
        deliveries.status(refused, "B", "DECLINED", 1);
        deliveries.offer(player, SHA, SIZE, List.of(REMOTE), true, 0);
        status("FAILED_DOWNLOAD");
        deliveries.retryLast(player, 2);
        status("FAILED_DOWNLOAD");
        assertInstanceOf(Stop.class, status("FAILED_DOWNLOAD"));

        deliveries.restart();
        assertInstanceOf(Send.class, deliveries.offer(loaded, SHA, SIZE, List.of(REMOTE), true, 10));
        assertInstanceOf(Stop.class, deliveries.offer(refused, SHA, SIZE, List.of(REMOTE), true, 10));
        assertInstanceOf(Send.class, deliveries.offer(player, SHA, SIZE, List.of(REMOTE), true, 10));
    }

    @Test
    void statusForAnUnknownPlayerDoesNothing() {
        assertInstanceOf(NoAction.class, status("FAILED_DOWNLOAD"));
    }
}

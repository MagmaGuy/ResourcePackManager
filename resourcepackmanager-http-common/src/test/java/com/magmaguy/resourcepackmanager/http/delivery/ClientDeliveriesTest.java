package com.magmaguy.resourcepackmanager.http.delivery;

import com.magmaguy.resourcepackmanager.http.delivery.ClientDeliveries.Decision;
import com.magmaguy.resourcepackmanager.http.delivery.ClientDeliveries.Exhausted;
import com.magmaguy.resourcepackmanager.http.delivery.ClientDeliveries.NoAction;
import com.magmaguy.resourcepackmanager.http.delivery.ClientDeliveries.Pending;
import com.magmaguy.resourcepackmanager.http.delivery.ClientDeliveries.Phase;
import com.magmaguy.resourcepackmanager.http.delivery.ClientDeliveries.Route;
import com.magmaguy.resourcepackmanager.http.delivery.ClientDeliveries.Send;
import com.magmaguy.resourcepackmanager.http.delivery.ClientDeliveries.Stop;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ClientDeliveriesTest {

    private static final String SHA = "a".repeat(40);
    private static final long SIZE = 27_700_000L;
    private static final Route SAME_PORT = new Route("self", "same port", "http://a/rspm-pack/x.zip", true);
    private static final Route REMOTE = new Route("remote", "magmaguy.com", "https://magmaguy.com/rsp/u", false);
    private static final Route PROXY = new Route("proxy:http://p", "proxy", "http://p/rspm-pack/x.zip", false);
    private final ClientDeliveries deliveries = new ClientDeliveries();
    private final UUID player = UUID.randomUUID();
    private long now = 1_000L;

    private Decision status(String status, List<Route> routes) {
        return deliveries.status(player, "Steve", status, SHA, routes, now += 100);
    }

    private Decision offer(List<Route> routes) {
        return deliveries.offer(player, SHA, SIZE, routes, true, now += 100);
    }

    private Decision dispatch(Decision pending, List<Route> routes) {
        return deliveries.dispatch(player, assertInstanceOf(Pending.class, pending).attempt(), SHA, routes, now += 2_000);
    }

    private Decision resume(Decision exhausted, List<Route> routes) {
        return deliveries.resume(player, assertInstanceOf(Exhausted.class, exhausted).attempt(), SHA, routes, now += 2_000);
    }

    private Decision stall(List<Route> routes) {
        return deliveries.tick(player, "Steve", SHA, routes, now += 30L * 60L * 1000L, false, false);
    }

    // ------------------------------------------------------------------
    // Every phase against every event
    // ------------------------------------------------------------------

    private static final Route A = new Route("a", "route A", "http://a/x.zip", false);
    private static final Route B = new Route("b", "route B", "http://b/x.zip", false);
    private static final List<Route> ONLY_A = List.of(A);
    private static final List<Route> A_AND_B = List.of(A, B);

    private enum Event {
        AUTOMATIC_OFFER, MANUAL_OFFER, ACCEPTED, DOWNLOADED, SUCCESSFULLY_LOADED, DECLINED, FAILED_DOWNLOAD,
        INVALID_URL, FAILED_RELOAD, DISCARDED, STALL_TICK, DISPATCH, RESUME, REFRESH, PACK_REPLACED, QUIT, RESTART
    }

    /** One fixture per cell: a delivery brought to a phase with route A only, then one event. */
    private static final class Cell {
        final ClientDeliveries d = new ClientDeliveries();
        final UUID p = UUID.randomUUID();
        long t = 1_000L;

        Decision offer(String sha, List<Route> routes, boolean automatic) {
            return d.offer(p, sha, 1_000_000L, routes, automatic, t += 100);
        }

        Decision status(String status) {
            return d.status(p, "P", status, SHA, ONLY_A, t += 100);
        }

        Decision stall() {
            return d.tick(p, "P", SHA, ONLY_A, t += 30L * 60L * 1000L, false, false);
        }

        void reach(String phase) {
            switch (phase) {
                case "NONE" -> { }
                case "OFFERED" -> offer(SHA, ONLY_A, true);
                case "ACCEPTED" -> { reach("OFFERED"); status("ACCEPTED"); }
                case "DOWNLOADED" -> { reach("ACCEPTED"); status("DOWNLOADED"); }
                case "LOADED" -> { reach("DOWNLOADED"); status("SUCCESSFULLY_LOADED"); }
                case "DECLINED" -> { reach("OFFERED"); status("DECLINED"); }
                case "RELOAD_FAILED" -> { reach("DOWNLOADED"); status("FAILED_RELOAD"); }
                case "AWAITING_ALTERNATE" -> { reach("OFFERED"); assertInstanceOf(Exhausted.class, status("FAILED_DOWNLOAD")); }
                case "PENDING_SEND" -> {
                    reach("AWAITING_ALTERNATE");
                    assertInstanceOf(Pending.class, d.resume(p, d.attempt(p), SHA, ONLY_A, t += 100));
                }
                case "GAVE_UP" -> {
                    reach("ACCEPTED");
                    assertInstanceOf(Exhausted.class, stall());
                    assertInstanceOf(Pending.class, d.resume(p, d.attempt(p), SHA, ONLY_A, t += 100));
                    assertInstanceOf(Send.class, d.dispatch(p, d.attempt(p), SHA, ONLY_A, t += 100));
                    status("ACCEPTED");
                    assertInstanceOf(Stop.class, stall());
                }
                default -> throw new IllegalArgumentException(phase);
            }
            assertEquals(phase.equals("NONE") ? null : Phase.valueOf(phase), d.phase(p), "reached " + phase);
        }

        Decision run(Event event) {
            long attempt = d.attempt(p);
            return switch (event) {
                case AUTOMATIC_OFFER -> offer(SHA, A_AND_B, true);
                case MANUAL_OFFER -> offer(SHA, A_AND_B, false);
                case ACCEPTED, DOWNLOADED, SUCCESSFULLY_LOADED, DECLINED, FAILED_DOWNLOAD, INVALID_URL,
                     FAILED_RELOAD, DISCARDED -> status(event.name());
                case STALL_TICK -> stall();
                case DISPATCH -> d.dispatch(p, attempt, SHA, ONLY_A, t += 2_000);
                case RESUME -> d.resume(p, attempt, SHA, ONLY_A, t += 2_000);
                case REFRESH -> d.refresh(p, SHA, 1_000_000L, A_AND_B, t += 100);
                case PACK_REPLACED -> offer("b".repeat(40), ONLY_A, true);
                case QUIT -> { d.forget(p); yield new NoAction(); }
                case RESTART -> { d.restart(); yield new NoAction(); }
            };
        }
    }

    /**
     * Expected decision and next phase for each event, in {@link Event} order. Decisions: S send, P pending,
     * E exhausted, X stop, N nothing. "-" is no session.
     */
    private static final String[][] TABLE = {
            {"NONE",
                    "S OFFERED", "S OFFERED", "N -", "N -", "N -", "N -", "N -",
                    "N -", "N -", "N -", "N -", "N -", "N -", "N -", "S OFFERED", "N -", "N -"},
            {"OFFERED",
                    "N OFFERED", "S OFFERED", "N ACCEPTED", "N DOWNLOADED", "N LOADED", "X DECLINED", "E AWAITING_ALTERNATE",
                    "E AWAITING_ALTERNATE", "X RELOAD_FAILED", "P PENDING_SEND", "N OFFERED", "N OFFERED", "N OFFERED",
                    "N OFFERED", "S OFFERED", "N -", "N -"},
            {"ACCEPTED",
                    "N ACCEPTED", "S OFFERED", "N ACCEPTED", "N DOWNLOADED", "N LOADED", "N ACCEPTED", "E AWAITING_ALTERNATE",
                    "E AWAITING_ALTERNATE", "X RELOAD_FAILED", "P PENDING_SEND", "E AWAITING_ALTERNATE", "N ACCEPTED",
                    "N ACCEPTED", "N ACCEPTED", "S OFFERED", "N -", "N -"},
            {"DOWNLOADED",
                    "N DOWNLOADED", "S OFFERED", "N DOWNLOADED", "N DOWNLOADED", "N LOADED", "N DOWNLOADED", "N DOWNLOADED",
                    "N DOWNLOADED", "X RELOAD_FAILED", "P PENDING_SEND", "N DOWNLOADED", "N DOWNLOADED", "N DOWNLOADED",
                    "N DOWNLOADED", "S OFFERED", "N -", "N -"},
            {"LOADED",
                    "N LOADED", "S OFFERED", "N LOADED", "N LOADED", "N LOADED", "N LOADED", "N LOADED",
                    "N LOADED", "N LOADED", "N LOADED", "N LOADED", "N LOADED", "N LOADED",
                    "N LOADED", "S OFFERED", "N -", "N -"},
            {"DECLINED",
                    "X DECLINED", "S OFFERED", "N DECLINED", "N DECLINED", "N DECLINED", "N DECLINED", "N DECLINED",
                    "N DECLINED", "N DECLINED", "N DECLINED", "N DECLINED", "N DECLINED", "N DECLINED",
                    "N DECLINED", "S OFFERED", "N -", "N -"},
            {"RELOAD_FAILED",
                    "X RELOAD_FAILED", "S OFFERED", "N RELOAD_FAILED", "N RELOAD_FAILED", "N RELOAD_FAILED",
                    "N RELOAD_FAILED", "N RELOAD_FAILED", "N RELOAD_FAILED", "N RELOAD_FAILED", "N RELOAD_FAILED",
                    "N RELOAD_FAILED", "N RELOAD_FAILED", "N RELOAD_FAILED", "N RELOAD_FAILED", "S OFFERED", "N -", "N -"},
            {"AWAITING_ALTERNATE",
                    "P PENDING_SEND", "S OFFERED", "N AWAITING_ALTERNATE", "N DOWNLOADED", "N LOADED",
                    "N AWAITING_ALTERNATE", "N AWAITING_ALTERNATE", "N AWAITING_ALTERNATE", "X RELOAD_FAILED",
                    "N AWAITING_ALTERNATE", "N AWAITING_ALTERNATE", "N AWAITING_ALTERNATE", "P PENDING_SEND",
                    "P PENDING_SEND", "S OFFERED", "N -", "N -"},
            {"PENDING_SEND",
                    "N PENDING_SEND", "S OFFERED", "N PENDING_SEND", "N DOWNLOADED", "N LOADED", "N PENDING_SEND",
                    "N PENDING_SEND", "N PENDING_SEND", "X RELOAD_FAILED", "N PENDING_SEND", "N PENDING_SEND",
                    "S OFFERED", "N PENDING_SEND", "N PENDING_SEND", "S OFFERED", "N -", "N -"},
            {"GAVE_UP",
                    "P PENDING_SEND", "S OFFERED", "N GAVE_UP", "N DOWNLOADED", "N LOADED", "N GAVE_UP", "N GAVE_UP",
                    "N GAVE_UP", "X RELOAD_FAILED", "N GAVE_UP", "N GAVE_UP", "N GAVE_UP", "N GAVE_UP",
                    "P PENDING_SEND", "S OFFERED", "N -", "N -"},
    };

    @Test
    void everyPhaseAgainstEveryEvent() {
        assertEquals(Phase.values().length + 1, TABLE.length, "every phase, and no session, has a row");
        StringBuilder mismatches = new StringBuilder();
        for (String[] row : TABLE) {
            assertEquals(Event.values().length + 1, row.length, row[0]);
            for (Event event : Event.values()) {
                Cell cell = new Cell();
                cell.reach(row[0]);
                long attemptBefore = cell.d.attempt(cell.p);
                Phase phaseBefore = cell.d.phase(cell.p);
                Decision decision = cell.run(event);
                Phase after = cell.d.phase(cell.p);
                String actual = letter(decision) + " " + (after == null ? "-" : after.name());
                String expected = row[event.ordinal() + 1];
                if (!expected.equals(actual)) {
                    mismatches.append(row[0]).append(" x ").append(event).append(": expected ").append(expected)
                            .append(", got ").append(actual).append('\n');
                }
                // A decision to be carried out later names the session's attempt as it now stands.
                if (decision instanceof Pending pending) assertEquals(cell.d.attempt(cell.p), pending.attempt());
                if (decision instanceof Exhausted exhausted) assertEquals(cell.d.attempt(cell.p), exhausted.attempt());
                // Leaving a phase retires whatever was scheduled in it.
                if (after != phaseBefore && after != null && phaseBefore != null) {
                    assertTrue(cell.d.attempt(cell.p) != attemptBefore, row[0] + " x " + event);
                    assertInstanceOf(NoAction.class, cell.d.dispatch(cell.p, attemptBefore, SHA, ONLY_A, cell.t += 1));
                    assertInstanceOf(NoAction.class, cell.d.resume(cell.p, attemptBefore, SHA, ONLY_A, cell.t += 1));
                }
            }
        }
        assertEquals("", mismatches.toString());
    }

    private static String letter(Decision decision) {
        if (decision instanceof Send) return "S";
        if (decision instanceof Pending) return "P";
        if (decision instanceof Exhausted) return "E";
        if (decision instanceof Stop) return "X";
        return "N";
    }

    // ------------------------------------------------------------------
    // The reviewer's sequences (F1 to F3), each failing at a37e409
    // ------------------------------------------------------------------

    /** F3: ACCEPTED, STALLED, Exhausted, DOWNLOADED, SUCCESSFULLY_LOADED, then the owner comes back. */
    @Test
    void f3_aSlowDownloadThatLoadsAfterAStallCancelsTheFallback() {
        offer(List.of(SAME_PORT));
        status("ACCEPTED", List.of(SAME_PORT));
        Decision exhausted = assertInstanceOf(Exhausted.class, stall(List.of(SAME_PORT)));
        status("DOWNLOADED", List.of(SAME_PORT));
        status("SUCCESSFULLY_LOADED", List.of(SAME_PORT));
        assertInstanceOf(NoAction.class, resume(exhausted, List.of(SAME_PORT)));
        assertEquals(Phase.LOADED, deliveries.phase(player));
    }

    /** F3: ACCEPTED, FAILED_DOWNLOAD, Exhausted, then the stall deadline passes while the owner prepares. */
    @Test
    void f3_aFailedDownloadIsNoLongerWatchedForStalls() {
        offer(List.of(SAME_PORT));
        status("ACCEPTED", List.of(SAME_PORT));
        assertInstanceOf(Exhausted.class, status("FAILED_DOWNLOAD", List.of(SAME_PORT)));
        assertInstanceOf(NoAction.class, stall(List.of(SAME_PORT)));
        assertTrue(deliveries.downloading().isEmpty());
        assertEquals(Phase.AWAITING_ALTERNATE, deliveries.phase(player));
    }

    /** F3: a send decided after a failure, overtaken before it is carried out, goes out once. */
    @Test
    void f3_aPendingSendIsDecidedAgainWhenItIsCarriedOut() {
        offer(List.of(SAME_PORT, REMOTE));
        Decision pending = assertInstanceOf(Pending.class, status("FAILED_DOWNLOAD", List.of(SAME_PORT, REMOTE)));
        // Within the resend delay the remote route is withdrawn and the proxy offers one.
        assertInstanceOf(NoAction.class, offer(List.of(SAME_PORT, PROXY)));
        Send send = assertInstanceOf(Send.class, dispatch(pending, List.of(SAME_PORT, PROXY)));
        assertEquals(PROXY, send.route());
        assertEquals(2, send.sendNumber(), "one failure, one resend");
        assertInstanceOf(NoAction.class, dispatch(pending, List.of(SAME_PORT, PROXY)), "consumed once");
    }

    /** F3: success, a decline or a failed reload retires a pending send. */
    @Test
    void f3_aPendingSendIsRetiredByAnOutcome() {
        for (String outcome : new String[]{"SUCCESSFULLY_LOADED", "FAILED_RELOAD"}) {
            ClientDeliveries fresh = new ClientDeliveries();
            fresh.offer(player, SHA, SIZE, List.of(REMOTE, SAME_PORT), true, 0);
            fresh.status(player, "Steve", "ACCEPTED", SHA, null, 10);
            Pending pending = assertInstanceOf(Pending.class,
                    fresh.tick(player, "Steve", SHA, null, 100_000_000L, false, false));
            fresh.status(player, "Steve", "DOWNLOADED", SHA, null, 100_000_001L);
            fresh.status(player, "Steve", outcome, SHA, null, 100_000_002L);
            assertInstanceOf(NoAction.class,
                    fresh.dispatch(player, pending.attempt(), SHA, List.of(REMOTE, SAME_PORT), 100_000_003L), outcome);
        }
        ClientDeliveries fresh = new ClientDeliveries();
        fresh.offer(player, SHA, SIZE, List.of(REMOTE), true, 0);
        Pending pending = assertInstanceOf(Pending.class, fresh.status(player, "Steve", "DISCARDED", SHA, null, 1));
        fresh.forget(player);
        fresh.offer(player, SHA, SIZE, List.of(REMOTE), true, 2);
        assertInstanceOf(NoAction.class, fresh.dispatch(player, pending.attempt(), SHA, List.of(REMOTE), 3),
                "a rejoin is a new session; the old session's work is not carried into it");
    }

    /**
     * F2: every route failed and the owner went to prepare another. A route appears meanwhile, the pack goes
     * out on it and the client loads it, declines it or fails to load it. The owner's preparation then
     * finishes, successfully or not: nothing is sent.
     */
    /**
     * The only route failed and its retry is decided. Before the retry goes out the route is withdrawn for a
     * moment, as the server's own address is while an unchanged pack is verified again. The retry is still owed:
     * it goes out when the route is back, once, and within the same limit of retries.
     */
    @Test
    void aRetryWhoseRouteIsAwayForAMomentGoesOutWhenTheRouteIsBack() {
        deliveries.offer(player, SHA, SIZE, List.of(SAME_PORT), true, 0);
        Exhausted exhausted = assertInstanceOf(Exhausted.class,
                deliveries.status(player, "Steve", "FAILED_DOWNLOAD", SHA, null, 100));
        Pending retry = assertInstanceOf(Pending.class,
                deliveries.resume(player, exhausted.attempt(), SHA, List.of(SAME_PORT), 200));

        // The route is away when the retry is due.
        assertInstanceOf(NoAction.class, deliveries.dispatch(player, retry.attempt(), SHA, List.of(), 300));
        assertInstanceOf(NoAction.class, deliveries.refresh(player, SHA, SIZE, List.of(), 400), "still away");

        // It is back: the owed retry is pending again and goes out on it.
        Pending again = assertInstanceOf(Pending.class,
                deliveries.refresh(player, SHA, SIZE, List.of(SAME_PORT), 500));
        Send send = assertInstanceOf(Send.class,
                deliveries.dispatch(player, again.attempt(), SHA, List.of(SAME_PORT), 600));
        assertEquals(SAME_PORT, send.route());
        assertEquals(2, send.sendNumber());
        assertInstanceOf(NoAction.class, deliveries.refresh(player, SHA, SIZE, List.of(SAME_PORT), 700),
                "the retry went out; another refresh sends nothing");
    }

    /**
     * The route the retry was decided for is back before the retry is due, under another id: the player's own
     * address was confirmed first, then the server's address turned out to be that endpoint. Nothing refreshes the
     * delivery after that, so the retry has to find the route by its URL when it is dispatched.
     */
    @Test
    void aRetryFindsItsRouteUnderAnotherIdWhenItIsDue() {
        Route byAddress = new Route("address:http://a", "player's address", SAME_PORT.url(), true);
        deliveries.offer(player, SHA, SIZE, List.of(byAddress), true, 0);
        Exhausted exhausted = assertInstanceOf(Exhausted.class,
                deliveries.status(player, "Steve", "FAILED_DOWNLOAD", SHA, null, 100));
        Pending retry = assertInstanceOf(Pending.class,
                deliveries.resume(player, exhausted.attempt(), SHA, List.of(byAddress), 200));

        assertInstanceOf(NoAction.class, deliveries.refresh(player, SHA, SIZE, List.of(SAME_PORT), 250));
        Send send = assertInstanceOf(Send.class,
                deliveries.dispatch(player, retry.attempt(), SHA, List.of(SAME_PORT), 300));

        assertEquals(SAME_PORT, send.route());
        assertEquals(2, send.sendNumber());
    }

    /** The same when the owner comes back after the route was renamed. */
    @Test
    void theOwnersRetryFindsTheRouteUnderAnotherId() {
        Route byAddress = new Route("address:http://a", "player's address", SAME_PORT.url(), true);
        deliveries.offer(player, SHA, SIZE, List.of(byAddress), true, 0);
        Exhausted exhausted = assertInstanceOf(Exhausted.class,
                deliveries.status(player, "Steve", "FAILED_DOWNLOAD", SHA, null, 100));

        Pending retry = assertInstanceOf(Pending.class,
                deliveries.resume(player, exhausted.attempt(), SHA, List.of(SAME_PORT), 200));

        assertEquals(SAME_PORT, assertInstanceOf(Send.class,
                deliveries.dispatch(player, retry.attempt(), SHA, List.of(SAME_PORT), 300)).route());
    }

    /** A route registered again under its id may have a new URL: the retry goes to the route as it is listed now. */
    @Test
    void aRetryIsSentToTheRouteAsItIsListedNow() {
        Route first = new Route("remote", "magmaguy.com", "https://magmaguy.com/rsp/first", false);
        Route second = new Route("remote", "magmaguy.com", "https://magmaguy.com/rsp/second", false);
        deliveries.offer(player, SHA, SIZE, List.of(first), true, 0);
        Exhausted exhausted = assertInstanceOf(Exhausted.class,
                deliveries.status(player, "Steve", "FAILED_DOWNLOAD", SHA, null, 100));
        Pending retry = assertInstanceOf(Pending.class,
                deliveries.resume(player, exhausted.attempt(), SHA, List.of(first), 200));

        Send send = assertInstanceOf(Send.class,
                deliveries.dispatch(player, retry.attempt(), SHA, List.of(second), 300));

        assertEquals(second, send.route());
    }

    /**
     * Another route shows up and is gone again before anything is sent on it, time after time. That renews
     * nothing: the route that failed still gets only the retries one route is allowed.
     */
    @Test
    void aRouteThatNeverCarriedASendDoesNotRenewTheRetriesOfTheOneThatFailed() {
        deliveries.offer(player, SHA, SIZE, ONLY_A, true, 0);
        Exhausted exhausted = assertInstanceOf(Exhausted.class,
                deliveries.status(player, "Steve", "FAILED_DOWNLOAD", SHA, null, 0));
        deliveries.resume(player, exhausted.attempt(), SHA, ONLY_A, 0);
        int sendsOnA = 1;
        Decision last = null;
        for (int round = 0; round < 12; round++) {
            // B is there when the next step is decided, and gone when it is carried out.
            deliveries.refresh(player, SHA, SIZE, A_AND_B, 0);
            Decision dispatched = deliveries.dispatch(player, deliveries.attempt(player), SHA, ONLY_A, 0);
            if (!(dispatched instanceof Send send)) {
                last = dispatched;
                break;
            }
            assertEquals(A, send.route());
            sendsOnA++;
            last = deliveries.status(player, "Steve", "FAILED_DOWNLOAD", SHA, A_AND_B, 0);
            if (last instanceof Stop) break;
        }
        assertEquals(1 + ClientDeliveries.MAX_SAME_ROUTE_RETRIES, sendsOnA);
    }

    /** The same when the route is away at the moment the owner comes back without an alternate. */
    @Test
    void anOwnerThatComesBackWhileTheRouteIsAwayLeavesTheRetryOwed() {
        deliveries.offer(player, SHA, SIZE, List.of(SAME_PORT), true, 0);
        Exhausted exhausted = assertInstanceOf(Exhausted.class,
                deliveries.status(player, "Steve", "FAILED_DOWNLOAD", SHA, null, 100));

        assertInstanceOf(NoAction.class, deliveries.resume(player, exhausted.attempt(), SHA, List.of(), 200));

        Pending retry = assertInstanceOf(Pending.class,
                deliveries.refresh(player, SHA, SIZE, List.of(SAME_PORT), 300));
        assertEquals(SAME_PORT, assertInstanceOf(Send.class,
                deliveries.dispatch(player, retry.attempt(), SHA, List.of(SAME_PORT), 400)).route());
    }

    /** A route that keeps coming and going does not buy more than the retries one route is allowed. */
    @Test
    void anOwedRetryIsStillBounded() {
        deliveries.offer(player, SHA, SIZE, List.of(SAME_PORT), true, 0);
        Exhausted exhausted = assertInstanceOf(Exhausted.class,
                deliveries.status(player, "Steve", "FAILED_DOWNLOAD", SHA, null, 100));
        Decision next = deliveries.resume(player, exhausted.attempt(), SHA, List.of(SAME_PORT), 200);
        int sends = 1;
        for (int round = 0; round < 12; round++) {
            if (!(next instanceof Pending pending)) break;
            // Away when due, back afterwards, then the retry itself fails.
            assertInstanceOf(NoAction.class, deliveries.dispatch(player, pending.attempt(), SHA, List.of(), 0));
            Pending back = assertInstanceOf(Pending.class, deliveries.refresh(player, SHA, SIZE, List.of(SAME_PORT), 0));
            assertInstanceOf(Send.class, deliveries.dispatch(player, back.attempt(), SHA, List.of(SAME_PORT), 0));
            sends++;
            next = deliveries.status(player, "Steve", "FAILED_DOWNLOAD", SHA, List.of(SAME_PORT), 0);
        }
        assertInstanceOf(Stop.class, next);
        assertEquals(1 + ClientDeliveries.MAX_SAME_ROUTE_RETRIES, sends);
        assertInstanceOf(NoAction.class, deliveries.refresh(player, SHA, SIZE, List.of(SAME_PORT), 0),
                "nothing is owed after giving up");
    }

    @Test
    void f2_theOwnersLateContinuationSendsNothingOnceTheDeliveryMovedOn() {
        for (String outcome : new String[]{"SUCCESSFULLY_LOADED", "DECLINED", "FAILED_RELOAD"}) {
            for (boolean remoteReady : new boolean[]{true, false}) {
                ClientDeliveries fresh = new ClientDeliveries();
                fresh.offer(player, SHA, SIZE, List.of(SAME_PORT), true, 0);
                Exhausted exhausted = assertInstanceOf(Exhausted.class,
                        fresh.status(player, "Steve", "FAILED_DOWNLOAD", SHA, null, 100));
                Pending pending = assertInstanceOf(Pending.class,
                        fresh.offer(player, SHA, SIZE, List.of(SAME_PORT, PROXY), true, 200));
                assertEquals(PROXY, assertInstanceOf(Send.class,
                        fresh.dispatch(player, pending.attempt(), SHA, List.of(SAME_PORT, PROXY), 300)).route());
                if (!outcome.equals("DECLINED")) {
                    fresh.status(player, "Steve", "ACCEPTED", SHA, null, 400);
                    fresh.status(player, "Steve", "DOWNLOADED", SHA, null, 500);
                }
                fresh.status(player, "Steve", outcome, SHA, null, 600);
                List<Route> after = remoteReady ? List.of(SAME_PORT, PROXY, REMOTE) : List.of(SAME_PORT, PROXY);
                assertInstanceOf(NoAction.class, fresh.resume(player, exhausted.attempt(), SHA, after, 700),
                        outcome + (remoteReady ? ", remote ready" : ", remote failed"));
            }
        }
    }

    /**
     * F1c: two players on self-hosting only. The first fails and has magmaguy.com registered; the second fails
     * afterwards, when there is nothing left to prepare. Its fallback is chosen from the routes as they are now.
     */
    @Test
    void f1c_aFallbackIsChosenFromTheRoutesAsTheyAreWhenTheClientFails() {
        offer(List.of(SAME_PORT));
        // The state machine is handed the current routes with the failure: magmaguy.com was registered since.
        Pending pending = assertInstanceOf(Pending.class, status("FAILED_DOWNLOAD", List.of(SAME_PORT, REMOTE)));
        assertEquals(REMOTE, assertInstanceOf(Send.class, dispatch(pending, List.of(SAME_PORT, REMOTE))).route());

        // The same when the route turns up while the owner is coming back from an exhaustion.
        ClientDeliveries fresh = new ClientDeliveries();
        fresh.offer(player, SHA, SIZE, List.of(SAME_PORT), true, 0);
        Exhausted exhausted = assertInstanceOf(Exhausted.class,
                fresh.status(player, "Steve", "FAILED_DOWNLOAD", SHA, List.of(SAME_PORT), 100));
        Pending resumed = assertInstanceOf(Pending.class,
                fresh.resume(player, exhausted.attempt(), SHA, List.of(SAME_PORT, REMOTE), 200));
        assertEquals(REMOTE, assertInstanceOf(Send.class,
                fresh.dispatch(player, resumed.attempt(), SHA, List.of(SAME_PORT, REMOTE), 300)).route());
    }

    /** F1a/F1b at the state machine: a refresh reaches a session that has the pack on its way, without a push. */
    @Test
    void f1_aRefreshedRouteIsWhatADownloadInProgressFallsBackOn() {
        offer(List.of(REMOTE));
        status("ACCEPTED", null);
        assertInstanceOf(NoAction.class, deliveries.refresh(player, SHA, SIZE, List.of(REMOTE, PROXY), now += 10));
        Pending pending = assertInstanceOf(Pending.class, status("FAILED_DOWNLOAD", null));
        assertEquals(PROXY, assertInstanceOf(Send.class, dispatch(pending, null)).route());
    }

    /** F1: a refresh is what a session waiting for a route was waiting for. */
    @Test
    void f1_aRefreshWakesASessionWaitingForARoute() {
        offer(List.of(SAME_PORT));
        assertInstanceOf(Exhausted.class, status("FAILED_DOWNLOAD", null));
        Pending pending = assertInstanceOf(Pending.class,
                deliveries.refresh(player, SHA, SIZE, List.of(SAME_PORT, PROXY), now += 10));
        assertEquals(PROXY, assertInstanceOf(Send.class, dispatch(pending, List.of(SAME_PORT, PROXY))).route());
    }

    // ------------------------------------------------------------------
    // The related follow-ups
    // ------------------------------------------------------------------

    @Test
    void anAutomaticOfferDuringAnAcceptedRetryOfAFailedRouteSendsNothing() {
        offer(List.of(SAME_PORT));
        Exhausted exhausted = assertInstanceOf(Exhausted.class, status("FAILED_DOWNLOAD", null));
        Pending retry = assertInstanceOf(Pending.class, resume(exhausted, List.of(SAME_PORT)));
        assertEquals(SAME_PORT, assertInstanceOf(Send.class, dispatch(retry, null)).route());
        status("ACCEPTED", null);
        assertInstanceOf(NoAction.class, offer(List.of(SAME_PORT)));
        assertEquals(2, deliveries.stats().get(0).offered());
    }

    @Test
    void aLateDiscardedAfterADeclineSendsNothing() {
        offer(List.of(SAME_PORT));
        status("DECLINED", null);
        assertInstanceOf(NoAction.class, status("DISCARDED", null));
    }

    @Test
    void aLateAcceptedAfterSuccessDoesNotRestartStallTracking() {
        offer(List.of(SAME_PORT));
        status("ACCEPTED", null);
        status("DOWNLOADED", null);
        status("SUCCESSFULLY_LOADED", null);
        status("ACCEPTED", null);
        assertTrue(deliveries.downloading().isEmpty());
        assertEquals(Phase.LOADED, deliveries.phase(player));
    }

    @Test
    void aRepeatedAcceptedDoesNotRestartTheStallClock() {
        deliveries.offer(player, SHA, SIZE, List.of(REMOTE, SAME_PORT), true, 0);
        deliveries.status(player, "Steve", "ACCEPTED", SHA, null, 1_000L);
        long limit = 60_000L + SIZE * 1000L / (40L * 1024L);
        deliveries.status(player, "Steve", "ACCEPTED", SHA, null, 1_000L + limit - 10);
        assertInstanceOf(Pending.class, deliveries.tick(player, "Steve", SHA, null, 1_000L + limit + 1, false, false));
    }

    // ------------------------------------------------------------------
    // Behaviour kept from before
    // ------------------------------------------------------------------

    @Test
    void aFailedDownloadMovesTheClientToTheNextRoute() {
        Send first = assertInstanceOf(Send.class, offer(List.of(SAME_PORT, REMOTE)));
        assertEquals(SAME_PORT, first.route());
        status("ACCEPTED", null);
        Pending pending = assertInstanceOf(Pending.class, status("FAILED_DOWNLOAD", null));
        Send second = assertInstanceOf(Send.class, dispatch(pending, null));
        assertEquals(REMOTE, second.route(), "the alternate route carries the same pack");
        assertEquals(2, second.sendNumber());
        status("ACCEPTED", null);
        status("DOWNLOADED", null);
        assertInstanceOf(NoAction.class, status("SUCCESSFULLY_LOADED", null));
        assertEquals(1, deliveries.stats().get(0).failed());
        assertEquals(1, deliveries.stats().get(1).loaded());
    }

    @Test
    void anInvalidUrlAlsoSwitchesRouteInsteadOfGivingUp() {
        offer(List.of(SAME_PORT, REMOTE));
        assertEquals(REMOTE, assertInstanceOf(Send.class, dispatch(status("INVALID_URL", null), null)).route());
    }

    @Test
    void theOnlyRouteAsksForAnAlternateThenRetriesABoundedNumberOfTimes() {
        offer(List.of(REMOTE));
        Exhausted exhausted = assertInstanceOf(Exhausted.class, status("FAILED_DOWNLOAD", null));
        // The owner had no other route to add.
        assertInstanceOf(Send.class, dispatch(resume(exhausted, List.of(REMOTE)), null));
        assertInstanceOf(Send.class, dispatch(status("FAILED_DOWNLOAD", null), null));
        Stop stop = assertInstanceOf(Stop.class, status("FAILED_DOWNLOAD", null));
        assertTrue(stop.warn());
        assertEquals(Phase.GAVE_UP, deliveries.phase(player));
        assertEquals(3, deliveries.stats().get(0).offered(), "one send and two retries, as before");
    }

    @Test
    void anAlternatePreparedAfterExhaustionIsUsedAndKeepsTheFailureHistory() {
        offer(List.of(SAME_PORT));
        Exhausted exhausted = assertInstanceOf(Exhausted.class, status("FAILED_DOWNLOAD", null));
        Send send = assertInstanceOf(Send.class, dispatch(resume(exhausted, List.of(SAME_PORT, REMOTE)), null));
        assertEquals(REMOTE, send.route(), "the route that already failed for this client is skipped");
    }

    @Test
    void aDeclineIsNotOfferedAgainForTheSamePack() {
        offer(List.of(SAME_PORT, REMOTE));
        Stop stop = assertInstanceOf(Stop.class, status("DECLINED", null));
        assertFalse(stop.warn());
        assertInstanceOf(Stop.class, offer(List.of(SAME_PORT, REMOTE)));
        // A different pack is a new question for the player.
        assertInstanceOf(Send.class, deliveries.offer(player, "b".repeat(40), SIZE, List.of(SAME_PORT), true, 6_000L));
    }

    @Test
    void aDeclineIsForgottenWhenThePlayerLeaves() {
        offer(List.of(REMOTE));
        status("DECLINED", null);
        deliveries.forget(player);
        assertInstanceOf(Send.class, offer(List.of(REMOTE)));
    }

    @Test
    void aReloadFailureIsNotAnsweredWithAnotherDownload() {
        offer(List.of(SAME_PORT, REMOTE));
        status("ACCEPTED", null);
        status("DOWNLOADED", null);
        Stop stop = assertInstanceOf(Stop.class, status("FAILED_RELOAD", null));
        assertTrue(stop.warn());
        assertInstanceOf(Stop.class, offer(List.of(SAME_PORT, REMOTE)), "the same bytes would fail the same way");
    }

    @Test
    void aPackAlreadyLoadedOrOnItsWayIsNotSentTwice() {
        offer(List.of(SAME_PORT, REMOTE));
        assertInstanceOf(NoAction.class, offer(List.of(SAME_PORT, REMOTE)));
        status("ACCEPTED", null);
        status("DOWNLOADED", null);
        status("SUCCESSFULLY_LOADED", null);
        assertInstanceOf(NoAction.class, offer(List.of(SAME_PORT, REMOTE)));
        assertEquals(1, deliveries.stats().get(0).offered());
        // A rebuilt pack is sent.
        assertInstanceOf(Send.class, deliveries.offer(player, "c".repeat(40), SIZE, List.of(SAME_PORT), true, now += 10));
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
        for (String reached : new String[]{"OFFERED", "ACCEPTED"}) {
            ClientDeliveries fresh = new ClientDeliveries();
            assertInstanceOf(Send.class, fresh.offer(player, SHA, SIZE, List.of(byAddress), true, 0), reached);
            if (!reached.equals("OFFERED")) fresh.status(player, "Steve", "ACCEPTED", SHA, null, 10L);

            assertInstanceOf(NoAction.class,
                    fresh.offer(player, SHA, SIZE, List.of(SAME_PORT, REMOTE), true, 100L), reached);

            Pending next = assertInstanceOf(Pending.class,
                    fresh.status(player, "Steve", "FAILED_DOWNLOAD", SHA, null, 200L), reached);
            assertEquals(REMOTE, assertInstanceOf(Send.class,
                    fresh.dispatch(player, next.attempt(), SHA, null, 300L)).route(), reached);
        }
    }

    /** A route that failed has failed whatever it is called: its URL is not sent again as if it were new. */
    @Test
    void aUrlThatFailedIsNotTriedAgainUnderAnotherRouteId() {
        Route byAddress = new Route("address:http://a", "player's address", SAME_PORT.url(), true);
        assertInstanceOf(Send.class, offer(List.of(byAddress)));
        assertInstanceOf(Exhausted.class, status("FAILED_DOWNLOAD", null));

        // The server's own address is confirmed afterwards: the same URL under another id, and a second route.
        Pending next = assertInstanceOf(Pending.class, offer(List.of(SAME_PORT, REMOTE)));
        assertEquals(REMOTE, assertInstanceOf(Send.class, dispatch(next, null)).route());

        // Two names for one URL in the same list fail together too.
        ClientDeliveries both = new ClientDeliveries();
        assertEquals(SAME_PORT, assertInstanceOf(Send.class,
                both.offer(player, SHA, SIZE, List.of(SAME_PORT, byAddress, REMOTE), true, 0)).route());
        Pending moved = assertInstanceOf(Pending.class, both.status(player, "Steve", "FAILED_DOWNLOAD", SHA, null, 100L));
        assertEquals(REMOTE, assertInstanceOf(Send.class, both.dispatch(player, moved.attempt(), SHA, null, 200L)).route());
    }

    /** A route that turns up while a download is in progress is there to fall back on when that download fails. */
    @Test
    void aRouteAddedDuringADownloadIsUsedWhenThatDownloadFails() {
        assertInstanceOf(Send.class, offer(List.of(SAME_PORT)));
        assertInstanceOf(NoAction.class, offer(List.of(SAME_PORT, REMOTE)));
        assertEquals(REMOTE, assertInstanceOf(Send.class, dispatch(status("FAILED_DOWNLOAD", null), null)).route());
    }

    @Test
    void aRouteThatDisappearedIsReplacedForADownloadInProgress() {
        offer(List.of(SAME_PORT, REMOTE));
        Send send = assertInstanceOf(Send.class, offer(List.of(REMOTE)));
        assertEquals(REMOTE, send.route());
        // A refresh never pushes: the download in progress is left alone.
        ClientDeliveries fresh = new ClientDeliveries();
        fresh.offer(player, SHA, SIZE, List.of(SAME_PORT, REMOTE), true, 0);
        assertInstanceOf(NoAction.class, fresh.refresh(player, SHA, SIZE, List.of(REMOTE), 10));
    }

    @Test
    void aStalledRemoteDownloadSwitchesOnceAndThenStops() {
        deliveries.offer(player, SHA, SIZE, List.of(REMOTE, SAME_PORT), true, 0);
        deliveries.status(player, "Steve", "ACCEPTED", SHA, null, 1_000L);
        long limit = 60_000L + SIZE * 1000L / (40L * 1024L);
        assertInstanceOf(NoAction.class, deliveries.tick(player, "Steve", SHA, null, 1_000L + limit - 1, false, false));
        Pending pending = assertInstanceOf(Pending.class,
                deliveries.tick(player, "Steve", SHA, null, 1_000L + limit + 1, false, false));
        assertTrue(deliveries.downloading().isEmpty(), "stall tracking stops at once");
        Send send = assertInstanceOf(Send.class, deliveries.dispatch(player, pending.attempt(), SHA, null, 1_000L + limit + 2_000));
        assertEquals(SAME_PORT, send.route());
        deliveries.status(player, "Steve", "ACCEPTED", SHA, null, 2_000_000L);
        // Bytes are moving: not stalled however long it takes.
        assertInstanceOf(NoAction.class, deliveries.tick(player, "Steve", SHA, null, 9_000_000L, true, false));
        // The download broke off and nothing followed.
        assertInstanceOf(NoAction.class, deliveries.tick(player, "Steve", SHA, null, 9_010_000L, false, true));
        assertInstanceOf(Stop.class, deliveries.tick(player, "Steve", SHA, null, 9_010_000L + 46_000L, false, true));
    }

    /** The 45 seconds used to count from the moment the player accepted, so a long download that broke off had none. */
    @Test
    void aBrokenOffDownloadGetsItsGraceFromTheBreak() {
        deliveries.offer(player, SHA, SIZE, List.of(SAME_PORT, REMOTE), true, 0);
        deliveries.status(player, "Steve", "ACCEPTED", SHA, null, 1_000L);
        assertInstanceOf(NoAction.class, deliveries.tick(player, "Steve", SHA, null, 300_000L, true, false));
        assertInstanceOf(NoAction.class, deliveries.tick(player, "Steve", SHA, null, 305_000L, false, true));
        assertInstanceOf(NoAction.class, deliveries.tick(player, "Steve", SHA, null, 349_000L, false, true));
        // The client reconnected: a second break starts a new grace.
        assertInstanceOf(NoAction.class, deliveries.tick(player, "Steve", SHA, null, 351_000L, true, true));
        assertInstanceOf(NoAction.class, deliveries.tick(player, "Steve", SHA, null, 400_000L, false, true));
        assertInstanceOf(NoAction.class, deliveries.tick(player, "Steve", SHA, null, 445_000L, false, true));
        assertInstanceOf(Pending.class, deliveries.tick(player, "Steve", SHA, null, 446_000L, false, true));
    }

    @Test
    void aPromptLeftUnansweredIsNeverAStall() {
        offer(List.of(REMOTE));
        assertInstanceOf(NoAction.class, deliveries.tick(player, "Steve", SHA, null, 86_400_000L, false, false));
        assertTrue(deliveries.downloading().isEmpty());
    }

    @Test
    void sendsPerSessionAreCapped() {
        List<Route> many = List.of(new Route("1", "r1", "u1", false), new Route("2", "r2", "u2", false),
                new Route("3", "r3", "u3", false), new Route("4", "r4", "u4", false),
                new Route("5", "r5", "u5", false), new Route("6", "r6", "u6", false),
                new Route("7", "r7", "u7", false));
        offer(many);
        Decision last = null;
        int sends = 1;
        for (int index = 0; index < 10; index++) {
            last = status("FAILED_DOWNLOAD", null);
            if (last instanceof Pending pending) {
                assertInstanceOf(Send.class, dispatch(pending, null));
                sends++;
            } else break;
        }
        assertEquals(ClientDeliveries.MAX_SENDS, sends);
        assertInstanceOf(Stop.class, last);
    }

    @Test
    void aDiscardedPackIsResentOnTheSameRouteABoundedNumberOfTimes() {
        offer(List.of(SAME_PORT, REMOTE));
        assertEquals(SAME_PORT, assertInstanceOf(Send.class, dispatch(status("DISCARDED", null), null)).route());
        assertEquals(SAME_PORT, assertInstanceOf(Send.class, dispatch(status("DISCARDED", null), null)).route());
        assertInstanceOf(Stop.class, status("DISCARDED", null));
    }

    @Test
    void aReloadSendsThePackAgainExceptToPlayersWhoDeclined() {
        UUID loaded = UUID.randomUUID();
        UUID refused = UUID.randomUUID();
        deliveries.offer(loaded, SHA, SIZE, List.of(REMOTE), true, 0);
        deliveries.status(loaded, "A", "SUCCESSFULLY_LOADED", SHA, null, 1);
        deliveries.offer(refused, SHA, SIZE, List.of(REMOTE), true, 0);
        deliveries.status(refused, "B", "DECLINED", SHA, null, 1);
        offer(List.of(REMOTE));
        Exhausted exhausted = assertInstanceOf(Exhausted.class, status("FAILED_DOWNLOAD", null));
        dispatch(resume(exhausted, List.of(REMOTE)), null);
        dispatch(status("FAILED_DOWNLOAD", null), null);
        assertInstanceOf(Stop.class, status("FAILED_DOWNLOAD", null));

        deliveries.restart();
        assertInstanceOf(Send.class, deliveries.offer(loaded, SHA, SIZE, List.of(REMOTE), true, 10));
        assertInstanceOf(Stop.class, deliveries.offer(refused, SHA, SIZE, List.of(REMOTE), true, 10));
        assertInstanceOf(Send.class, offer(List.of(REMOTE)));
    }

    @Test
    void aReplacedPackDropsTheOldDeliveryAndEverythingPendingForIt() {
        offer(List.of(SAME_PORT, REMOTE));
        Pending pending = assertInstanceOf(Pending.class, status("FAILED_DOWNLOAD", null));
        String next = "b".repeat(40);
        // The new pack has no route for this player yet: the old delivery's resend must not go out with the
        // new pack's hash, and its stall check must not fire.
        assertInstanceOf(NoAction.class,
                deliveries.dispatch(player, pending.attempt(), next, List.of(), now += 2_000));
        assertNull(deliveries.phase(player));
        assertInstanceOf(Send.class, deliveries.offer(player, next, SIZE, List.of(REMOTE), true, now += 10));
    }

    @Test
    void statusForAnUnknownPlayerDoesNothing() {
        assertInstanceOf(NoAction.class, status("FAILED_DOWNLOAD", null));
    }
}

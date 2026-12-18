package com.magmaguy.resourcepackmanager.autohost;

import com.magmaguy.resourcepackmanager.http.delivery.HostPort;
import com.magmaguy.resourcepackmanager.http.delivery.PlayerHostRoutes;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** Which waiting standalone players a finished address check sends the pack to. */
class AddressCheckWakeTest {

    private static final HostPort LAN = HostPort.parse("192.168.1.20", 25565);
    private static final HostPort OTHER = HostPort.parse("192.168.1.30", 25565);

    @Test
    void aTrustedAddressWakesTheWaitingPlayersWhoConnectedThroughIt() {
        UUID waitingHere = UUID.randomUUID();
        UUID waitingElsewhere = UUID.randomUUID();
        UUID servedHere = UUID.randomUUID();
        Map<UUID, HostPort> hosts = Map.of(waitingHere, LAN, waitingElsewhere, OTHER, servedHere, LAN);

        List<UUID> woken = AutoHost.playersToWake(
                new PlayerHostRoutes.Entry(LAN, PlayerHostRoutes.Trust.TRUSTED, "", 0L),
                Set.of(waitingHere, waitingElsewhere), hosts);

        assertEquals(List.of(waitingHere), woken);
    }

    @Test
    void anUntrustedAddressWakesNobody() {
        UUID waiting = UUID.randomUUID();

        assertEquals(List.of(), AutoHost.playersToWake(
                new PlayerHostRoutes.Entry(LAN, PlayerHostRoutes.Trust.UNTRUSTED, "", 0L),
                Set.of(waiting), Map.of(waiting, LAN)));
    }
}

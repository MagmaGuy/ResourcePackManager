package com.magmaguy.resourcepackmanager.autohost;

import com.magmaguy.resourcepackmanager.http.delivery.HostPort;
import com.magmaguy.resourcepackmanager.http.delivery.PlayerHostRoutes;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** Which standalone players a finished address check is a route for. */
class AddressCheckWakeTest {

    private static final HostPort LAN = HostPort.parse("192.168.1.20", 25565);
    private static final HostPort OTHER = HostPort.parse("192.168.1.30", 25565);

    @Test
    void aTrustedAddressReachesEveryPlayerWhoConnectedThroughIt() {
        UUID waitingHere = UUID.randomUUID();
        UUID waitingElsewhere = UUID.randomUUID();
        UUID servedHere = UUID.randomUUID();
        Map<UUID, HostPort> hosts = Map.of(waitingHere, LAN, waitingElsewhere, OTHER, servedHere, LAN);

        List<UUID> woken = PlayerAddressWaits.playersAt(
                new PlayerHostRoutes.Entry(LAN, PlayerHostRoutes.Trust.TRUSTED, "", 0L), hosts);

        // A player already receiving the pack on another route gets this one to fall back on.
        assertEquals(Set.of(waitingHere, servedHere), Set.copyOf(woken));
    }

    @Test
    void anUntrustedAddressWakesNobody() {
        UUID waiting = UUID.randomUUID();

        assertEquals(List.of(), PlayerAddressWaits.playersAt(
                new PlayerHostRoutes.Entry(LAN, PlayerHostRoutes.Trust.UNTRUSTED, "", 0L), Map.of(waiting, LAN)));
    }
}

package com.magmaguy.resourcepackmanager.autohost;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Which hosts the self-host port is checked on. Only IP literals and public-shaped names
 * appear, and nothing here resolves a name.
 */
class SelfHostCandidatesTest {

    @Test
    void theAddressTheProxyListsIsTriedAfterTheDetectedOne() {
        // The ticket: auto-detection finds the address outgoing traffic leaves from, the proxy lists the one
        // the host's panel gives the server.
        assertEquals(List.of("203.0.113.50", "198.51.7.20"),
                SelfHostCandidates.hosts(null, "203.0.113.50", "198.51.7.20"));
        assertEquals(List.of("203.0.113.50", "play.example.net"),
                SelfHostCandidates.hosts("", "203.0.113.50", "play.example.net"));
    }

    @Test
    void anAdminSetHostWinsOverEverythingDetectedOrListed() {
        assertEquals(List.of("mc.example.org"), SelfHostCandidates.hosts("mc.example.org", "203.0.113.50", "198.51.7.20"));
        assertEquals(List.of("10.0.0.9"), SelfHostCandidates.hosts(" 10.0.0.9 ", null, "198.51.7.20"),
                "an explicit host is the admin's call, even a private one");
    }

    @Test
    void theListedAddressAloneIsEnoughWhenDetectionFoundNothingPublic() {
        assertEquals(List.of("198.51.7.20"), SelfHostCandidates.hosts(null, null, "198.51.7.20"));
        assertEquals(List.of("198.51.7.20"), SelfHostCandidates.hosts(null, "192.168.1.4", "198.51.7.20"));
    }

    @Test
    void privateLoopbackAndLinkLocalListedHostsAreSkipped() {
        for (String listed : new String[]{"127.0.0.1", "localhost", "10.1.2.3", "172.18.0.3", "192.168.0.10",
                "169.254.3.3", "fd00::1", "fe80::1", "paper", "survival.internal", null, ""}) {
            assertEquals(List.of("203.0.113.50"), SelfHostCandidates.hosts(null, "203.0.113.50", listed), String.valueOf(listed));
        }
        assertEquals(List.of(), SelfHostCandidates.hosts(null, "192.168.1.4", "172.18.0.3"));
        assertEquals(List.of(), SelfHostCandidates.hosts(null, null, null));
    }

    @Test
    void everyHostTheProxiesListedIsTried() {
        assertEquals(List.of("203.0.113.50", "198.51.7.20", "play.example.net"),
                SelfHostCandidates.fromProxies(null, "203.0.113.50",
                        List.of("198.51.7.20", "172.18.0.3", "play.example.net", "203.0.113.50")));
    }

    @Test
    void theSameHostIsCheckedOnce() {
        assertEquals(List.of("198.51.7.20"), SelfHostCandidates.hosts(null, "198.51.7.20", "198.51.7.20"));
        assertEquals(List.of("play.example.net"), SelfHostCandidates.hosts(null, "play.example.net", "PLAY.example.net"));
    }
}

package com.magmaguy.resourcepackmanager.commands;

import com.magmaguy.resourcepackmanager.http.delivery.BackendAddressMessage.ProxyPort;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertTrue;

class NetworkSelfHostHintTest {

    private static String text(List<String> lines) {
        return String.join("\n", lines);
    }

    @Test
    void aBackendWithNoWorkingRouteOfItsOwnIsToldWhatToSetAndWhatToGiveTheHost() {
        String hint = text(NetworkSelfHostHint.lines(null, true, false, ProxyPort.NOT_VERIFIED, 25900, null));
        assertTrue(hint.contains("selfHostExternalHost"), hint);
        assertTrue(hint.contains("public IP"), hint);
        assertTrue(hint.contains("panel"), hint);
        assertTrue(hint.contains("http://<ip>:25900/rspm.zip"), hint);
    }

    @Test
    void theAddressTheProxyListsIsNamedWhenItIsPublic() {
        String hint = text(NetworkSelfHostHint.lines(null, true, false, ProxyPort.UNKNOWN, 25900, "198.51.7.20"));
        assertTrue(hint.contains("198.51.7.20"), hint);
        assertTrue(hint.contains("http://<ip>:25900/rspm.zip"), "the panel's IP is what to set, not a guess: " + hint);
        String privateListed = text(NetworkSelfHostHint.lines(null, true, false, ProxyPort.UNKNOWN, 25900, "172.18.0.3"));
        assertTrue(privateListed.contains("172.18.0.3") && privateListed.contains("private"), privateListed);
    }

    @Test
    void nothingIsSuggestedWhenThePackAlreadyHasARoute() {
        assertTrue(NetworkSelfHostHint.lines(null, false, false, ProxyPort.NOT_VERIFIED, 25900, null).isEmpty(),
                "standalone servers have their own hint");
        assertTrue(NetworkSelfHostHint.lines(null, true, true, ProxyPort.NOT_VERIFIED, 25900, null).isEmpty(),
                "this backend serves the pack itself");
        assertTrue(NetworkSelfHostHint.lines(null, true, false, ProxyPort.VERIFIED, 25900, null).isEmpty(),
                "the proxy serves every player on its own port");
    }

    @Test
    void anAdminWhoAlreadySetTheHostIsGivenTheLinkToCheck() {
        String hint = text(NetworkSelfHostHint.lines("198.51.7.20", true, false, ProxyPort.NOT_VERIFIED, 25900, null));
        assertTrue(hint.contains("http://198.51.7.20:25900/rspm.zip"), hint);
        assertTrue(!hint.contains("Set selfHostExternalHost"), hint);
    }

    @Test
    void withoutAPackServerThereIsNoPortToName() {
        String hint = text(NetworkSelfHostHint.lines(null, true, false, ProxyPort.NOT_VERIFIED, -1, null));
        assertTrue(hint.contains("selfHostExternalHost"), hint);
        assertTrue(hint.contains("selfHostPort"), hint);
    }
}

package com.magmaguy.resourcepackmanager.autohost;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Java hosting preferences and the separate network-owned HTTP lifetime. */
class AutoHostRoutingTest {
    private static final boolean[] BOOLS = {false, true};

    @Test
    void forceWinsRegardlessOfPreferenceOrEnablement() {
        for (boolean prefer : BOOLS)
            for (boolean enabled : BOOLS)
                assertEquals(AutoHost.JavaHostingRoute.FORCED_SELF_HOST,
                        AutoHost.resolveJavaHostingRoute(true, prefer, enabled, true));
    }

    @Test
    void preferenceRequiresSelfHostingToBeEnabled() {
        assertEquals(AutoHost.JavaHostingRoute.SELF_HOST_FIRST,
                AutoHost.resolveJavaHostingRoute(false, true, true, true));
        assertEquals(AutoHost.JavaHostingRoute.REMOTE,
                AutoHost.resolveJavaHostingRoute(false, false, true, true));
        assertEquals(AutoHost.JavaHostingRoute.REMOTE,
                AutoHost.resolveJavaHostingRoute(false, true, false, true));
        assertEquals(AutoHost.JavaHostingRoute.REMOTE,
                AutoHost.resolveJavaHostingRoute(false, false, false, true));
    }

    @Test
    void noUploadOverridesBothPreferencesWithoutDisablingProxyOffersOrForcedHosting() {
        for (boolean prefer : BOOLS) {
            for (boolean self : BOOLS) {
                assertEquals(AutoHost.JavaHostingRoute.LOCAL_ONLY,
                        AutoHost.resolveJavaHostingRoute(false, prefer, self, false));
                assertEquals(AutoHost.JavaHostingRoute.FORCED_SELF_HOST,
                        AutoHost.resolveJavaHostingRoute(true, prefer, self, false));
            }
        }
        assertTrue(AutoHost.acceptsProxyRoutes(true, false));
        assertFalse(AutoHost.shouldCloseServerOnTeardown(true));
    }

    @Test
    void onlyRemoteCapableRoutesCanReuseOrRegisterForFailedClients() {
        assertTrue(AutoHost.JavaHostingRoute.REMOTE.allowsRemote());
        assertTrue(AutoHost.JavaHostingRoute.SELF_HOST_FIRST.allowsRemote());
        assertFalse(AutoHost.JavaHostingRoute.LOCAL_ONLY.allowsRemote());
        assertFalse(AutoHost.JavaHostingRoute.FORCED_SELF_HOST.allowsRemote());
    }

    @Test
    void configuredAddressMustStillPassLocalDownloadWhenOutsideChecksAreOff() {
        String address = "https://packs.example.org/rspm.zip";
        assertTrue(AutoHost.locallyCheckedRoute("selfHostExternalUrl", address, null).accepted());
        var failed = AutoHost.locallyCheckedRoute("selfHostExternalUrl", address, "pack mismatch");
        assertFalse(failed.accepted());
        assertFalse(failed.provenFromHere());
        assertTrue(failed.note().contains("pack mismatch"));
    }

    @Test
    void theMinecraftPortServesPacksOnlyWhereAutomaticSelfHostingIsAllowed() {
        // (samePortHosting, networkModeActive, selfHostEnabled, selfHostForce)
        assertTrue(AutoHost.shouldHostOnGamePort(true, false, true, false));
        assertFalse(AutoHost.shouldHostOnGamePort(true, false, false, false),
                "selfHostEnabled: false opts out of every self-hosted route, the Minecraft port included");
        assertFalse(AutoHost.shouldHostOnGamePort(true, false, true, true),
                "forced self-hosting uses its one fixed address and checks no player addresses");
        assertFalse(AutoHost.shouldHostOnGamePort(true, false, false, true));
        assertFalse(AutoHost.shouldHostOnGamePort(false, false, true, false));
        assertFalse(AutoHost.shouldHostOnGamePort(true, true, true, false), "behind a proxy the proxy does this");
    }

    @Test
    void proxyOffersAreKeptOnlyWhereThisBackendSendsJavaPacks() {
        // Exactly where PlayerManager, whose quit handler drops them, is registered.
        assertFalse(AutoHost.acceptsProxyRoutes(false, false),
                "with Java delivery off nothing would ever remove a stored offer");
        assertTrue(AutoHost.acceptsProxyRoutes(true, false));
        assertTrue(AutoHost.acceptsProxyRoutes(false, true));
    }

    @Test
    void teardownClosesTheServerOnlyOutsideNetworkMode() {
        assertTrue(AutoHost.shouldCloseServerOnTeardown(false),
                "Standalone teardown must release the speculative HTTP listener");
        assertFalse(AutoHost.shouldCloseServerOnTeardown(true),
                "The proxy-facing bedrock.zip and mappings.json endpoints must survive a failed Java probe");
    }

    @Test
    void theMinecraftPortRouteFollowsTheCurrentPacksPath() {
        assertEquals("http://203.0.113.5:25565/rspm-pack/new.zip",
                AutoHost.samePortUrl("http://203.0.113.5:25565/rspm-pack/old.zip", "/rspm-pack/new.zip"));
        assertEquals("http://[2001:db8::1]:25565/rspm-pack/new.zip",
                AutoHost.samePortUrl("http://[2001:db8::1]:25565/rspm-pack/old.zip", "/rspm-pack/new.zip"));
        assertEquals(null, AutoHost.samePortUrl("not a url", "/rspm-pack/new.zip"));
    }
}

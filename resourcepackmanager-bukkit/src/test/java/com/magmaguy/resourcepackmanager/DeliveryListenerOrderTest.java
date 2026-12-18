package com.magmaguy.resourcepackmanager;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The saved pack is published at the end of {@code onEnable}, while MagmaCore still waits for other plugins. A
 * client's report on that pack is only acted on if the delivery listeners are registered by then; a delivery whose
 * failure nobody heard is never retried (PackDeliveryTest shows both halves). No test server can enable the plugin
 * here, so this reads the order from the source.
 */
final class DeliveryListenerOrderTest {
    private static final Path SOURCE = Path.of("src", "main", "java", "com", "magmaguy", "resourcepackmanager",
            "ResourcePackManager.java");

    @Test
    void deliveryListenersAreRegisteredBeforeTheSavedPackIsPublished() throws Exception {
        String source = Files.readString(SOURCE, StandardCharsets.UTF_8);
        String enable = source.substring(source.indexOf("public void onEnable()"), source.indexOf("public void onLoad()"));

        int register = enable.indexOf("registerDeliveryListeners();");
        int configuration = enable.indexOf("new DefaultConfig();");
        int initialization = enable.indexOf("NightbreakPluginBootstrap.startInitialization(");
        int publication = enable.indexOf("Mix.publishVerifiedExistingMixAsync();");

        assertTrue(configuration >= 0 && register > configuration, "the listeners need the configuration");
        assertTrue(initialization > register, "before MagmaCore starts waiting for other plugins");
        assertTrue(publication > register, "before the saved pack is published");
    }

    @Test
    void deliveryListenersAreRegisteredInOnePlace() throws Exception {
        String source = Files.readString(SOURCE, StandardCharsets.UTF_8);

        assertEquals(1, count(source, "new PlayerManager()"));
        assertEquals(1, count(source, "LoginHostListener()"));
        assertEquals(2, count(source, "registerDeliveryListeners()"), "its declaration and its one call");
    }

    /**
     * Behind a proxy the offer to serve a player's pack arrives as a plugin message when the player connects. A
     * proxy that already holds the pack sends it once, so a channel registered after the wait for other plugins
     * missed it for good.
     */
    @Test
    void theProxyChannelIsListenedToFromTheSameMoment() throws Exception {
        String source = Files.readString(SOURCE, StandardCharsets.UTF_8);
        int declaration = source.indexOf("private void registerDeliveryListeners()");
        String body = source.substring(declaration, source.indexOf("public void onLoad()"));

        int channel = body.indexOf("NetworkKeyProvisioning.register();");
        assertTrue(channel >= 0, "registered with the delivery listeners");
        assertTrue(channel < body.indexOf("DefaultConfig.isAutoHost()"),
                "whatever the hosting settings are: the key also links the Bedrock side");
        assertEquals(1, count(source, "NetworkKeyProvisioning.register()"), "and nowhere else");
    }

    private static int count(String text, String part) {
        int count = 0;
        for (int at = text.indexOf(part); at >= 0; at = text.indexOf(part, at + 1)) count++;
        return count;
    }
}

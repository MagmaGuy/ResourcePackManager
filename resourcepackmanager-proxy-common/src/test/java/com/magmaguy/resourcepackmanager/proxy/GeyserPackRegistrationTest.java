package com.magmaguy.resourcepackmanager.proxy;

import org.geysermc.geyser.api.pack.PackCodec;
import org.geysermc.geyser.api.pack.ResourcePack;
import org.geysermc.geyser.api.pack.ResourcePackManifest;
import org.geysermc.geyser.api.pack.option.ResourcePackOption;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class GeyserPackRegistrationTest {

    private final ResourcePack pack = new StubPack();

    @Test
    void prefersOptionsOverloadWhenBothExist() {
        BothMethods event = new BothMethods();
        assertTrue(GeyserPackRegistration.register(event, pack));
        assertEquals(1, event.optionsCalls);
        assertEquals(0, event.legacyCalls);
        assertArrayEquals(new ResourcePackOption<?>[0], event.lastOptions);
        assertSame(pack, event.lastPack);
    }

    @Test
    void usesOptionsOverloadWhenLegacyMethodIsGone() {
        OptionsOnly event = new OptionsOnly();
        assertTrue(GeyserPackRegistration.register(event, pack));
        assertEquals(1, event.optionsCalls);
        assertSame(pack, event.lastPack);
    }

    @Test
    void fallsBackToLegacyBooleanRegister() {
        LegacyOnly event = new LegacyOnly(true);
        assertTrue(GeyserPackRegistration.register(event, pack));
        assertEquals(1, event.legacyCalls);

        LegacyOnly refused = new LegacyOnly(false);
        assertFalse(GeyserPackRegistration.register(refused, pack));
    }

    @Test
    void rethrowsFailureFromOptionsOverload() {
        OptionsOnly event = new OptionsOnly();
        event.fail = new IllegalArgumentException("pack rejected");
        IllegalArgumentException thrown = assertThrows(IllegalArgumentException.class,
                () -> GeyserPackRegistration.register(event, pack));
        assertEquals("pack rejected", thrown.getMessage());
    }

    public static final class BothMethods {
        int optionsCalls;
        int legacyCalls;
        ResourcePack lastPack;
        ResourcePackOption<?>[] lastOptions;

        public void register(ResourcePack pack, ResourcePackOption<?>... options) {
            optionsCalls++;
            lastPack = pack;
            lastOptions = options;
        }

        public boolean register(ResourcePack pack) {
            legacyCalls++;
            lastPack = pack;
            return true;
        }
    }

    public static final class OptionsOnly {
        int optionsCalls;
        ResourcePack lastPack;
        RuntimeException fail;

        public void register(ResourcePack pack, ResourcePackOption<?>... options) {
            if (fail != null) throw fail;
            optionsCalls++;
            lastPack = pack;
        }
    }

    public static final class LegacyOnly {
        private final boolean accepted;
        int legacyCalls;

        LegacyOnly(boolean accepted) {
            this.accepted = accepted;
        }

        public boolean register(ResourcePack pack) {
            legacyCalls++;
            return accepted;
        }
    }

    private static final class StubPack implements ResourcePack {
        @Override
        public PackCodec codec() {
            return null;
        }

        @Override
        public ResourcePackManifest manifest() {
            return null;
        }

        @Override
        public String contentKey() {
            return null;
        }
    }
}

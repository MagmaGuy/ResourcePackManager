package com.magmaguy.resourcepackmanager.proxy;

import com.magmaguy.resourcepackmanager.bridge.ReleaseSignature;
import com.magmaguy.resourcepackmanager.bridge.UniversalPluginJarInspector;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.security.PublicKey;
import java.util.HashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/** What counts as a signed release of ResourcePackManager, and what does not. */
class ReleaseSignatureTest {
    @TempDir
    Path temp;
    private Path jar;

    @BeforeEach
    void buildJar() throws Exception {
        jar = NetworkSyncFeatureTest.makeUniversal(temp.resolve("ResourcePackManager.jar"), "2.3.0", "content");
    }

    @Test
    void aSignedJarIsAcceptedAndStaysAWorkingJar() throws Exception {
        TestRelease.signed(jar);
        ReleaseSignature.Signed signed = ReleaseSignature.verify(jar, TestRelease.KEYS);
        assertEquals("2.3.0", signed.version());
        assertEquals(UniversalPluginJarInspector.sha256(jar), signed.sha256());
        assertEquals("2.3.0", UniversalPluginJarInspector.inspect(jar).version());
    }

    /** Made with the release tool's own signing code, which shares none with the plugin. */
    @Test
    void theReleaseToolsSignatureIsUnderstood() throws Exception {
        Path signed = temp.resolve("signed.jar");
        try (var input = getClass().getResourceAsStream("/release-signature/signed.jar");
             var keys = getClass().getResourceAsStream("/release-signature/throwaway-keys.txt")) {
            Files.copy(input, signed);
            Map<String, PublicKey> throwaway =
                    ReleaseSignature.parseKeys(new String(keys.readAllBytes(), StandardCharsets.UTF_8));
            assertEquals("9.8.7", ReleaseSignature.verify(signed, throwaway).version());
            for (String known : ReleaseSignature.releaseKeys().keySet()) {
                assertFalse(throwaway.containsKey(known), "a throwaway key is in the build");
            }
        }
    }

    @Test
    void theListOfReleaseKeysInThisBuildIsReadable() throws Exception {
        ReleaseSignature.releaseKeys();
    }

    @Test
    void anUnsignedJarIsRefused() throws Exception {
        assertRefused("no release signature", TestRelease.KEYS);
        TestRelease.withComment(jar, "some other comment");
        assertRefused("no release signature", TestRelease.KEYS);
    }

    @Test
    void everyChangedByteIsNoticed() throws Exception {
        TestRelease.signed(jar);
        byte[] signed = Files.readAllBytes(jar);
        int step = Math.max(1, signed.length / 200);
        for (int position = 0; position < signed.length; position += step) assertChangeRefused(signed, position);
        for (int position = signed.length - 260; position < signed.length; position++) assertChangeRefused(signed, position);
    }

    private void assertChangeRefused(byte[] signed, int position) throws Exception {
        byte[] changed = signed.clone();
        changed[position] ^= 1;
        Files.write(jar, changed);
        assertThrows(IOException.class, () -> ReleaseSignature.verify(jar, TestRelease.KEYS), "byte " + position);
    }

    @Test
    void bytesAddedAroundASignedJarAreNoticed() throws Exception {
        TestRelease.signed(jar);
        byte[] signed = Files.readAllBytes(jar);
        byte[] appended = java.util.Arrays.copyOf(signed, signed.length + 1);
        Files.write(jar, appended);
        assertRefused("no release signature", TestRelease.KEYS);
        byte[] prepended = new byte[signed.length + 4];
        System.arraycopy(signed, 0, prepended, 4, signed.length);
        Files.write(jar, prepended);
        assertRefused("changed after it was signed", TestRelease.KEYS);
    }

    @Test
    void aSignatureCannotMoveToAnotherJar() throws Exception {
        TestRelease.signed(jar);
        byte[] signed = Files.readAllBytes(jar);
        int comment = new String(signed, StandardCharsets.ISO_8859_1).lastIndexOf("nightbreak-release-signature-v1");
        Path other = NetworkSyncFeatureTest.makeUniversal(temp.resolve("other.jar"), "2.3.0", "rogue");
        TestRelease.withComment(other, new String(signed, comment, signed.length - comment, StandardCharsets.US_ASCII));
        jar = other;
        assertRefused("changed after it was signed", TestRelease.KEYS);
    }

    @Test
    void anotherKeyIsRefusedAlsoWhenItClaimsToBeAKnownOne() throws Exception {
        KeyPair stranger = TestRelease.newKey();
        TestRelease.signed(jar, ReleaseSignature.PLUGIN, "2.3.0", stranger);
        assertRefused("does not know", TestRelease.KEYS);

        String known = TestRelease.KEYS.keySet().iterator().next();
        String text = new String(Files.readAllBytes(jar), StandardCharsets.ISO_8859_1)
                .replace("key=" + ReleaseSignature.keyId(stranger.getPublic()), "key=" + known);
        Files.write(jar, text.getBytes(StandardCharsets.ISO_8859_1));
        assertRefused("changed after it was signed", TestRelease.KEYS);
    }

    @Test
    void aReleaseOfAnotherPluginIsRefused() throws Exception {
        TestRelease.signed(jar, "EliteMobs", "2.3.0", TestRelease.KEY);
        assertRefused("release of EliteMobs", TestRelease.KEYS);
    }

    @Test
    void aBuildWithoutReleaseKeysAcceptsNothing() throws Exception {
        TestRelease.signed(jar);
        assertRefused("knows no release key", Map.of());
    }

    @Test
    void theSpareKeyIsAsGoodAsTheFirst() throws Exception {
        KeyPair spare = TestRelease.newKey();
        Map<String, PublicKey> both = new HashMap<>(TestRelease.KEYS);
        both.put(ReleaseSignature.keyId(spare.getPublic()), spare.getPublic());
        TestRelease.signed(jar, ReleaseSignature.PLUGIN, "2.3.0", spare);
        assertEquals("2.3.0", ReleaseSignature.verify(jar, both).version());
        assertRefused("does not know", TestRelease.KEYS);
    }

    @Test
    void aDamagedListOfKeysIsAnErrorAndNotAnEmptyList() {
        for (String damaged : new String[]{"release", "release !!!", "release AAAA", "release AAAA extra"}) {
            assertThrows(IOException.class, () -> ReleaseSignature.parseKeys(damaged), damaged);
        }
    }

    private void assertRefused(String reason, Map<String, PublicKey> keys) {
        IOException refusal = assertThrows(IOException.class, () -> ReleaseSignature.verify(jar, keys));
        assertTrue(refusal.getMessage().contains(reason), refusal::getMessage);
    }
}

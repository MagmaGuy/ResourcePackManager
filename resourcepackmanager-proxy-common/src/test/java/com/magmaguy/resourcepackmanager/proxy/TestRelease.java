package com.magmaguy.resourcepackmanager.proxy;

import com.magmaguy.resourcepackmanager.bridge.ReleaseSignature;
import com.magmaguy.resourcepackmanager.bridge.UniversalPluginJarInspector;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.PublicKey;
import java.security.Signature;
import java.util.Base64;
import java.util.Map;

/** Signs jars with a key made for one test run. No build knows it: the tests hand it to the code they test. */
final class TestRelease {
    static final KeyPair KEY = newKey();
    static final Map<String, PublicKey> KEYS = Map.of(ReleaseSignature.keyId(KEY.getPublic()), KEY.getPublic());

    private TestRelease() {
    }

    static KeyPair newKey() {
        try {
            return KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        } catch (java.security.GeneralSecurityException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    static Path signed(Path jar) throws Exception {
        return signed(jar, ReleaseSignature.PLUGIN, UniversalPluginJarInspector.inspect(jar).version(), KEY);
    }

    /** Signs {@code jar} in place. It must not have a ZIP comment yet. */
    static Path signed(Path jar, String plugin, String version, KeyPair key) throws Exception {
        byte[] unsigned = Files.readAllBytes(jar);
        Signature signature = Signature.getInstance("Ed25519");
        signature.initSign(key.getPrivate());
        signature.update(ReleaseSignature.payload(plugin, version, UniversalPluginJarInspector.sha256(jar), unsigned.length));
        return withComment(jar, "nightbreak-release-signature-v1 plugin=" + plugin + " version=" + version
                + " key=" + ReleaseSignature.keyId(key.getPublic())
                + " signature=" + Base64.getEncoder().encodeToString(signature.sign()));
    }

    static Path withComment(Path jar, String comment) throws Exception {
        byte[] unsigned = Files.readAllBytes(jar);
        byte[] text = comment.getBytes(StandardCharsets.US_ASCII);
        ByteBuffer file = ByteBuffer.allocate(unsigned.length + text.length).order(ByteOrder.LITTLE_ENDIAN);
        file.put(unsigned).put(text).putShort(unsigned.length - 2, (short) text.length);
        Files.write(jar, file.array());
        return jar;
    }
}

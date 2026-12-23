package com.magmaguy.resourcepackmanager.bridge;

import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.MessageDigest;
import java.security.PublicKey;
import java.security.Signature;
import java.security.spec.X509EncodedKeySpec;
import java.util.Base64;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The release signature inside a ResourcePackManager jar.
 *
 * <p>It is an Ed25519 signature made with a key that no server holds, and it sits in the ZIP
 * comment at the very end of the jar, so it stays with the file on every download site and in
 * every plugins folder. It covers the plugin's name, the version, and the size and SHA-256 of
 * the jar without that comment, which is every other byte of the file.</p>
 *
 * <p>The keys it is checked against are in {@value #KEYS_RESOURCE} beside this class. The
 * release tool writes signatures and that file.</p>
 */
public final class ReleaseSignature {
    public static final String PLUGIN = "ResourcePackManager";
    static final String KEYS_RESOURCE = "release-keys.txt";

    private static final Pattern COMMENT = Pattern.compile("nightbreak-release-signature-v1"
            + " plugin=([0-9A-Za-z]{1,64}) version=([0-9A-Za-z.+-]{1,64}) key=([0-9a-f]{16})"
            + " signature=([0-9A-Za-z+/]{86}==)");
    private static final int END_RECORD_BYTES = 22;
    private static final int MAX_COMMENT_BYTES = 512;

    private ReleaseSignature() {
    }

    /** What a valid signature vouches for; {@code sha256} is that of the whole file, signature included. */
    public record Signed(String version, String keyId, String sha256) {
    }

    /** The keys this build accepts, by {@link #keyId}. Empty in a build made before the first key existed. */
    public static Map<String, PublicKey> releaseKeys() throws IOException {
        try (InputStream input = ReleaseSignature.class.getResourceAsStream(KEYS_RESOURCE)) {
            if (input == null) throw new IOException("this build has no list of release keys");
            return parseKeys(new String(input.readAllBytes(), StandardCharsets.UTF_8));
        }
    }

    public static Map<String, PublicKey> parseKeys(String text) throws IOException {
        Map<String, PublicKey> keys = new LinkedHashMap<>();
        for (String line : text.lines().map(String::trim).toList()) {
            if (line.isEmpty() || line.startsWith("#")) continue;
            String[] fields = line.split("\\s+");
            if (fields.length != 2) throw new IOException("the list of release keys is damaged");
            try {
                PublicKey key = KeyFactory.getInstance("Ed25519")
                        .generatePublic(new X509EncodedKeySpec(Base64.getDecoder().decode(fields[1])));
                keys.put(keyId(key), key);
            } catch (GeneralSecurityException | IllegalArgumentException damaged) {
                throw new IOException("the list of release keys is damaged", damaged);
            }
        }
        return keys;
    }

    public static String keyId(PublicKey key) {
        return HexFormat.of().formatHex(sha256().digest(key.getEncoded())).substring(0, 16);
    }

    /** The bytes that are signed. */
    public static byte[] payload(String plugin, String version, String unsignedSha256, long unsignedSize) {
        return ("nightbreak-release-v1\nplugin=" + plugin + "\nversion=" + version
                + "\nsha256=" + unsignedSha256 + "\nsize=" + unsignedSize + "\n").getBytes(StandardCharsets.UTF_8);
    }

    /**
     * Checks that one of {@code keys} signed exactly this file as this plugin.
     *
     * @throws IOException when it did not; the message completes "the jar was not installed because ..."
     */
    public static Signed verify(Path jar, Map<String, PublicKey> keys) throws IOException {
        if (keys.isEmpty()) throw new IOException("this proxy runs a test build that knows no release key");
        try (FileChannel file = FileChannel.open(jar)) {
            long size = file.size();
            byte[] tail = new byte[(int) Math.min(size, END_RECORD_BYTES + MAX_COMMENT_BYTES)];
            readFully(file, ByteBuffer.wrap(tail), size - tail.length);
            int commentBytes = commentLength(tail);
            Matcher comment = COMMENT.matcher(new String(
                    tail, tail.length - commentBytes, commentBytes, StandardCharsets.ISO_8859_1));
            if (!comment.matches()) throw new IOException("it has no release signature");
            PublicKey key = keys.get(comment.group(3));
            if (key == null) throw new IOException("it is signed with a key that this proxy does not know");

            // The unsigned jar is the same file with an empty comment: a comment length of zero, and then nothing.
            MessageDigest unsigned = sha256();
            MessageDigest whole = sha256();
            long unsignedSize = size - commentBytes;
            long position = 0;
            ByteBuffer buffer = ByteBuffer.allocate(64 * 1024);
            while (position < unsignedSize - 2) {
                buffer.clear().limit((int) Math.min(buffer.capacity(), unsignedSize - 2 - position));
                readFully(file, buffer, position);
                buffer.flip();
                position += buffer.remaining();
                whole.update(buffer.array(), 0, buffer.limit());
                unsigned.update(buffer.array(), 0, buffer.limit());
            }
            unsigned.update(new byte[2]);
            whole.update(tail, tail.length - commentBytes - 2, commentBytes + 2);

            Signature signature = Signature.getInstance("Ed25519");
            signature.initVerify(key);
            signature.update(payload(comment.group(1), comment.group(2),
                    HexFormat.of().formatHex(unsigned.digest()), unsignedSize));
            if (!signature.verify(Base64.getDecoder().decode(comment.group(4)))) {
                throw new IOException("it was changed after it was signed");
            }
            if (!PLUGIN.equals(comment.group(1))) {
                throw new IOException("it is signed as a release of " + comment.group(1));
            }
            return new Signed(comment.group(2), comment.group(3), HexFormat.of().formatHex(whole.digest()));
        } catch (GeneralSecurityException unverifiable) {
            throw new IOException("its signature cannot be checked: " + unverifiable.getMessage(), unverifiable);
        }
    }

    /** The length of the ZIP comment, found like the JDK finds it: from the end of the file. */
    private static int commentLength(byte[] tail) throws IOException {
        for (int length = 0; length <= tail.length - END_RECORD_BYTES; length++) {
            int record = tail.length - length - END_RECORD_BYTES;
            if (tail[record] == 'P' && tail[record + 1] == 'K' && tail[record + 2] == 5 && tail[record + 3] == 6
                    && ((tail[record + 20] & 0xff) | (tail[record + 21] & 0xff) << 8) == length) return length;
        }
        throw new IOException("it has no release signature");
    }

    private static void readFully(FileChannel file, ByteBuffer target, long position) throws IOException {
        while (target.hasRemaining()) {
            int read = file.read(target, position);
            if (read < 0) throw new EOFException("the file became shorter while it was read");
            position += read;
        }
    }

    private static MessageDigest sha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (GeneralSecurityException impossible) {
            throw new IllegalStateException("SHA-256 is unavailable", impossible);
        }
    }
}

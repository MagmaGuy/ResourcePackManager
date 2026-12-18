package com.magmaguy.resourcepackmanager.bedrock.compact;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import java.io.BufferedOutputStream;
import java.io.Closeable;
import java.io.IOException;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.DigestOutputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Collects the converter's own item geometry and item animations into one file of each kind, and
 * lets items whose geometry or animation is the same share one definition.
 *
 * <p>Without it, each 3D item model gets a {@code models/entity/<model>.geo.json} and an
 * {@code animations/<model>.animation.json} of its own. Thousands of FreeMinecraftModels bones
 * share the same three hold and head animations, and many geometries differ only in their
 * identifier. Two definitions share when everything but the identifier is equal as JSON text: the
 * whole geometry (texture size, bounds, bones, cubes, UVs, locators) or the whole animation body.
 * Each distinct definition is stored once under a content identifier, {@code geometry.s.<id>} or
 * {@code animation.s.<id>}, where {@code <id>} is {@value #ID_LENGTH} characters of a SHA-256 of
 * its format version and body; the caller writes that identifier into its attachable. So what an
 * attachable resolves to is the same as before apart from the name.</p>
 *
 * <p>Content identifiers keep a proxy safe: it merges its backends' files by identifier, and an
 * identifier now means the same body on every backend. They live in namespace {@code s}, apart from
 * the per-model {@code geometry.r.<model>} and {@code animation.r.<model>.<name>} a backend with the
 * setting off writes, so the two never meet. Should two different bodies of one pack ever shorten to
 * the same identifier, the later one keeps its own per-model identifier instead, and a warning says
 * so: a short identifier never joins two bodies.</p>
 *
 * <p>Definitions are streamed to a temporary file as they arrive, so a large pack is never held in
 * memory; only a digest per distinct definition is kept. Each merged file is named after a digest
 * of its bytes, so two servers behind one proxy never overwrite each other's file. Entity bundles
 * from other plugins never pass through here.</p>
 */
public final class ItemAssetSink implements Closeable {
    /** File name prefix of the merged files; the proxy's pack merger recognises it. */
    public static final String MERGED_PREFIX =
            com.magmaguy.resourcepackmanager.mixer.bedrock.BedrockPackMerger.MERGED_ITEM_PREFIX;
    public static final String GEOMETRY_DIR = "models/entity/";
    public static final String GEOMETRY_SUFFIX = ".geo.json";
    public static final String ANIMATION_DIR = "animations/";
    public static final String ANIMATION_SUFFIX = ".animation.json";
    /** Namespace of content identifiers; the per-model identifiers use {@code r}. */
    public static final String CONTENT_NAMESPACE = "s";
    /** Characters of the digest in a content identifier: 48 bits. */
    public static final int ID_LENGTH = 12;
    private static final Gson COMPACT = new GsonBuilder().disableHtmlEscaping().create();

    private final Path packRoot;
    private final Map<String, MergedFile> geometryOutputs = new LinkedHashMap<>();
    private final Map<String, MergedFile> animationOutputs = new LinkedHashMap<>();
    private final List<MergedFile> outputs = new ArrayList<>();
    /** Full digest of a distinct definition to the identifier it is stored under. */
    private final Map<String, String> canonicalGeometry = new HashMap<>();
    private final Map<String, String> canonicalAnimation = new HashMap<>();
    /** Content identifier to the full digest of the body it was given to. */
    private final Map<String, String> contentIdentifiers = new HashMap<>();
    private final int idLength;
    private int fallbacks;
    private int geometries;
    private int animations;
    private IOException failure;
    private boolean finished;

    public ItemAssetSink(Path packRoot) {
        this(packRoot, ID_LENGTH);
    }

    /** With content identifiers of {@code idLength} characters; the tests shorten them to force a clash. */
    ItemAssetSink(Path packRoot, int idLength) {
        if (idLength < 1 || idLength > 64) throw new IllegalArgumentException("idLength " + idLength);
        this.packRoot = packRoot;
        this.idLength = idLength;
    }

    /** What the sink collected, for the log and the tests. */
    public record Result(int geometries, int distinctGeometries, int animations, int distinctAnimations,
                         List<Path> files, int identifierClashes) {
    }

    /**
     * Takes one geometry file's root object: {@code format_version} and a {@code minecraft:geometry}
     * array holding exactly one geometry with a {@code description.identifier}.
     *
     * @return the identifier attachables should use for it: a content identifier, or its own when
     *         that content identifier already names another body
     * @throws IllegalArgumentException when the object does not have that shape
     */
    public String geometry(JsonObject root) {
        if (root == null || root.size() != 2 || !isString(root.get("format_version"))
                || root.get("minecraft:geometry") == null || !root.get("minecraft:geometry").isJsonArray()
                || root.getAsJsonArray("minecraft:geometry").size() != 1
                || !root.getAsJsonArray("minecraft:geometry").get(0).isJsonObject()) {
            throw new IllegalArgumentException("Not a single-geometry file: " + root);
        }
        JsonObject geometry = root.getAsJsonArray("minecraft:geometry").get(0).getAsJsonObject();
        JsonElement description = geometry.get("description");
        if (description == null || !description.isJsonObject()
                || !isString(description.getAsJsonObject().get("identifier"))) {
            throw new IllegalArgumentException("Geometry without an identifier: " + geometry);
        }
        String identifier = description.getAsJsonObject().get("identifier").getAsString();
        String formatVersion = root.get("format_version").getAsString();
        JsonObject body = geometry.deepCopy();
        body.getAsJsonObject("description").remove("identifier");
        String key = digest(formatVersion + '\0' + COMPACT.toJson(body));
        geometries++;
        String canonical = canonicalGeometry.get(key);
        if (canonical != null) return canonical;
        String stored = identifierFor("geometry", key, identifier);
        canonicalGeometry.put(key, stored);
        JsonObject named = geometry.deepCopy();
        named.getAsJsonObject("description").addProperty("identifier", stored);
        output(geometryOutputs, formatVersion, GEOMETRY_DIR, GEOMETRY_SUFFIX,
                "{\"format_version\":" + COMPACT.toJson(formatVersion) + ",\"minecraft:geometry\":[", "]}")
                .add(COMPACT.toJson(named));
        return stored;
    }

    /**
     * Takes one animation, as it would appear under {@code animations} in a file of the given
     * format version.
     *
     * @param identifier the animation's own per-model identifier, kept only if its content
     *                   identifier already names another body
     * @return the identifier attachables should use for it
     */
    public String animation(String formatVersion, String identifier, JsonElement body) {
        String key = digest(formatVersion + '\0' + COMPACT.toJson(body));
        animations++;
        String canonical = canonicalAnimation.get(key);
        if (canonical != null) return canonical;
        String stored = identifierFor("animation", key, identifier);
        canonicalAnimation.put(key, stored);
        output(animationOutputs, formatVersion, ANIMATION_DIR, ANIMATION_SUFFIX,
                "{\"format_version\":" + COMPACT.toJson(formatVersion) + ",\"animations\":{", "}}")
                .add(COMPACT.toJson(stored) + ":" + COMPACT.toJson(body));
        return stored;
    }

    /**
     * The content identifier for a distinct body of the given kind, or {@code own} when that content
     * identifier already belongs to another body of this pack.
     */
    private String identifierFor(String kind, String key, String own) {
        String content = contentIdentifier(kind, key, idLength);
        String holder = contentIdentifiers.putIfAbsent(content, key);
        if (holder == null) return content;
        fallbacks++;
        com.magmaguy.resourcepackmanager.bedrock.BedrockLog.warn("[BedrockConverter] Two different item "
                + kind + " bodies shorten to " + content + "; " + own + " keeps its own identifier");
        return own;
    }

    /**
     * {@code <kind>.s.<id>}: the first {@code length} hex digits of {@code hexDigest}, the first one
     * written as a letter ({@code 0-f} as {@code a-p}) so the name never starts with a digit, as
     * {@code BedrockShortName} does for model names.
     */
    static String contentIdentifier(String kind, String hexDigest, int length) {
        char first = (char) ('a' + Character.digit(hexDigest.charAt(0), 16));
        return kind + "." + CONTENT_NAMESPACE + "." + first + hexDigest.substring(1, length);
    }

    /** Completes the merged files and gives them their names. */
    public Result finish() throws IOException {
        if (failure != null) throw failure;
        if (finished) throw new IllegalStateException("Already finished");
        List<Path> files = new ArrayList<>();
        for (MergedFile output : outputs) files.add(output.finish());
        finished = true;
        return new Result(geometries, canonicalGeometry.size(), animations, canonicalAnimation.size(),
                List.copyOf(files), fallbacks);
    }

    /** Removes the merged files unless {@link #finish()} completed. */
    @Override
    public void close() {
        if (finished) return;
        for (MergedFile output : outputs) output.discard();
    }

    private MergedFile output(Map<String, MergedFile> byFormat, String formatVersion, String directory,
                              String suffix, String opening, String closing) {
        if (failure != null) throw new UncheckedIOException(failure);
        if (finished) throw new IllegalStateException("Already finished");
        MergedFile output = byFormat.get(formatVersion);
        if (output != null) return output;
        try {
            output = MergedFile.open(packRoot.resolve(directory), suffix, opening, closing, this);
        } catch (IOException exception) {
            failure = exception;
            throw new UncheckedIOException(exception);
        }
        byFormat.put(formatVersion, output);
        outputs.add(output);
        return output;
    }

    private static boolean isString(JsonElement element) {
        return element != null && element.isJsonPrimitive() && element.getAsJsonPrimitive().isString();
    }

    private static String digest(String text) {
        return HexFormat.of().formatHex(sha256().digest(text.getBytes(StandardCharsets.UTF_8)));
    }

    private static MessageDigest sha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 is unavailable", impossible);
        }
    }

    /** One merged output, streamed to a temporary file and then renamed after the digest of its bytes. */
    private static final class MergedFile {
        private final Path directory;
        private final String suffix;
        private final String closing;
        private final Path temporary;
        private final MessageDigest digest;
        private final OutputStream out;
        private final ItemAssetSink owner;
        private boolean first = true;
        private Path published;

        private MergedFile(Path directory, String suffix, String closing, Path temporary,
                           MessageDigest digest, OutputStream out, ItemAssetSink owner) {
            this.directory = directory;
            this.suffix = suffix;
            this.closing = closing;
            this.temporary = temporary;
            this.digest = digest;
            this.out = out;
            this.owner = owner;
        }

        static MergedFile open(Path directory, String suffix, String opening, String closing,
                               ItemAssetSink owner) throws IOException {
            Files.createDirectories(directory);
            Path temporary = directory.resolve(".rspm-items-" + UUID.randomUUID() + ".tmp");
            MessageDigest digest = sha256();
            OutputStream out = new BufferedOutputStream(
                    new DigestOutputStream(Files.newOutputStream(temporary), digest), 1 << 16);
            MergedFile file = new MergedFile(directory, suffix, closing, temporary, digest, out, owner);
            file.write(opening);
            return file;
        }

        void add(String member) {
            if (!first) write(",");
            first = false;
            write(member);
        }

        Path finish() throws IOException {
            write(closing);
            if (owner.failure != null) throw owner.failure;
            out.close();
            String name = MERGED_PREFIX + HexFormat.of().formatHex(digest.digest()).substring(0, 16) + suffix;
            published = directory.resolve(name);
            Files.move(temporary, published, StandardCopyOption.REPLACE_EXISTING);
            return published;
        }

        void discard() {
            try {
                out.close();
            } catch (IOException ignored) {
            }
            try {
                Files.deleteIfExists(temporary);
                if (published != null) Files.deleteIfExists(published);
            } catch (IOException ignored) {
            }
        }

        private void write(String text) {
            if (owner.failure != null) throw new UncheckedIOException(owner.failure);
            try {
                out.write(text.getBytes(StandardCharsets.UTF_8));
            } catch (IOException exception) {
                owner.failure = exception;
                throw new UncheckedIOException(exception);
            }
        }
    }
}

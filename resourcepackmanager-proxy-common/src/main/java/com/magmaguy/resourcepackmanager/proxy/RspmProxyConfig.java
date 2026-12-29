package com.magmaguy.resourcepackmanager.proxy;

import com.magmaguy.resourcepackmanager.http.delivery.HostPort;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;

import java.io.IOException;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

public record RspmProxyConfig(int networkHttpOffset, boolean geyserExtensionAutoInstall, boolean javaPackDelivery,
                              boolean remoteHosting, boolean endpointRegistry, boolean outsideChecks,
                              HostPort javaPackAddress) {

    static RspmProxyConfig defaults(int offset) {
        return new RspmProxyConfig(offset, true, true, true, true, true, null);
    }

    public static RspmProxyConfig loadOrCreate(Path dataDir) throws IOException {
        Files.createDirectories(dataDir);
        Path configFile = dataDir.resolve("config.yml").toAbsolutePath().normalize();
        if (Files.isRegularFile(configFile, LinkOption.NOFOLLOW_LINKS)) {
            archiveShippedConfig(configFile);
        }
        if (!Files.exists(configFile, LinkOption.NOFOLLOW_LINKS)) {
            writeDefaults(configFile);
        }
        try (Reader r = Files.newBufferedReader(configFile)) {
            // Explicitly reject Java object tags, including on proxies providing SnakeYAML 1.33.
            Yaml yaml = new Yaml(new SafeConstructor(new LoaderOptions()));
            Map<String, Object> data = yaml.load(r);
            if (data == null) data = new LinkedHashMap<>();
            // network-key was removed as a config option in pre-release. It used to be
            // a manual paste from the backend log, but typos in the pasted value
            // silently broke the proxy↔backend link. This proxy now owns the key
            // outright: NetworkKeyAuthority resolves it from the persisted
            // `network-key` file, seeding once from plugins/floodgate/key.pem only
            // when that file happens to exist and minting a fresh key otherwise,
            // then hands it to each backend over the rspm:network plugin channel.
            // Floodgate is not required for that link.

            // Versioned offset key. The v1 key was `network-http-offset` with default
            // 100; that default failed on shared/managed hosting where each container
            // gets a narrow port band (offset 100 landed outside the band and the host
            // firewall silently blocked the HTTP port). v2 ships with default 1.
            // Operators upgrading from v1 get the new default automatically — the v1
            // key is intentionally not read. See DefaultConfig.java in the backend
            // module for the full rationale.
            int offset = 1;
            if (data.containsKey("network-http-offset-v2")) {
                offset = ((Number) data.get("network-http-offset-v2")).intValue();
            }
            boolean extensionAutoInstall = !"false".equalsIgnoreCase(
                    String.valueOf(data.getOrDefault("geyser-extension-auto-install", true)).trim());
            boolean javaDelivery = !"false".equalsIgnoreCase(
                    String.valueOf(data.getOrDefault("java-pack-delivery", true)).trim());
            boolean outside = enabled(data, "outside-checks");
            return new RspmProxyConfig(offset, extensionAutoInstall, javaDelivery,
                    enabled(data, "remote-hosting"), enabled(data, "endpoint-registry"), outside,
                    outside ? null : packAddress(String.valueOf(data.getOrDefault("java-pack-address", "")).trim()));
        }
    }

    private static boolean enabled(Map<String, Object> data, String key) throws IOException {
        String value = String.valueOf(data.getOrDefault(key, true)).trim();
        if ("true".equalsIgnoreCase(value)) return true;
        if ("false".equalsIgnoreCase(value)) return false;
        throw new IOException(key + " must be true or false");
    }

    // Only the operator can supply a public address without an outside check. No scheme, path or credentials.
    private static HostPort packAddress(String value) throws IOException {
        if (value.isEmpty()) return null;
        try {
            java.net.URI uri = java.net.URI.create("http://" + value);
            HostPort address = HostPort.parse(uri.getHost(), uri.getPort());
            if (address != null && uri.getRawUserInfo() == null && uri.getRawPath().isEmpty()
                    && uri.getRawQuery() == null && uri.getRawFragment() == null) return address;
        } catch (IllegalArgumentException ignored) {
            // Report the key without logging the rejected value.
        }
        throw new IOException("java-pack-address must be a host:port such as play.example.com:25565");
    }

    // The proxy has no Bukkit or MagmaCore lifecycle. Read only the proxy's exact
    // source rules, never the backend policy in the root of the universal jar.
    private static void archiveShippedConfig(Path file) throws IOException {
        if (Files.size(file) > 65536 || !file.toRealPath().equals(file)) return;
        String original = Files.readString(file);
        String digest;
        try {
            digest = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(original.replace("\r\n", "\n").getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
        try (var input = RspmProxyConfig.class.getResourceAsStream("outdated-config-keys.yml")) {
            if (input == null) throw new IOException("Missing proxy configuration archive rules");
            Map<String, List<Map<String, List<String>>>> rules =
                    new Yaml(new SafeConstructor(new LoaderOptions())).load(input);
            if (rules.get("config.yml").stream().noneMatch(rule ->
                    List.of("config.yml").equals(rule.get("files")) && rule.get("sha256").contains(digest))) return;
        }

        Path data = file.getParent();
        Path archive = data.getParent();
        for (String part : List.of("MagmaCore", "outdated files", data.getFileName().toString())) {
            archive = archive.resolve(part);
            if (!Files.exists(archive, LinkOption.NOFOLLOW_LINKS)) Files.createDirectory(archive);
            if (!archive.toRealPath().equals(archive)) return;
        }
        if (!file.toRealPath().equals(file) || !original.equals(Files.readString(file)))
            throw new IOException("Proxy configuration changed during archival");
        Path destination = Files.createTempDirectory(archive, "proxy-").resolve("config.yml");
        Files.move(file, destination);
        System.getLogger(RspmProxyConfig.class.getName()).log(System.Logger.Level.INFO,
                "Archived the previous default proxy configuration at " + destination);
    }

    private static void writeDefaults(Path configFile) throws IOException {
        // No `network-key` entry by default, and none is ever read from this YAML.
        // The proxy owns the key: it establishes one at boot (persisted `network-key`
        // file → one-time Floodgate seed → freshly minted) and provisions every
        // backend with it over the rspm:network channel, so there is nothing to paste
        // and nothing to keep in sync by hand. Operators who used to set a
        // `network-key:` line manually in this YAML were a common source of
        // misconfiguration — typos in the pasted key silently broke the link
        // between proxy and backend.
        String yaml = """
                # ResourcePackManager proxy config.
                # There is no network key to set here. This proxy establishes its own
                # network key at boot and pushes it to each backend over the
                # rspm:network plugin channel the first time a player connects there,
                # so proxy and backends link themselves with no manual setup.
                # The key is kept in the `network-key` file next to this config. If
                # Floodgate happens to be installed on this proxy the first time
                # ResourcePackManager boots, the key is seeded once from
                # plugins/floodgate/key.pem so an existing network keeps its identity
                # across the upgrade — after that, key.pem is never read again.
                # Floodgate is NOT required for the proxy↔backend link (a Java-only
                # network needs none); it is only needed for Bedrock players to
                # authenticate.

                # Fallback offset added to each backend's Minecraft port to derive the
                # HTTP port this proxy will hit for /bedrock.zip and /mappings.json
                # before that backend has announced its exact ResourcePackManager HTTP
                # port. Default 1.
                # Why so small: shared / managed Minecraft hosting (Pterodactyl panels,
                # etc.) allocates a narrow port range per container — offset 100 lands
                # outside the range and the host firewall silently drops the request.
                # Offset 1 fits even tight allocations. A linked backend with a Bedrock pack or its
                # own selfHostPort announces the port it actually bound. Keep this equal to
                # networkHttpOffset-v2 on the backends anyway: it is used for all other backends.
                #
                # Note: if a backend has rcon enabled on MC port + 1, choose 2 or 3 to
                # avoid a port collision.
                network-http-offset-v2: 1

                # Installs and updates this universal ResourcePackManager.jar in Geyser's
                # extensions folder for custom Bedrock entity models. Set false to prevent
                # future installation/staging; remove existing extension JARs while Geyser
                # is stopped if the bridge must remain disabled.
                geyser-extension-auto-install: true

                # Serves each backend's Java resource pack on this proxy's own Minecraft port,
                # so players download it from the address they already connect to and backend
                # ports stay private. Nothing else has to be opened. The proxy copies each
                # backend's pack over the internal link (the same one used for /bedrock.zip)
                # and tells the backend where players can fetch it. Works without Geyser.
                # Only the pack can be downloaded this way. If something in front of the proxy
                # passes only Minecraft traffic, backends keep using their own delivery.
                # Set false to never answer web requests on the proxy's port. Needs a restart.
                java-pack-delivery: true

                # Allow Bedrock fallback downloads from magmaguy.com. Set remoteHosting: false
                # on EACH backend to prevent uploads. The proxy never uploads Java packs.
                remote-hosting: true

                # Look up backend HTTP ports on magmaguy.com. The request contains the network key.
                # endpointRegistry in each backend's config says what the backend stores there.
                # When off, match network-http-offset-v2 with networkHttpOffset-v2 on the backends
                # and set endpointRegistry: false there.
                endpoint-registry: true

                # Detect the public IP and check public proxy and join addresses via magmaguy.com.
                # When off, only locally confirmed listeners or the explicit address below are offered.
                outside-checks: true

                # With outside-checks off, set the exact public HTTP host:port reaching this listener,
                # e.g. "play.example.com:25565". Only use an address you control. No URL scheme or path.
                # Leave blank to use only locally confirmed join addresses. Restart after config changes.
                java-pack-address: ""
                """;
        Files.writeString(configFile, yaml, StandardOpenOption.CREATE_NEW);
    }
}

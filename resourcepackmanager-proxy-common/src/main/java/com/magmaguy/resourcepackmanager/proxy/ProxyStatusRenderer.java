package com.magmaguy.resourcepackmanager.proxy;

import com.magmaguy.resourcepackmanager.http.NetworkKeyResolver;
import com.magmaguy.resourcepackmanager.http.PackHttpServer;

import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;

/**
 * Renders {@link NetworkSync.Snapshot} into a human-readable multi-line block
 * for {@code /rspm status} on the proxy side. Platform-neutral — Velocity and
 * Bungee invoke this with their own {@code Consumer<String>} that wraps each
 * line into the appropriate platform's message API.
 *
 * <p>The output mirrors the backend's {@code /rspm status} block structure
 * (sections separated by dashed dividers) so operators see consistent layout
 * on both sides of a network. Color codes are MagmaCore-style {@code &}-prefix
 * legacy section-symbol formatting; platform adapters are responsible for
 * translating these into whatever the platform's chat API actually renders.</p>
 *
 * <h2>Threading</h2>
 * Reads a {@link NetworkSync.Snapshot} that was captured atomically by
 * {@code NetworkSync.snapshot()}. The renderer itself does no I/O and no
 * locking — safe to call from any thread including the command dispatch thread.
 */
public final class ProxyStatusRenderer {

    private final String pluginVersion;
    private final String networkKey;
    private final NetworkSync.Snapshot snapshot;
    private final boolean geyserDetected;
    private final boolean floodgateDetected;
    private final File geyserPluginDir;
    private JavaPackDelivery.Snapshot javaDelivery;

    /** Adds the Java delivery section to the report. */
    public ProxyStatusRenderer withJavaDelivery(JavaPackDelivery.Snapshot snapshot) {
        this.javaDelivery = snapshot;
        return this;
    }

    public ProxyStatusRenderer(String pluginVersion,
                               String networkKey,
                               NetworkSync.Snapshot snapshot,
                               boolean geyserDetected,
                               boolean floodgateDetected,
                               File geyserPluginDir) {
        this.pluginVersion = pluginVersion;
        this.networkKey = networkKey;
        this.snapshot = snapshot;
        this.geyserDetected = geyserDetected;
        this.floodgateDetected = floodgateDetected;
        this.geyserPluginDir = geyserPluginDir;
    }

    /**
     * Emit the status block. Each call to {@code line.accept(...)} is one
     * message — platform adapters typically render each as a separate chat line.
     */
    public void render(Consumer<String> line) {
        line.accept("&8&m----- &6&lRSPM Status (proxy) &8&m-----");
        line.accept("&7Version: &f" + pluginVersion);
        line.accept("&7Network key fingerprint: &f" + networkKeyFingerprint(networkKey));
        line.accept("");

        // ---------- Backends NetworkSync sees ----------
        line.accept("&8&m----- &eBackends &8&m-----");
        List<BackendListProvider.Backend> backends = snapshot.backends();
        java.util.List<String> executableUpdateAuthRejected = new java.util.ArrayList<>();
        java.util.List<String> unavailableParticipants = new java.util.ArrayList<>();
        if (backends.isEmpty()) {
            line.accept("&c⚠ NetworkSync sees ZERO backends.");
            line.accept("&c  The proxy plugin manager reports no registered servers. Causes:");
            line.accept("&c    • velocity.toml / bungeecord config.yml has no [servers] populated yet.");
            line.accept("&c    • Proxy is rejecting server registrations.");
            line.accept("&c  Fix: run `/server` and confirm at least one backend is listed.");
        } else {
            line.accept("&7Count: &f" + backends.size());
            line.accept("&7Confirmed RSPM participants: &f" + snapshot.participatingBackends().size());
            for (BackendListProvider.Backend b : backends) {
                String key = NetworkSync.sanitizeBackendName(b.name());
                NetworkSync.ResolvedBackendEndpoint endpoint = NetworkSync.resolveBackendHttpEndpoint(
                        b, snapshot.networkHttpOffset(), snapshot.announcedEndpoints());
                line.accept("&7  • &f" + b.name() + " &8(MC " + b.host() + ":" + b.mcPort()
                        + " → HTTP " + endpoint.host() + ":" + endpoint.port()
                        + ", " + endpoint.source() + ")");
                if (!snapshot.participatingBackends().contains(b.name())) {
                    line.accept("&7      " + snapshot.discoveryStatus().getOrDefault(b.name(), "waiting for discovery")
                            + ". Pack synchronization is not waiting for this server.");
                    continue;
                }
                NetworkSync.FetchOutcome zipOutcome = snapshot.fetchOutcomes()
                        .get(key + ":" + PackHttpServer.BEDROCK_PACK_PATH);
                NetworkSync.FetchOutcome mapOutcome = snapshot.fetchOutcomes()
                        .get(key + ":" + PackHttpServer.GEYSER_MAPPINGS_PATH);
                NetworkSync.FetchOutcome updateOutcome = snapshot.fetchOutcomes()
                        .get(key + ":" + PackHttpServer.EXECUTABLE_UPDATE_PATH);
                line.accept("&7      /bedrock.zip:   " + describeOutcome(zipOutcome));
                line.accept("&7      /mappings.json: " + describeOutcome(mapOutcome));
                if (failedFetch(zipOutcome) || failedFetch(mapOutcome)) unavailableParticipants.add(b.name());
                if (updateOutcome != null) {
                    line.accept("&7      /rspm-update.jar: " + describeOutcome(updateOutcome));
                    if (updateOutcome.httpStatus() == 401) {
                        executableUpdateAuthRejected.add(b.name());
                    }
                }
            }
        }
        line.accept("");

        // ---------- Bedrock relay activity ----------
        // Only show the relay block if at least one relay-* outcome was
        // recorded this session — operators with a working dedicated-host
        // setup never use the relay and don't want a block claiming
        // "0 relay entries" cluttering their status output.
        java.util.List<java.util.Map.Entry<String, NetworkSync.FetchOutcome>> relayOutcomes =
                new java.util.ArrayList<>();
        for (java.util.Map.Entry<String, NetworkSync.FetchOutcome> e : snapshot.fetchOutcomes().entrySet()) {
            if (e.getKey().startsWith("relay-")) relayOutcomes.add(e);
        }
        if (!relayOutcomes.isEmpty()) {
            line.accept("&8&m----- &9Bedrock relay (magmaguy.com) &8&m-----");
            line.accept("&7Used as a bridge when direct backend HTTP fetch fails");
            line.accept("&7(typical of shared/managed hosting where MC port is exposed");
            line.accept("&7but adjacent ports are firewalled).");
            // Aggregate per relay backend id (strip "relay-" prefix + path suffix).
            java.util.Map<String, java.util.Map<String, NetworkSync.FetchOutcome>> byBackend =
                    new java.util.TreeMap<>();
            for (java.util.Map.Entry<String, NetworkSync.FetchOutcome> e : relayOutcomes) {
                String key = e.getKey().substring("relay-".length());
                int colon = key.lastIndexOf(':');
                String backendId = (colon > 0) ? key.substring(0, colon) : key;
                String kind = (colon > 0) ? key.substring(colon + 1) : "?";
                byBackend.computeIfAbsent(backendId, k -> new java.util.LinkedHashMap<>())
                        .put(kind, e.getValue());
            }
            for (java.util.Map.Entry<String, java.util.Map<String, NetworkSync.FetchOutcome>> e : byBackend.entrySet()) {
                line.accept("&7  • &fbackend-id &7" + e.getKey());
                for (java.util.Map.Entry<String, NetworkSync.FetchOutcome> kindEntry : e.getValue().entrySet()) {
                    line.accept("&7      " + kindEntry.getKey() + ": " + describeOutcome(kindEntry.getValue()));
                }
            }
            line.accept("");
        }

        // ---------- NetworkSync runtime state ----------
        line.accept("&8&m----- &dNetworkSync &8&m-----");
        if (!snapshot.config().remoteHosting()) line.accept("&7Bedrock relay: off (remote-hosting: false)");
        line.accept("&7Endpoint announcements: " + (snapshot.config().endpointRegistry()
                ? "&f" + snapshot.announcedEndpoints().size() + " &8(preferred source for backend HTTP ports)"
                : "off (endpoint-registry: false)"));
        for (com.magmaguy.resourcepackmanager.http.MagmaguyRspClient.BedrockEndpoint endpoint
                : snapshot.announcedEndpoints()) {
            line.accept("&7  • &f" + endpoint.backendId()
                    + " &8(MC " + endpoint.mcPort()
                    + " → HTTP " + endpoint.httpPort() + ")");
        }
        line.accept(snapshot.config().endpointRegistry()
                ? "&7HTTP port offset fallback: &f" + snapshot.networkHttpOffset()
                + " &8(used for a backend that has not announced its port; keep it equal to its networkHttpOffset-v2)"
                : "&7Backend HTTP port: &fMinecraft port + " + snapshot.networkHttpOffset());
        if (snapshot.consecutiveEmptyPolls() > 0) {
            line.accept("&7Consecutive empty polls: &c" + snapshot.consecutiveEmptyPolls()
                    + (snapshot.unreachableWarningFired()
                        ? " &8(unreachable warning already fired)"
                        : ""));
        } else {
            line.accept("&7Consecutive empty polls: &f0 &8(content availability, not connection health)");
        }
        File mergedZip = snapshot.mergedBedrockZip();
        File mergedMap = snapshot.mergedMappings();
        line.accept("&7Merged Bedrock pack on disk: " + bool(mergedZip != null)
                + (mergedZip != null ? " &8(" + humanBytes(mergedZip.length()) + ")" : ""));
        line.accept("&7Merged Geyser mappings on disk: " + bool(mergedMap != null)
                + (mergedMap != null ? " &8(" + humanBytes(mergedMap.length()) + ")" : ""));
        if (snapshot.currentMergedPack() != null) {
            MergedPack mp = snapshot.currentMergedPack();
            line.accept("&7Current MergedPack: &a✓ &7sha1 &f"
                    + (mp.sha1Hex() != null && mp.sha1Hex().length() >= 8
                        ? mp.sha1Hex().substring(0, 8)
                        : "(unknown)"));
        } else {
            line.accept("&7Current MergedPack: &c✗ &7(no pack registered with Geyser)");
        }
        line.accept("");

        renderJavaDelivery(line);

        // ---------- Geyser deploy state ----------
        line.accept("&8&m----- &bGeyser deploy &8&m-----");
        if (geyserPluginDir == null) {
            line.accept("&c⚠ Geyser plugin folder NOT detected. The pack won't be served to Bedrock");
            line.accept("&c  clients without Geyser running on this proxy. Install Geyser-Velocity");
            line.accept("&c  (or Geyser-BungeeCord) and restart.");
        } else {
            line.accept("&7Geyser plugin folder: &f" + geyserPluginDir.getAbsolutePath());
            File deployed = new File(new File(geyserPluginDir, "custom_mappings"),
                    "rspm_geyser_mappings.json");
            line.accept("&7Deployed mappings file: " + bool(deployed.isFile())
                    + (deployed.isFile() ? " &8(" + humanBytes(deployed.length()) + ")" : ""));
            if (deployed.isFile() && snapshot.currentMergedPack() == null) {
                // Mapping deployed but no current MergedPack → next proxy restart needed.
                line.accept("&e  ⓘ Mappings deployed but no current pack — restart the proxy");
                line.accept("&e    to register the custom items with Geyser (boot-frozen registry).");
            }
        }
        line.accept("");

        // ---------- Integrations ----------
        line.accept("&8&m----- &5Integrations &8&m-----");
        line.accept("&7Geyser plugin: " + bool(geyserDetected));
        line.accept("&7Floodgate plugin: " + bool(floodgateDetected));

        // ---------- Diagnostic summary ----------
        boolean somethingWrong = backends.isEmpty()
                || snapshot.currentMergedPack() == null
                || !geyserDetected
                || !floodgateDetected
                || !unavailableParticipants.isEmpty()
                || !executableUpdateAuthRejected.isEmpty();
        if (somethingWrong) {
            line.accept("");
            line.accept("&8&m----- &c⚠ Diagnostic &8&m-----");
            if (!unavailableParticipants.isEmpty()) {
                line.accept("&e• RSPM participants with failed pack refreshes: &f" + String.join(", ", unavailableParticipants));
                line.accept("&e  Committed cached content may still be available. Check their fetch results above.");
            }
            if (backends.isEmpty()) {
                line.accept("&c• No backends registered with this proxy. Bedrock players cannot");
                line.accept("&c  receive a pack until at least one backend is added.");
            }
            if (snapshot.currentMergedPack() == null && !backends.isEmpty()
                    && snapshot.participatingBackends().isEmpty()) {
                line.accept("&7• No RSPM backend has been confirmed yet. Discovery continues automatically.");
                line.accept("&7  Install RSPM on the backends that produce packs; other registered servers are allowed.");
            }
            if (snapshot.currentMergedPack() == null && !snapshot.participatingBackends().isEmpty()) {
                line.accept("&c• Proxy has backends but no merged pack. Check fetch outcomes above");
                line.accept("&c  — most likely the backend HTTP port is unreachable from this proxy.");
                line.accept("&c  • CONNECT_FAILED → check velocity.toml addresses + firewall.");
                line.accept(snapshot.config().endpointRegistry()
                        ? "&c    Backends with a Bedrock pack or own selfHostPort announce it. Else match network-http-offset-v2."
                        : "&c    Match network-http-offset-v2 to each backend's networkHttpOffset-v2.");
                line.accept("&c  • NOT_FOUND_404  → run `/rspm status` on the backend; its Bedrock");
                line.accept("&c    diagnostic block will tell you why it's not producing a pack.");
            }
            if (!floodgateDetected) {
                line.accept("&e• Floodgate is not installed on this proxy. Bedrock players can only");
                line.accept("&e  join through Geyser with a Java account.");
            }
            if (!geyserDetected) {
                line.accept("&c• Geyser is not installed on this proxy. The merged pack has no way");
                line.accept("&c  to reach Bedrock clients without Geyser.");
            }
            if (!executableUpdateAuthRejected.isEmpty()) {
                line.accept("&e• Executable update authentication was rejected (HTTP 401) by: &f"
                        + String.join(", ", executableUpdateAuthRejected));
                line.accept("&e  This does NOT directly block /bedrock.zip or /mappings.json;");
                line.accept("&e  those routes keep polling separately. It blocks automatic");
                line.accept("&e  ResourcePackManager.jar propagation from the affected backend.");
                line.accept("&e  Run /rspm status on this proxy and each affected backend, then");
                line.accept("&e  compare the Network key fingerprint shown at the top.");
                line.accept("&e  If they differ: verify this is the intended proxy and backend.");
                line.accept("&e  Stop the affected backend, back up its RSPM data.yml, and set its");
                line.accept("&e  networkKey to the text in the network-key file of this proxy's");
                line.accept("&e  ResourcePackManager folder. Start it and check that the fingerprints");
                line.accept("&e  match. Keep the proxy network-key and Floodgate keys as they are.");
                line.accept("&e  Never share key contents or weaken forwarding authentication.");
                line.accept("&e  If they match: confirm the same candidate/version is loaded and the");
                line.accept("&e  HTTP URL targets this backend. If 401 persists, attach both status");
                line.accept("&e  outputs plus the warning to support (never attach the key itself).");
                line.accept("&e  RSPM retries automatically with bounded backoff.");
            }
        }
        line.accept("&8&m-------------------------");
    }

    /**
     * Java pack delivery on the proxy's port: whether the listener answers web requests, what
     * the outside check found, the copy held for each backend, and what downloads did.
     * Addresses and counts only; nothing here is a secret.
     */
    private void renderJavaDelivery(Consumer<String> line) {
        if (javaDelivery == null) return;
        line.accept("&8&m----- &dJava pack delivery &8&m-----");
        if (!javaDelivery.enabled()) {
            line.accept("&7Off &8(java-pack-delivery: false). Backends use their own delivery routes.");
            line.accept("");
            return;
        }
        if (!javaDelivery.listenerHooked()) {
            line.accept("&c⚠ Not serving on the proxy's port: &f"
                    + (javaDelivery.hookFailure() == null ? "the listener is not attached yet" : javaDelivery.hookFailure()));
            line.accept("&7  Backends use their own delivery routes until this works.");
        } else {
            line.accept("&7Serving on the proxy's port: &a" + javaDelivery.listenerPort());
        }
        if (!snapshot.config().outsideChecks()) {
            var address = snapshot.config().javaPackAddress();
            line.accept("&7Outside check: off (outside-checks: false)");
            line.accept(address == null
                    ? "&7  Only locally confirmed join addresses qualify. Set java-pack-address for a public front-end."
                    : "&7  java-pack-address: &f" + address.authority() + " &7(configured, not verified)");
        } else if (javaDelivery.proxyProtocol()) {
            line.accept("&7Outside check: &enot checked directly &7(this proxy's port only accepts connections"
                    + " through a front-end that adds the PROXY header, so a direct request cannot reach RSPM)");
            line.accept("&7  Players are offered the pack on the address they joined with once that address");
            line.accept("&7  passes its check (Player addresses below). An address that fails means the front-end");
            line.accept("&7  there does not pass web (HTTP) requests on; those players get their backend's route.");
            renderFailedJoinAddresses(line);
        } else if (javaDelivery.publicCheck() == null) {
            line.accept("&7Outside check: &8(not run yet)");
        } else {
            String colour = switch (javaDelivery.publicCheck().outcome()) {
                case VERIFIED, VERIFIED_LOCALLY -> "&a";
                case UNKNOWN -> "&e";
                default -> "&c";
            };
            line.accept("&7Outside check" + (javaDelivery.publicBase() == null ? "" : " of " + javaDelivery.publicBase())
                    + ": " + colour + javaDelivery.publicCheck().outcome() + " &7(" + javaDelivery.publicCheck().detail() + ")");
            if (javaDelivery.publicCheck().outcome() == com.magmaguy.resourcepackmanager.http.delivery.RouteVerifier.Outcome.BLOCKED) {
                line.accept("&7  Players are still served on an address confirmed for them. If none is, their");
                line.accept("&7  backend uses its own route. To fix it for everyone, web (HTTP) requests to the");
                line.accept("&7  proxy port have to reach RSPM: a filter or tunnel in front of the port, or another");
                line.accept("&7  proxy plugin that takes connections first, can stop them.");
                line.accept("&7  Or let each backend serve its own pack: set selfHostExternalHost on the backend");
                line.accept("&7  to its public IP and open its self-host port (/rspm status there says how).");
            }
        }
        if (javaDelivery.packs().isEmpty()) {
            line.accept("&7Backend packs held: &8none yet");
        }
        for (JavaPackDelivery.BackendPack pack : javaDelivery.packs()) {
            line.accept("&7  &f" + pack.backend() + "&7: " + (pack.sha1() == null
                    ? "&eno copy"
                    : "&asha1 " + pack.sha1().substring(0, 8) + " &8(" + humanBytes(pack.size()) + ")")
                    + " &7- last fetch: " + pack.lastOutcome());
        }
        var transfers = javaDelivery.transfers();
        line.accept("&7Downloads: &a" + transfers.completed() + " complete&7, "
                + (transfers.aborted() > 0 ? "&e" : "&7") + transfers.aborted() + " broken off&7, "
                + transfers.refused() + " refused (limits), " + transfers.notFound() + " not found, "
                + transfers.active() + " running");
        long confirmed = javaDelivery.addresses().stream().filter(entry ->
                entry.trust() == com.magmaguy.resourcepackmanager.http.delivery.PlayerHostRoutes.Trust.TRUSTED).count();
        long rejected = javaDelivery.addresses().stream().filter(entry ->
                entry.trust() == com.magmaguy.resourcepackmanager.http.delivery.PlayerHostRoutes.Trust.UNTRUSTED).count();
        line.accept("&7Player addresses: &a" + confirmed + " confirmed&7, " + rejected
                + " not used &8(not confirmed as leading to this proxy)&7; offers sent: " + javaDelivery.offersSent());
        line.accept("");
    }

    /** Most join addresses listed by name when their check failed behind a front-end. */
    static final int FAILED_ADDRESSES_SHOWN = 3;

    /**
     * Behind a front-end the join address is the only route on this proxy's port, so an address
     * that failed is named with its reason and the two ways to fix it.
     */
    private void renderFailedJoinAddresses(Consumer<String> line) {
        List<com.magmaguy.resourcepackmanager.http.delivery.PlayerHostRoutes.Entry> failed = new ArrayList<>();
        int notChecked = 0;
        for (var entry : javaDelivery.addresses()) {
            if (entry.trust() != com.magmaguy.resourcepackmanager.http.delivery.PlayerHostRoutes.Trust.UNTRUSTED) continue;
            // Only an address a request was actually sent to says anything about the front-end.
            if (entry.checked()) failed.add(entry);
            else notChecked++;
        }
        if (notChecked > 0) {
            line.accept("&7Join addresses not checked: " + notChecked + " &8(not usable or not public, this proxy's"
                    + " own address, checks used up or the outside check unreachable for now, or the check could not"
                    + " run)");
        }
        if (failed.isEmpty()) return;
        failed.sort((a, b) -> Long.compare(b.atMillis(), a.atMillis()));
        line.accept("&e⚠ Join addresses that failed their check, so this proxy does not serve the pack on them:");
        for (var entry : failed.subList(0, Math.min(FAILED_ADDRESSES_SHOWN, failed.size()))) {
            line.accept("&7  &f" + entry.address().authority() + "&7: " + entry.detail());
        }
        if (failed.size() > FAILED_ADDRESSES_SHOWN) {
            line.accept("&7  and " + (failed.size() - FAILED_ADDRESSES_SHOWN) + " more");
        }
        line.accept("&7  Fix: have the front-end pass web (HTTP) requests on to this port, with the PROXY header.");
        line.accept("&7  If it only passes Minecraft, let each backend serve its own pack: set selfHostExternalHost");
        line.accept("&7  on the backend to an address that reaches its self-host port, and open that port");
        line.accept("&7  (/rspm status on the backend says how).");
    }

    // ---- helpers ----

    private static boolean failedFetch(NetworkSync.FetchOutcome outcome) {
        return outcome != null && switch (outcome.kind()) {
            case CONNECT_FAILED, OTHER_ERROR, UNEXPECTED_STATUS -> true;
            default -> false;
        };
    }

    private static String describeOutcome(NetworkSync.FetchOutcome o) {
        if (o == null) return "&7(not yet attempted this session)";
        return switch (o.kind()) {
            case OK_200 -> "&a✓ 200 OK";
            case NOT_MODIFIED_304 -> "&a✓ 304 cached";
            case NOT_FOUND_404 -> "&e404 not yet produced &8(" + o.detail() + ")";
            case UNEXPECTED_STATUS -> "&cHTTP " + o.httpStatus() + " &8(" + o.detail() + ")";
            case CONNECT_FAILED -> "&cCONNECT_FAILED &8(" + o.detail() + ")";
            case OTHER_ERROR -> "&cERROR &8(" + o.detail() + ")";
        };
    }

    private static String bool(boolean v) {
        return v ? "&a✓ yes" : "&c✗ no";
    }

    private static String humanBytes(long bytes) {
        if (bytes < 1024) return bytes + " B";
        if (bytes < 1024 * 1024) return String.format("%.1f KiB", bytes / 1024.0);
        if (bytes < 1024L * 1024 * 1024) return String.format("%.2f MiB", bytes / (1024.0 * 1024));
        return String.format("%.2f GiB", bytes / (1024.0 * 1024 * 1024));
    }

    private static String networkKeyFingerprint(String key) {
        String hash = NetworkKeyResolver.shortHashForRelay(key);
        if (hash == null) return "&c(unresolved)";
        return "&a" + hash.substring(0, Math.min(12, hash.length()));
    }
}

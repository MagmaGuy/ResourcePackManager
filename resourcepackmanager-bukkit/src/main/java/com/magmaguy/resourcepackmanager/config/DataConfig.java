package com.magmaguy.resourcepackmanager.config;

import com.magmaguy.magmacore.config.ConfigurationEngine;
import com.magmaguy.magmacore.config.ConfigurationFile;
import com.magmaguy.magmacore.util.Logger;
import com.magmaguy.resourcepackmanager.http.SecretFile;
import com.magmaguy.resourcepackmanager.utils.RSPLogger;

import java.security.SecureRandom;
import java.util.HexFormat;
import java.util.Set;
import java.util.UUID;

public class DataConfig extends ConfigurationFile {
    private static final Set<String> SECRETS = Set.of("networkKey", "uploadSecret");
    private static DataConfig instance = null;

    public DataConfig() {
        super("data.yml");
        instance = this;
    }

    public static String getRspUUID() {
        String uuid = instance.getFileConfiguration().getString("uuid");

        // If UUID exists but is invalid, clear it and return null
        if (uuid != null && !uuid.isEmpty() && !isValidUUID(uuid)) {
            Logger.warn("Invalid UUID found in config file: " + uuid + ". Deleting invalid UUID from file.");
            instance.clearInvalidUUID();
            return null;
        }

        // Normalize missing/empty UUIDs to an empty string so callers can
        // check isEmpty() without a null guard.
        return (uuid == null || uuid.isEmpty()) ? "" : uuid;
    }

    /**
     * Changes one value and replaces the file in one step. The file holds the network key, so it must neither be
     * emptied by a full disk half-way through nor lose what was edited in it since it was loaded.
     *
     * @return false when the value is saved already or cannot be saved, which is then in the console
     */
    private static boolean save(String key, Object value) {
        Object before = instance.getFileConfiguration().get(key);
        if (java.util.Objects.equals(before, value)) return false;
        // Before a secret comes into the file for the first time. After that its permissions are the admin's.
        if (before == null && SECRETS.contains(key)) SecretFile.keepToOwner(instance.file.toPath());
        return ConfigurationEngine.writeValue(value, instance.file, instance.getFileConfiguration(), key);
    }

    public static void setRspUUID(String rspUUID) {
        // Validate UUID if not null/empty
        if (rspUUID != null && !rspUUID.isEmpty() && !isValidUUID(rspUUID)) {
            throw new IllegalArgumentException("Invalid UUID format: " + rspUUID +
                    ". UUID must be in format: xxxxxxxx-xxxx-xxxx-xxxx-xxxxxxxxxxxx");
        }

        if (!save("uuid", rspUUID)) return;
        if (rspUUID != null && !rspUUID.isEmpty()) {
            RSPLogger.detail("Successfully saved UUID: " + rspUUID);
        } else {
            Logger.info("Successfully cleared UUID from config.");
        }
    }

    /**
     * The secret this server sends to magmaguy.com with everything about its hosted pack, made on first use.
     * The session's id does not show who is asking: it is in the pack link that every player gets.
     */
    public static synchronized String getUploadSecret() {
        String secret = instance.getFileConfiguration().getString("uploadSecret");
        if (secret != null && secret.matches("[0-9a-zA-Z]{32,128}")) return secret;
        byte[] random = new byte[32];
        new SecureRandom().nextBytes(random);
        secret = HexFormat.of().formatHex(random);
        save("uploadSecret", secret);
        return secret;
    }

    /**
     * Returns the persisted network key used to link this backend with the proxy plugin
     * and any other backends in the same network. Auto-generated on first network-mode
     * boot via {@link com.magmaguy.resourcepackmanager.network.NetworkMode#getNetworkKey()}.
     * Returns empty string when unset.
     */
    public static String getNetworkKey() {
        String key = instance.getFileConfiguration().getString("networkKey");
        return (key == null) ? "" : key;
    }

    /**
     * Persists the network key to data.yml. Saves immediately so an auto-generated
     * key survives a crash before the next config save cycle. Mirrors {@link #setRspUUID(String)}.
     */
    public static void setNetworkKey(String networkKey) {
        if (!save("networkKey", networkKey)) return;
        if (networkKey != null && !networkKey.isEmpty()) {
            Logger.info("Successfully saved network key.");
        } else {
            Logger.info("Successfully cleared network key from config.");
        }
    }

    /**
     * Whether the network key came without a signature and no proxy has used it yet. Then a player may have sent
     * it, see {@link com.magmaguy.resourcepackmanager.network.NetworkMode#isKeyUnconfirmed()}. An admin who
     * compared the key with the proxy's can delete the entry.
     */
    public static boolean isNetworkKeyUnconfirmed() {
        return instance != null && instance.getFileConfiguration().getBoolean("networkKeyUnconfirmed", false);
    }

    public static void setNetworkKeyUnconfirmed(boolean unconfirmed) {
        save("networkKeyUnconfirmed", unconfirmed ? true : null);
    }

    /**
     * True once a Bedrock player has been observed connecting while this
     * backend was proxied but unkeyed — the proxy-only-Floodgate case, where
     * nothing on the backend's filesystem reveals that Bedrock is in play.
     * Persisted so the boot warning fires on later restarts too, before any
     * Bedrock player has reconnected. Self-clears: the warning is gated on the
     * unkeyed state, so a successful link silences it regardless of this flag.
     */
    public static boolean getBedrockSeenBehindUnlinkedProxy() {
        return instance.getFileConfiguration().getBoolean("bedrockSeenBehindUnlinkedProxy", false);
    }

    public static void setBedrockSeenBehindUnlinkedProxy(boolean seen) {
        if (getBedrockSeenBehindUnlinkedProxy() == seen) return;
        save("bedrockSeenBehindUnlinkedProxy", seen);
    }

    /**
     * Clears invalid UUID from config file
     */
    private void clearInvalidUUID() {
        if (ConfigurationEngine.writeValue(null, file, getFileConfiguration(), "uuid"))
            Logger.info("Invalid UUID cleared from config file.");
    }

    /**
     * Validates if a string is a proper UUID format
     * @param uuidString The string to validate
     * @return true if valid UUID format, false otherwise
     */
    private static boolean isValidUUID(String uuidString) {
        if (uuidString == null || uuidString.trim().isEmpty()) {
            return false;
        }

        try {
            // Use Java's built-in UUID validation
            UUID.fromString(uuidString.trim());
            return true;
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    @Override
    public void initializeValues() {
        // Validate existing UUID on initialization and clear if invalid
        String existingUUID = getFileConfiguration().getString("uuid");
        if (existingUUID != null && !existingUUID.isEmpty() && !isValidUUID(existingUUID)) {
            Logger.warn("Invalid UUID found in config file during initialization: " + existingUUID);
            Logger.warn("Deleting invalid UUID from file. A new one will be generated on next server connection.");
            clearInvalidUUID();
        }
    }
}
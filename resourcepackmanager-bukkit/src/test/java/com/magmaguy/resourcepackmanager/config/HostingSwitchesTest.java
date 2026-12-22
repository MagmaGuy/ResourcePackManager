package com.magmaguy.resourcepackmanager.config;

import com.magmaguy.magmacore.config.ConfigurationEngine;
import org.bukkit.configuration.file.YamlConfiguration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class HostingSwitchesTest {
    private static final List<String> KEYS = List.of("remoteHosting", "endpointRegistry", "outsideChecks");

    @TempDir Path folder;
    private final List<String> warnings = new ArrayList<>();

    private YamlConfiguration load(String yaml) throws Exception {
        Path source = Files.writeString(folder.resolve("config.yml"), yaml);
        var config = new YamlConfiguration();
        config.load(source.toFile());
        DefaultConfig.normalizeHostingSwitches(config, source, warnings::add);
        for (String key : KEYS) ConfigurationEngine.setBoolean(config, key, true);
        config.options().copyDefaults(true);
        return config;
    }

    @Test
    void missingSettingsStayOnAndQuotedBooleansSurviveDefaultsAndReload() throws Exception {
        for (String key : KEYS) assertTrue(load("autoHost: true\n").getBoolean(key));
        for (String value : List.of("false", "\"false\"", "' FALSE '", "true", "'true'")) {
            for (String key : KEYS) {
                var config = load(key + ": " + value + "\n");
                boolean expected = value.contains("true");
                assertEquals(expected, config.getBoolean(key));
                assertEquals(expected, load(config.saveToString()).getBoolean(key));
                for (String other : KEYS) if (!other.equals(key)) assertTrue(config.getBoolean(other));
            }
        }
        assertTrue(warnings.isEmpty());
    }

    @Test
    void explicitInvalidValuesDisableOnlyThatServiceAndWarnOnce() throws Exception {
        for (String key : KEYS) {
            for (String value : List.of("flase", "''", "42", "[true]", "{bad: true}", "null", "")) {
                warnings.clear();
                var config = load(key + ": " + value + "\nautoHost: true\n");
                assertFalse(config.getBoolean(key), key + " = " + value);
                for (String other : KEYS) if (!other.equals(key)) assertTrue(config.getBoolean(other));
                assertFalse(load(config.saveToString()).getBoolean(key));
                assertEquals(1, warnings.size());
                assertTrue(warnings.get(0).contains("Disabling " + key));
            }
        }
    }
}

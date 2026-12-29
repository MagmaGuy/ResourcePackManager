package com.magmaguy.resourcepackmanager.geyserbridge;

import org.geysermc.geyser.api.extension.ExtensionLogger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.lang.reflect.Proxy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class EntityPreloadTest {

    @Test
    void anEntityFileThatCannotBeReadCostsOnlyItsOwnMob(@TempDir Path root) throws Exception {
        Path pack = root.resolve("pack.zip");
        String good = "{\"minecraft:client_entity\":{\"description\":{\"identifier\":\"%s\"}}}";
        try (ZipOutputStream out = new ZipOutputStream(Files.newOutputStream(pack))) {
            for (var file : new java.util.TreeMap<>(Map.of("entity/a.entity.json", good.formatted("my:a"),
                    "entity/b.entity.json", "{\"minecraft:client_entity\":{", "entity/c.entity.json", "[]",
                    "entity/d.entity.json", good.formatted("my:d"))).entrySet()) {
                out.putNextEntry(new ZipEntry(file.getKey()));
                out.write(file.getValue().getBytes());
                out.closeEntry();
            }
        }
        List<String> warnings = new ArrayList<>();
        ExtensionLogger logger = (ExtensionLogger) Proxy.newProxyInstance(getClass().getClassLoader(),
                new Class<?>[]{ExtensionLogger.class}, (proxy, method, arguments) -> {
                    if (method.getName().equals("warning")) warnings.add((String) arguments[0]);
                    return null;
                });
        RspmGeyserBridgeCore core = new RspmGeyserBridgeCore(new RspmGeyserBridgeExtension() {
            @Override
            public ExtensionLogger logger() {
                return logger;
            }
        });
        assertEquals(Set.of("my:a", "my:d"), core.readEntityDefinitions(pack).keySet());
        assertEquals(2, warnings.size(), warnings.toString());
        assertTrue(warnings.get(0).contains("entity/b.entity.json") && warnings.get(1).contains("entity/c.entity.json"), warnings.toString());
    }
}

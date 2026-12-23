package com.magmaguy.resourcepackmanager.update;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** Which file a backend offers its proxy: the signed one the admin installed, never Paper's rewritten copy. */
class InstalledJarTest {
    @TempDir
    Path plugins;

    @Test
    void papersRemappedCopyLeadsBackToTheInstalledJar() throws Exception {
        Path remapped = Files.createDirectory(plugins.resolve(".paper-remapped")).resolve("RSPM.jar");
        Files.writeString(remapped, "remapped");
        assertEquals(remapped, BackendPluginUpdateArtifactProvider.installedJar(remapped), "nothing better is there");

        Path installed = Files.writeString(plugins.resolve("RSPM.jar"), "installed");
        assertEquals(installed.toAbsolutePath(), BackendPluginUpdateArtifactProvider.installedJar(remapped).toAbsolutePath());
        assertEquals(installed, BackendPluginUpdateArtifactProvider.installedJar(installed));
    }
}

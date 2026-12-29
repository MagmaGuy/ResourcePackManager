package com.magmaguy.resourcepackmanager.http;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/** Only means something where files have an owner, a group and others, so not on Windows. */
class SecretFileTest {
    @TempDir
    Path folder;
    private Path file;

    @BeforeEach
    void start() throws IOException {
        assumeTrue(Files.getFileStore(folder).supportsFileAttributeView("posix"));
        file = Files.createFile(folder.resolve("network-key"));
    }

    @Test
    void aFileWithTheUsualPermissionsIsClosed() throws IOException {
        SecretFile.keepToOwner(file);
        assertFalse(permissions().endsWith("r--"), permissions());
        assertTrue(permissions().startsWith("rw-"), permissions());
        assertEquals(1, folder.toFile().list().length, "nothing is left beside it");
    }

    @Test
    void whatAnAdminChoseStays() throws IOException {
        for (String chosen : new String[]{"rw-r-----", "rw-rw-rw-", "r--------"}) {
            Files.setPosixFilePermissions(file, PosixFilePermissions.fromString(chosen));
            SecretFile.keepToOwner(file);
            assertEquals(chosen, permissions());
        }
    }

    @Test
    void theGroupStaysWhereNewFilesAreSharedWithIt() {
        assertEquals("rw-rw----", PosixFilePermissions.toString(SecretFile.closed(PosixFilePermissions.fromString("rw-rw-r--"))));
        assertEquals("rw-------", PosixFilePermissions.toString(SecretFile.closed(PosixFilePermissions.fromString("rw-r--r--"))));
    }

    @Test
    void aSystemThatRefusesIsNoError() throws IOException {
        String before = permissions();
        Files.setPosixFilePermissions(folder, PosixFilePermissions.fromString("r-x------"));
        try {
            SecretFile.keepToOwner(file);
            SecretFile.keepToOwner(folder.resolve("missing"));
            assertEquals(before, permissions());
        } finally {
            Files.setPosixFilePermissions(folder, PosixFilePermissions.fromString("rwx------"));
        }
    }

    private String permissions() throws IOException {
        return PosixFilePermissions.toString(Files.getPosixFilePermissions(file));
    }
}

package com.magmaguy.resourcepackmanager.http;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.nio.file.attribute.PosixFilePermission;
import java.util.EnumSet;
import java.util.Set;
import java.util.UUID;

/**
 * Files that hold the network key or another secret of this plugin. On Linux a new file is usually readable for every
 * account of the machine. On Windows the folder decides, and nothing is done.
 *
 * <p>None of this is a reason to stop a start: where the system has no such permissions or refuses to change them, as
 * on some network drives, the file stays as it is.</p>
 */
public final class SecretFile {
    private SecretFile() {
    }

    /**
     * Closes {@code file} to other accounts if its permissions are those that every new file gets here. Any others
     * were chosen by somebody and stay.
     */
    public static void keepToOwner(Path file) {
        Path probe = null;
        try {
            if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) return;
            Set<PosixFilePermission> now = Files.getPosixFilePermissions(file);
            probe = Files.createFile(file.resolveSibling("." + file.getFileName() + "-" + UUID.randomUUID() + ".tmp"));
            Set<PosixFilePermission> usual = Files.getPosixFilePermissions(probe);
            if (now.equals(usual) && !now.equals(closed(usual))) Files.setPosixFilePermissions(file, closed(usual));
        } catch (IOException | RuntimeException notPossibleHere) {
            // See above.
        } finally {
            if (probe != null) try {
                Files.deleteIfExists(probe);
            } catch (IOException empty) {
                // An empty file.
            }
        }
    }

    /**
     * For the server's own account. A machine on which new files can be changed by their group shares them that way
     * on purpose, for example with the account an admin uploads files with, so the group stays there.
     */
    static Set<PosixFilePermission> closed(Set<PosixFilePermission> usual) {
        Set<PosixFilePermission> closed = EnumSet.of(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE);
        if (usual.contains(PosixFilePermission.GROUP_WRITE)) {
            closed.add(PosixFilePermission.GROUP_READ);
            closed.add(PosixFilePermission.GROUP_WRITE);
        }
        return closed;
    }

    /** Whether nobody has moved the file or changed its permissions since it was last written. */
    public static boolean isUntouched(Path file) {
        try {
            long changed = ((FileTime) Files.getAttribute(file, "unix:ctime", LinkOption.NOFOLLOW_LINKS)).toMillis();
            return changed - Files.getLastModifiedTime(file, LinkOption.NOFOLLOW_LINKS).toMillis() < 10_000L;
        } catch (IOException | RuntimeException unknownHere) {
            return false;
        }
    }
}

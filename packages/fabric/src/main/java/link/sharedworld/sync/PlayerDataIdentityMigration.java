package link.sharedworld.sync;

import link.sharedworld.host.SharedWorldMemberIdentities;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;

/**
 * Repairs playerdata written while guests could only join unauthenticated.
 *
 * <p>Before the host authenticated its guests, a member's progress on a shared
 * world lived under their offline UUID while their progress on their own machine
 * lived under the real account UUID. The two files are the same player, so when
 * the real-UUID file is missing (or older) it is replaced by the offline one —
 * making the switch to authenticated logins non-destructive and returning the
 * inventory a handoff appeared to have eaten.
 *
 * <p>Idempotent and monotonic: a canonical file that is newer than the offline
 * one is never downgraded, so this can run on every hosting start.
 */
public final class PlayerDataIdentityMigration {
    /**
     * Per-player files, by UUID. {@code players/data/} is where 1.21.9+ keeps
     * them; older versions use {@code playerdata/}. Keeping both patterns means
     * a world synced between the supported buckets is repaired either way.
     */
    private static final String[] UUID_FILE_PATTERNS = {
            "playerdata/%s.dat",
            "players/data/%s.dat",
            "stats/%s.json",
            "advancements/%s.json",
    };

    public record Migrated(String playerName, String fromUuid, String toUuid, List<String> files) {
    }

    private PlayerDataIdentityMigration() {
    }

    /** Repairs the player files inside one world folder. */
    public static List<Migrated> migrateInWorld(Path worldDirectory, Collection<SharedWorldMemberIdentities.Identity> identities)
            throws IOException {
        if (worldDirectory == null || identities == null || identities.isEmpty()) {
            return List.of();
        }
        List<Migrated> migrated = new ArrayList<>();
        for (SharedWorldMemberIdentities.Identity identity : identities) {
            if (identity == null || !identity.needsMigration()) {
                continue;
            }
            List<String> files = new ArrayList<>();
            for (String pattern : UUID_FILE_PATTERNS) {
                Path source = worldDirectory.resolve(String.format(pattern, identity.offlineUuid()));
                Path target = worldDirectory.resolve(String.format(pattern, identity.canonicalUuid()));
                if (copyIfNewer(source, target)) {
                    files.add(worldDirectory.relativize(target).toString().replace('\\', '/'));
                }
            }
            if (!files.isEmpty()) {
                migrated.add(new Migrated(
                        identity.playerName(), identity.offlineUuid(), identity.canonicalUuid(), List.copyOf(files)));
            }
        }
        return migrated;
    }

    private static boolean copyIfNewer(Path source, Path target) throws IOException {
        if (!Files.isRegularFile(source)) {
            return false;
        }
        if (Files.isRegularFile(target)
                && Files.getLastModifiedTime(target).compareTo(Files.getLastModifiedTime(source)) >= 0) {
            return false;
        }
        Path parent = target.getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }
        // Deliberately not COPY_ATTRIBUTES: the canonical file is written now, so its mtime must
        // end up newer than the offline source or the next run would migrate it again.
        Files.copy(source, target, StandardCopyOption.REPLACE_EXISTING);
        return true;
    }
}

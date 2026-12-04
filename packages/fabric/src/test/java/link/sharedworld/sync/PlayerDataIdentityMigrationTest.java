package link.sharedworld.sync;

import link.sharedworld.host.SharedWorldMemberIdentities;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class PlayerDataIdentityMigrationTest {
    private static final String NAME = "nick_ninj";
    private static final String CANONICAL = "3f015539-fbd2-4245-b288-c031e1e674b7";

    private static SharedWorldMemberIdentities.Identity identity() {
        return new SharedWorldMemberIdentities.Identity(NAME, CANONICAL);
    }

    @Test
    void offlinePlayerFilesAreFoldedOntoTheCanonicalUuid(@TempDir Path world) throws IOException {
        String offline = SharedWorldMemberIdentities.offlinePlayerUuid(NAME);
        Files.createDirectories(world.resolve("playerdata"));
        Files.write(world.resolve("playerdata/" + offline + ".dat"), new byte[]{1, 2, 3});
        Files.createDirectories(world.resolve("stats"));
        Files.write(world.resolve("stats/" + offline + ".json"), "{\"stat\":1}".getBytes());

        List<PlayerDataIdentityMigration.Migrated> migrated =
                PlayerDataIdentityMigration.migrateInWorld(world, List.of(identity()));

        assertEquals(1, migrated.size());
        assertEquals(2, migrated.getFirst().files().size());
        assertArrayEquals(new byte[]{1, 2, 3}, Files.readAllBytes(world.resolve("playerdata/" + CANONICAL + ".dat")));
        assertEquals("{\"stat\":1}", Files.readString(world.resolve("stats/" + CANONICAL + ".json")));
    }

    @Test
    void runningTwiceChangesNothingTheSecondTime(@TempDir Path world) throws IOException {
        String offline = SharedWorldMemberIdentities.offlinePlayerUuid(NAME);
        Files.createDirectories(world.resolve("playerdata"));
        Files.write(world.resolve("playerdata/" + offline + ".dat"), new byte[]{9});

        assertEquals(1, PlayerDataIdentityMigration.migrateInWorld(world, List.of(identity())).size());
        assertTrue(PlayerDataIdentityMigration.migrateInWorld(world, List.of(identity())).isEmpty());
    }

    @Test
    void aNewerCanonicalFileIsNeverDowngraded(@TempDir Path world) throws IOException {
        String offline = SharedWorldMemberIdentities.offlinePlayerUuid(NAME);
        Files.createDirectories(world.resolve("playerdata"));
        Path canonicalFile = world.resolve("playerdata/" + CANONICAL + ".dat");
        Path offlineFile = world.resolve("playerdata/" + offline + ".dat");
        Files.write(canonicalFile, new byte[]{7, 7});
        Files.write(offlineFile, new byte[]{1});
        Files.setLastModifiedTime(offlineFile, FileTime.fromMillis(1_000_000L));
        Files.setLastModifiedTime(canonicalFile, FileTime.fromMillis(2_000_000L));

        assertTrue(PlayerDataIdentityMigration.migrateInWorld(world, List.of(identity())).isEmpty());
        assertArrayEquals(new byte[]{7, 7}, Files.readAllBytes(canonicalFile));
    }

    @Test
    void identitiesWithoutSplitDataAreSkipped(@TempDir Path world) throws IOException {
        assertTrue(PlayerDataIdentityMigration.migrateInWorld(
                world, List.of(new SharedWorldMemberIdentities.Identity("someone", "uuid-without-files"))).isEmpty());
    }
}

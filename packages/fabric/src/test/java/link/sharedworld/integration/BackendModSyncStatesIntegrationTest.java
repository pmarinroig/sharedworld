package link.sharedworld.integration;

import link.sharedworld.api.SharedWorldApiClient;
import link.sharedworld.api.SharedWorldModels;
import link.sharedworld.integration.support.SharedWorldIntegrationBackend;
import link.sharedworld.sync.ManagedWorldStore;
import link.sharedworld.sync.WorldSyncCoordinator;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Whatever a machine has on disk before a sync, it ends up with exactly the
 * latest backup plus its own ignored files, against a real backend.
 */
@Tag("integration")
final class BackendModSyncStatesIntegrationTest {
    private static final String SHARD_CAP_PROPERTY = "sharedworld.dev.superpackShardMaxBytes";
    private static final String HOST_UUID = SharedWorldIntegrationBackend.HOST.playerUuidHyphenated();

    private static final Map<String, String> FIRST_BACKUP = Map.of(
            "sharedworld-ignore.txt", "mapcache/\n",
            "region/r.0.0.mca", "terrain",
            "region/r.1.0.mca", "far terrain",
            "data/raids.dat", "raids",
            "data/scoreboard.dat", "old score",
            "data/removed.dat", "removed later",
            "stats/player.json", "stats"
    );
    private static final Map<String, String> LATEST_BACKUP = Map.of(
            "sharedworld-ignore.txt", "mapcache/\n",
            "region/r.0.0.mca", "changed terrain",
            "region/r.2.0.mca", "new terrain",
            "data/raids.dat", "raids",
            "data/scoreboard.dat", "new score",
            "data/added.dat", "added",
            "stats/player.json", "stats"
    );

    @TempDir
    Path tempDir;

    private final SharedWorldApiClient client = SharedWorldIntegrationBackend.apiClient(SharedWorldIntegrationBackend.HOST);

    @BeforeEach
    void resetBackend() throws Exception {
        SharedWorldIntegrationBackend.reset();
    }

    @AfterEach
    void clearShardCap() {
        System.clearProperty(SHARD_CAP_PROPERTY);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void everyStartingStateEndsAtTheLatestBackup(boolean shardedSuperpack) throws Exception {
        if (shardedSuperpack) {
            System.setProperty(SHARD_CAP_PROPERTY, "16");
        }
        SharedWorldModels.CreateWorldResultDto created = createWorld();
        String worldId = created.world().id();

        upload(created, FIRST_BACKUP);
        Machine behind = new Machine("behind", worldId);
        behind.sync();
        assertEquals(new TreeMap<>(FIRST_BACKUP), behind.files());

        Machine edited = new Machine("edited", worldId);
        edited.sync();
        edited.write("data/raids.dat", "edited here");
        edited.write("data/only-here.dat", "stray");
        edited.write("region/r.9.9.mca", "stray terrain");
        edited.write("mapcache/tile.png", "ignored");

        upload(created, LATEST_BACKUP);
        behind.sync();
        assertEquals(new TreeMap<>(LATEST_BACKUP), behind.files(), "one backup behind");
        behind.sync();
        assertEquals(new TreeMap<>(LATEST_BACKUP), behind.files(), "already up to date");

        behind.write("data/only-here.dat", "stray");
        behind.sync();
        assertEquals(new TreeMap<>(LATEST_BACKUP), behind.files(), "only an extra file");

        edited.sync();
        Map<String, String> withIgnored = new TreeMap<>(LATEST_BACKUP);
        withIgnored.put("mapcache/tile.png", "ignored");
        assertEquals(withIgnored, edited.files(), "edited, with stray and ignored files");

        Machine fresh = new Machine("fresh", worldId);
        fresh.sync();
        assertEquals(new TreeMap<>(LATEST_BACKUP), fresh.files(), "empty machine");
    }

    @Test
    void aMachineThatSplitsItsFilesDifferentlyStillEndsAtTheLatestBackup() throws Exception {
        SharedWorldModels.CreateWorldResultDto created = createWorld();
        Machine machine = new Machine("splits", created.world().id());
        upload(created, LATEST_BACKUP);
        machine.sync();

        System.setProperty(SHARD_CAP_PROPERTY, "16");
        machine.sync();
        assertEquals(new TreeMap<>(LATEST_BACKUP), machine.files());
    }

    @Test
    void aWorldWithoutBackupsKeepsTheLocalFiles() throws Exception {
        Machine machine = new Machine("no-backup", createWorld().world().id());
        for (Map.Entry<String, String> file : FIRST_BACKUP.entrySet()) {
            machine.write(file.getKey(), file.getValue());
        }

        machine.sync();

        assertEquals(new TreeMap<>(FIRST_BACKUP), machine.files());
    }

    private SharedWorldModels.CreateWorldResultDto createWorld() throws Exception {
        return this.client.createWorld(SharedWorldIntegrationBackend.uniqueName("Sync States"), null, null, null, null, null);
    }

    private void upload(SharedWorldModels.CreateWorldResultDto created, Map<String, String> contents) throws Exception {
        Path source = Files.createTempDirectory(this.tempDir, "source-");
        for (Map.Entry<String, String> file : contents.entrySet()) {
            writeFile(source, file.getKey(), file.getValue());
        }
        SharedWorldModels.HostAssignmentDto assignment = created.initialUploadAssignment();
        new WorldSyncCoordinator(this.client, new ManagedWorldStore(this.tempDir.resolve("uploader")))
                .uploadSnapshot(created.world().id(), source, HOST_UUID, assignment.runtimeEpoch(), assignment.hostToken());
    }

    private final class Machine {
        private final ManagedWorldStore store;
        private final String worldId;

        private Machine(String name, String worldId) {
            this.store = new ManagedWorldStore(BackendModSyncStatesIntegrationTest.this.tempDir.resolve(name));
            this.worldId = worldId;
        }

        private void sync() throws Exception {
            new WorldSyncCoordinator(BackendModSyncStatesIntegrationTest.this.client, this.store)
                    .ensureCanonicalSynchronizedWorkingCopy(this.worldId, HOST_UUID);
        }

        private void write(String relativePath, String text) throws Exception {
            writeFile(this.store.workingCopy(this.worldId), relativePath, text);
        }

        private Map<String, String> files() throws Exception {
            Path root = this.store.workingCopy(this.worldId);
            Map<String, String> files = new HashMap<>();
            try (Stream<Path> paths = Files.walk(root)) {
                List<Path> regular = paths.filter(Files::isRegularFile).toList();
                for (Path path : regular) {
                    files.put(root.relativize(path).toString().replace('\\', '/'), Files.readString(path));
                }
            }
            return new TreeMap<>(files);
        }
    }

    private static void writeFile(Path root, String relativePath, String text) throws Exception {
        Path target = root.resolve(relativePath);
        Files.createDirectories(target.getParent());
        Files.writeString(target, text);
    }
}

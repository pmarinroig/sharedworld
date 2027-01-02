package link.sharedworld.sync;

import link.sharedworld.api.SharedWorldModels.DownloadPackPlanDto;
import link.sharedworld.api.SharedWorldModels.DownloadPlanDto;
import link.sharedworld.api.SharedWorldModels.DownloadPlanEntryDto;
import link.sharedworld.api.SharedWorldModels.DownloadPlanStepDto;
import link.sharedworld.api.SharedWorldModels.LocalPackDescriptorDto;
import link.sharedworld.api.SharedWorldModels.ManifestFileDto;
import link.sharedworld.api.SharedWorldModels.PackedManifestFileDto;
import link.sharedworld.api.SharedWorldModels.SnapshotManifestDto;
import link.sharedworld.api.SharedWorldModels.SnapshotPackDto;
import link.sharedworld.api.SharedWorldModels.UploadPackPlanDto;
import link.sharedworld.api.SharedWorldModels.UploadPlanDto;
import link.sharedworld.api.SharedWorldModels.UploadPlanEntryDto;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Plan requests name packs by hash only, so the backend cannot tell which
 * files this machine already has: it answers with every pack it cannot prove
 * unchanged, and with no retained paths at all for a world without backups.
 * The mod has to close both gaps itself.
 */
final class WorldSyncPackFingerprintTest {
    private static final String WORLD_ID = "world-fingerprint-test";
    private static final String HOST_UUID = "11111111-1111-1111-1111-111111111111";
    private static final String REGION_PATH = "region/r.0.0.mca";

    @TempDir
    Path tempDir;

    @Test
    void aWorldWithoutBackupsKeepsEveryLocalFile() throws Exception {
        ManagedWorldStore worldStore = new ManagedWorldStore(this.tempDir.resolve("managed"));
        Path workingCopy = worldStore.workingCopy(WORLD_ID);
        write(workingCopy, REGION_PATH, "terrain");
        write(workingCopy, "data/raids.dat", "raids");

        try (SyncTestHttpServer server = new SyncTestHttpServer()) {
            server.setDownloadPlan(plan(null, null));

            new WorldSyncCoordinator(server.apiClient(), worldStore).ensureSynchronizedWorkingCopy(WORLD_ID, HOST_UUID);

            assertEquals("terrain", Files.readString(workingCopy.resolve(REGION_PATH)));
            assertEquals("raids", Files.readString(workingCopy.resolve("data/raids.dat")));
        }
    }

    @Test
    void planRequestsNamePacksWithoutListingTheirFiles() throws Exception {
        ManagedWorldStore worldStore = new ManagedWorldStore(this.tempDir.resolve("managed"));
        Path workingCopy = worldStore.workingCopy(WORLD_ID);
        write(workingCopy, REGION_PATH, "terrain");
        write(workingCopy, "data/raids.dat", "raids");
        String regionHash = pack(SyncPathRules.regionBundleId(REGION_PATH), Map.of(REGION_PATH, "terrain")).hash();
        String superpackHash = pack(SharedWorldPack.PACK_ID, Map.of("data/raids.dat", "raids")).hash();

        try (SyncTestHttpServer server = new SyncTestHttpServer()) {
            server.setDownloadPlan(plan(null, null));

            new WorldSyncCoordinator(server.apiClient(), worldStore).ensureSynchronizedWorkingCopy(WORLD_ID, HOST_UUID);

            String body = server.lastDownloadPlanBody();
            assertTrue(body.contains(regionHash), body);
            assertTrue(body.contains(superpackHash), body);
            assertFalse(body.contains(REGION_PATH), body);
            assertFalse(body.contains("data/raids.dat"), body);
        }
    }

    @Test
    void aPackWhoseFilesAreAlreadyHereIsNotDownloadedAgain() throws Exception {
        // The local pack also holds a file the backup no longer has, so its
        // hash differs although every file the backup lists is already here.
        ManagedWorldStore worldStore = new ManagedWorldStore(this.tempDir.resolve("managed"));
        Path workingCopy = worldStore.workingCopy(WORLD_ID);
        write(workingCopy, "data/raids.dat", "raids");
        write(workingCopy, "data/removed.dat", "removed");

        try (SyncTestHttpServer server = new SyncTestHttpServer()) {
            // The blob is never seeded: fetching it would fail the sync.
            server.setDownloadPlan(plan("latest", download(server, pack(SharedWorldPack.PACK_ID, Map.of("data/raids.dat", "raids")))));

            new WorldSyncCoordinator(server.apiClient(), worldStore).ensureSynchronizedWorkingCopy(WORLD_ID, HOST_UUID);

            assertEquals("raids", Files.readString(workingCopy.resolve("data/raids.dat")));
            assertFalse(Files.exists(workingCopy.resolve("data/removed.dat")));
        }
    }

    @Test
    void aPackWithOneDifferentFileIsStillDownloaded() throws Exception {
        ManagedWorldStore worldStore = new ManagedWorldStore(this.tempDir.resolve("managed"));
        Path workingCopy = worldStore.workingCopy(WORLD_ID);
        write(workingCopy, "data/raids.dat", "raids");
        write(workingCopy, "data/scoreboard.dat", "old score");
        Map<String, String> latest = Map.of("data/raids.dat", "raids", "data/scoreboard.dat", "new score");

        try (SyncTestHttpServer server = new SyncTestHttpServer()) {
            LocalPackDescriptorDto target = pack(SharedWorldPack.PACK_ID, latest);
            server.seedBlob("latest-pack", Files.readAllBytes(packFile(SharedWorldPack.PACK_ID)));
            server.setDownloadPlan(plan("latest", download(server, target)));

            new WorldSyncCoordinator(server.apiClient(), worldStore).ensureSynchronizedWorkingCopy(WORLD_ID, HOST_UUID);

            assertEquals("raids", Files.readString(workingCopy.resolve("data/raids.dat")));
            assertEquals("new score", Files.readString(workingCopy.resolve("data/scoreboard.dat")));
        }
    }

    @Test
    void unchangedPacksAreSavedWithTheirFileListsFromThisMachine() throws Exception {
        // The backend echoes packs as the request named them, without files. A
        // backup that stored that empty list would make every later sync delete
        // the unchanged files.
        Path world = Files.createDirectories(this.tempDir.resolve("world"));
        write(world, REGION_PATH, "terrain");
        write(world, "data/raids.dat", "raids");
        LocalPackDescriptorDto superpack = pack(SharedWorldPack.PACK_ID, Map.of("data/raids.dat", "raids"));
        LocalPackDescriptorDto region = pack(SyncPathRules.regionBundleId(REGION_PATH), Map.of(REGION_PATH, "terrain"));

        try (SyncTestHttpServer server = new SyncTestHttpServer()) {
            server.setUploadPlan(new UploadPlanDto(
                    WORLD_ID,
                    "base-snapshot",
                    new UploadPlanEntryDto[0],
                    unchanged(superpack, "packs/full.pack"),
                    new UploadPackPlanDto[] {unchanged(region, "regions/full.pack")},
                    SyncTestHttpServer.syncPolicy()
            ));
            server.setFinalizeManifest(new SnapshotManifestDto(WORLD_ID, "saved", "1970-01-01T00:00:00Z", HOST_UUID, new ManifestFileDto[0], new SnapshotPackDto[0]));

            new WorldSyncCoordinator(server.apiClient(), new ManagedWorldStore(this.tempDir.resolve("managed")))
                    .uploadSnapshot(WORLD_ID, world, HOST_UUID, 1L, "token");

            assertFalse(server.lastPrepareUploadsBody().contains("data/raids.dat"), server.lastPrepareUploadsBody());
            assertTrue(server.lastFinalizeSnapshotBody().contains("data/raids.dat"), server.lastFinalizeSnapshotBody());
            assertTrue(server.lastFinalizeSnapshotBody().contains(REGION_PATH), server.lastFinalizeSnapshotBody());
        }
    }

    private static UploadPackPlanDto unchanged(LocalPackDescriptorDto pack, String storageKey) {
        LocalPackDescriptorDto echoed = new LocalPackDescriptorDto(pack.packId(), pack.hash(), pack.size(), pack.fileCount(), new PackedManifestFileDto[0]);
        return new UploadPackPlanDto(echoed, true, storageKey, "pack-full", null, null, null, null, null, null, null, 0);
    }

    private static DownloadPlanDto plan(String snapshotId, DownloadPackPlanDto nonRegionPack) {
        return new DownloadPlanDto(
                WORLD_ID,
                snapshotId,
                new DownloadPlanEntryDto[0],
                nonRegionPack,
                new DownloadPackPlanDto[0],
                new String[0],
                SyncTestHttpServer.syncPolicy()
        );
    }

    private static DownloadPackPlanDto download(SyncTestHttpServer server, LocalPackDescriptorDto pack) {
        return new DownloadPackPlanDto(pack.packId(), pack.hash(), pack.size(), pack.files(), new DownloadPlanStepDto[] {
                new DownloadPlanStepDto("pack-full", "latest-pack", pack.size(), null, null, server.downloadUrl("latest-pack"))
        });
    }

    private Path packFile(String packId) {
        return this.tempDir.resolve(packId.replaceAll("[^a-zA-Z0-9.-]", "_") + ".pack");
    }

    private LocalPackDescriptorDto pack(String packId, Map<String, String> contents) throws Exception {
        Path source = Files.createTempDirectory(this.tempDir, "pack-source-");
        for (Map.Entry<String, String> file : new TreeMap<>(contents).entrySet()) {
            write(source, file.getKey(), file.getValue());
        }
        List<PreparedWorldFile> files = new ArrayList<>(WorldCanonicalizer.scanCanonical(source, HOST_UUID));
        return SharedWorldPack.buildPack(packId, files, packFile(packId));
    }

    private static void write(Path root, String relativePath, String text) throws Exception {
        Path target = root.resolve(relativePath);
        Files.createDirectories(target.getParent());
        Files.writeString(target, text);
    }
}

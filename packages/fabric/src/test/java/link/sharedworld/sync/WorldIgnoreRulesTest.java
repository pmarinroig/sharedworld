package link.sharedworld.sync;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class WorldIgnoreRulesTest {
    @TempDir
    Path worldDirectory;

    @Test
    void aWorldWithoutAnIgnoreFileUsesTheBuiltInRules() {
        WorldIgnoreRules rules = WorldIgnoreRules.load(this.worldDirectory);
        assertTrue(rules.isLocalOnly("voxy/x/storage/1.sst"));
        assertTrue(rules.isLocalOnly("lss-lod/store.db"));
        assertFalse(rules.isLocalOnly("mymod-cache/a.bin"));
    }

    @Test
    void theIgnoreFileAddsFoldersFilesAndWildcards() throws Exception {
        Files.writeString(this.worldDirectory.resolve(WorldIgnoreRules.FILE_NAME), """
                # caches that only make sense on one computer
                mymod-cache/
                logs/*.log
                **/thumbnails/

                """);
        WorldIgnoreRules rules = WorldIgnoreRules.load(this.worldDirectory);
        assertTrue(rules.isLocalOnly("mymod-cache/a.bin"));
        assertTrue(rules.isLocalOnly("mymod-cache/deep/b.bin"));
        assertTrue(rules.isLocalOnly("logs/today.log"));
        assertFalse(rules.isLocalOnly("logs/old/today.log"), "* stays within one folder");
        assertTrue(rules.isLocalOnly("thumbnails/x.png"));
        assertTrue(rules.isLocalOnly("DIM1/thumbnails/x.png"));
        assertFalse(rules.isLocalOnly("other-mod/a.bin"));
        assertTrue(rules.isLocalOnly("voxy/x"), "the built-in rules still apply");
    }

    @Test
    void worldDataAlwaysSyncsWhateverTheRulesSay() {
        WorldIgnoreRules rules = WorldIgnoreRules.parse("""
                **
                level.dat
                region/
                playerdata/
                """);
        assertFalse(rules.isLocalOnly("level.dat"));
        assertFalse(rules.isLocalOnly("region/r.0.0.mca"));
        assertFalse(rules.isLocalOnly("DIM-1/entities/r.0.0.mca"));
        assertFalse(rules.isLocalOnly("playerdata/0b7c.dat"));
        assertFalse(rules.isLocalOnly("data/raids.dat"));
        assertFalse(rules.isLocalOnly("DIM1/data/raids_end.dat"));
        assertFalse(rules.isLocalOnly(WorldIgnoreRules.FILE_NAME), "the rules themselves must reach every host");
        assertTrue(rules.isLocalOnly("some-mod/cache.bin"), "everything else follows the rules");
    }

    @Test
    void anIncomingIgnoreFileIsAddedToTheLocalOne() {
        WorldIgnoreRules local = WorldIgnoreRules.parse("old-cache/\n");
        WorldIgnoreRules incoming = WorldIgnoreRules.parse("new-cache/\n");
        WorldIgnoreRules both = local.plus(incoming);
        assertTrue(both.isLocalOnly("old-cache/a"));
        assertTrue(both.isLocalOnly("new-cache/a"));
    }
}

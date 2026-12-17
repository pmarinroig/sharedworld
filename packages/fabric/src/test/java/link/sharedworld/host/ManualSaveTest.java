package link.sharedworld.host;

import link.sharedworld.host.SharedWorldHostingManager.ManualSaveOutcome;
import link.sharedworld.host.SharedWorldHostingManager.Phase;
import org.junit.jupiter.api.Test;

import static link.sharedworld.host.SharedWorldHostingManager.manualSaveOutcome;
import static org.junit.jupiter.api.Assertions.assertEquals;

/** /sharedworld save: when a host's request starts an upload, and when it is refused. */
final class ManualSaveTest {
    private static final long NOW = 1_000_000_000L;

    @Test
    void aRunningHostSavesAndThenWaitsAMinuteBeforeTheNextManualSave() {
        assertEquals(ManualSaveOutcome.STARTED, manualSaveOutcome(Phase.RUNNING, false, false, 0L, NOW));
        assertEquals(ManualSaveOutcome.TOO_SOON, manualSaveOutcome(Phase.RUNNING, false, false, NOW - 59_000L, NOW));
        assertEquals(ManualSaveOutcome.STARTED, manualSaveOutcome(Phase.RUNNING, false, false, NOW - 60_000L, NOW));
    }

    @Test
    void aManualSaveNeverOverlapsASaveAlreadyRunning() {
        assertEquals(ManualSaveOutcome.ALREADY_SAVING, manualSaveOutcome(Phase.SAVING, false, true, 0L, NOW));
        assertEquals(ManualSaveOutcome.ALREADY_SAVING, manualSaveOutcome(Phase.RUNNING, false, true, 0L, NOW));
    }

    @Test
    void thereIsNothingToSaveWhileTheWorldStartsOrIsBeingHandedBack() {
        for (Phase phase : new Phase[] {Phase.IDLE, Phase.PREPARING, Phase.OPENING_WORLD, Phase.PUBLISHING,
                Phase.CONFIRMING_HOST, Phase.CANCELLING, Phase.RELEASING, Phase.ERROR}) {
            assertEquals(ManualSaveOutcome.UNAVAILABLE, manualSaveOutcome(phase, false, false, 0L, NOW), phase.name());
        }
        assertEquals(ManualSaveOutcome.UNAVAILABLE, manualSaveOutcome(Phase.RUNNING, true, false, 0L, NOW));
    }
}

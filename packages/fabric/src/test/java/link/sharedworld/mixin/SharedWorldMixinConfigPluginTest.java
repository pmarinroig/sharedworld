package link.sharedworld.mixin;

import link.sharedworld.SharedWorldE4mcCompatibility;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class SharedWorldMixinConfigPluginTest {
    @Test
    void intermediaryTargetOnlyEnablesIntermediaryMixin() {
        assertTrue(SharedWorldMixinConfigPlugin.shouldApplySingleplayerOwnerCompatMixin(
                "link.sharedworld.mixin.E4mcSingleplayerOwnerCompatIntermediaryMixin",
                SharedWorldE4mcCompatibility.SingleplayerOwnerCompatTarget.INTERMEDIARY
        ));
        assertFalse(SharedWorldMixinConfigPlugin.shouldApplySingleplayerOwnerCompatMixin(
                "link.sharedworld.mixin.E4mcSingleplayerOwnerCompatNamedMixin",
                SharedWorldE4mcCompatibility.SingleplayerOwnerCompatTarget.INTERMEDIARY
        ));
    }

    @Test
    void namedTargetOnlyEnablesNamedMixin() {
        assertFalse(SharedWorldMixinConfigPlugin.shouldApplySingleplayerOwnerCompatMixin(
                "link.sharedworld.mixin.E4mcSingleplayerOwnerCompatIntermediaryMixin",
                SharedWorldE4mcCompatibility.SingleplayerOwnerCompatTarget.NAMED
        ));
        assertTrue(SharedWorldMixinConfigPlugin.shouldApplySingleplayerOwnerCompatMixin(
                "link.sharedworld.mixin.E4mcSingleplayerOwnerCompatNamedMixin",
                SharedWorldE4mcCompatibility.SingleplayerOwnerCompatTarget.NAMED
        ));
    }

    @Test
    void missingTargetDisablesBothMixins() {
        assertFalse(SharedWorldMixinConfigPlugin.shouldApplySingleplayerOwnerCompatMixin(
                "link.sharedworld.mixin.E4mcSingleplayerOwnerCompatIntermediaryMixin",
                SharedWorldE4mcCompatibility.SingleplayerOwnerCompatTarget.MISSING
        ));
        assertFalse(SharedWorldMixinConfigPlugin.shouldApplySingleplayerOwnerCompatMixin(
                "link.sharedworld.mixin.E4mcSingleplayerOwnerCompatNamedMixin",
                SharedWorldE4mcCompatibility.SingleplayerOwnerCompatTarget.MISSING
        ));
    }

    @Test
    void e4steamMixinsUseTheirOwnDescriptorVariantOnly() {
        String intermediary = "link.sharedworld.mixin.E4steamSingleplayerOwnerCompatIntermediaryMixin";
        String named = "link.sharedworld.mixin.E4steamSingleplayerOwnerCompatNamedMixin";

        assertTrue(SharedWorldMixinConfigPlugin.shouldApplySingleplayerOwnerCompatMixin(
                intermediary, intermediary, named, SharedWorldE4mcCompatibility.SingleplayerOwnerCompatTarget.INTERMEDIARY));
        assertFalse(SharedWorldMixinConfigPlugin.shouldApplySingleplayerOwnerCompatMixin(
                named, intermediary, named, SharedWorldE4mcCompatibility.SingleplayerOwnerCompatTarget.INTERMEDIARY));
        assertTrue(SharedWorldMixinConfigPlugin.shouldApplySingleplayerOwnerCompatMixin(
                named, intermediary, named, SharedWorldE4mcCompatibility.SingleplayerOwnerCompatTarget.NAMED));
        assertFalse(SharedWorldMixinConfigPlugin.shouldApplySingleplayerOwnerCompatMixin(
                intermediary, intermediary, named, SharedWorldE4mcCompatibility.SingleplayerOwnerCompatTarget.NAMED));
        assertFalse(SharedWorldMixinConfigPlugin.shouldApplySingleplayerOwnerCompatMixin(
                intermediary, intermediary, named, SharedWorldE4mcCompatibility.SingleplayerOwnerCompatTarget.MISSING));
        assertFalse(SharedWorldMixinConfigPlugin.shouldApplySingleplayerOwnerCompatMixin(
                named, intermediary, named, SharedWorldE4mcCompatibility.SingleplayerOwnerCompatTarget.MISSING));

        // Classic e4mc descriptor sets must never enable the e4steam Mirror mixins.
        assertFalse(SharedWorldMixinConfigPlugin.shouldApplySingleplayerOwnerCompatMixin(
                intermediary, SharedWorldE4mcCompatibility.SingleplayerOwnerCompatTarget.INTERMEDIARY));
        assertFalse(SharedWorldMixinConfigPlugin.shouldApplySingleplayerOwnerCompatMixin(
                named, SharedWorldE4mcCompatibility.SingleplayerOwnerCompatTarget.NAMED));
    }

    @Test
    void e4steamOwnerTargetReportsMissingWhenE4steamAbsent() {
        assertEquals(SharedWorldE4mcCompatibility.SingleplayerOwnerCompatTarget.MISSING,
                SharedWorldE4mcCompatibility.detectedE4steamSingleplayerOwnerCompatTargetForDetectedRuntime());
    }
}

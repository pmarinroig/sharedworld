package link.sharedworld.host;

import link.sharedworld.api.SharedWorldModels;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The offline UUID rule is the whole reason a guest and a host are two different
 * players, so it is pinned against a real value read from a hosted world.
 */
final class SharedWorldMemberIdentitiesTest {
    @AfterEach
    void clearRegistry() {
        SharedWorldMemberIdentities.clear();
    }

    @Test
    void offlineUuidMatchesVanillaForAKnownPlayer() {
        // Read from a Players folder produced by an unauthenticated LAN guest.
        assertEquals(
                "050c9b42-4653-3e7c-83c6-9791e7e21507",
                SharedWorldMemberIdentities.offlinePlayerUuid("nick_ninj"));
    }

    @Test
    void offlineUuidIsCaseSensitiveLikeVanilla() {
        assertFalse(
                SharedWorldMemberIdentities.offlinePlayerUuid("Nick_Ninj")
                        .equals(SharedWorldMemberIdentities.offlinePlayerUuid("nick_ninj")));
    }

    @Test
    void heartbeatMembershipsFeedTheRegistryCaseInsensitively() {
        SharedWorldMemberIdentities.update(new SharedWorldModels.HostHeartbeatMembershipDto[]{
                new SharedWorldModels.HostHeartbeatMembershipDto(
                        "3F015539-FBD2-4245-B288-C031E1E674B7", "Nick_Ninj", true),
        });

        ArrayList<SharedWorldMemberIdentities.Identity> identities =
                new ArrayList<>(SharedWorldMemberIdentities.identities());
        assertEquals(1, identities.size());
        assertEquals("Nick_Ninj", identities.getFirst().playerName());
        assertEquals("3f015539-fbd2-4245-b288-c031e1e674b7", identities.getFirst().canonicalUuid());
        assertTrue(identities.getFirst().needsMigration());
    }

    @Test
    void blankAndMissingMembershipsAreIgnored() {
        SharedWorldMemberIdentities.update(new SharedWorldModels.HostHeartbeatMembershipDto[]{
                null,
                new SharedWorldModels.HostHeartbeatMembershipDto("", "Ghost", true),
                new SharedWorldModels.HostHeartbeatMembershipDto("uuid", " ", true),
        });
        assertTrue(SharedWorldMemberIdentities.identities().isEmpty());
    }

    @Test
    void clearEmptiesTheRegistry() {
        SharedWorldMemberIdentities.update(new SharedWorldModels.HostHeartbeatMembershipDto[]{
                new SharedWorldModels.HostHeartbeatMembershipDto("uuid", "Nick", false),
        });
        SharedWorldMemberIdentities.clear();
        assertTrue(SharedWorldMemberIdentities.identities().isEmpty());
    }
}

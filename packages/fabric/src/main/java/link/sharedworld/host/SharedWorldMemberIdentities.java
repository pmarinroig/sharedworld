package link.sharedworld.host;

import link.sharedworld.api.SharedWorldModels;

import java.nio.charset.StandardCharsets;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

/**
 * Name → canonical (Mojang) UUID for the members of the world being hosted.
 *
 * <p>Vanilla LAN worlds never authenticate, so a guest joins with the offline
 * UUID {@code UUID.nameUUIDFromBytes("OfflinePlayer:" + name)} while the host's
 * own player uses the real account UUID. The same person therefore owns two
 * playerdata files, and a host handoff silently hands them a brand new player.
 * The hosting path forces authenticated logins so guests arrive with their real
 * UUID; this registry exists to repair the data the split already produced.
 *
 * <p>Names are matched case-insensitively, but the offline UUID rule is
 * case-sensitive, so the original casing is kept for comparison.
 */
public final class SharedWorldMemberIdentities {
    public record Identity(String playerName, String canonicalUuid) {
        public String lowercaseName() {
            return playerName.toLowerCase(Locale.ROOT);
        }

        public String offlineUuid() {
            return offlinePlayerUuid(playerName);
        }

        public boolean needsMigration() {
            return !canonicalUuid.equalsIgnoreCase(offlineUuid());
        }
    }

    private static volatile Map<String, Identity> byLowercaseName = Map.of();

    private SharedWorldMemberIdentities() {
    }

    /** Replaces the registry with the heartbeat's membership list. */
    public static void update(SharedWorldModels.HostHeartbeatMembershipDto[] memberships) {
        Map<String, Identity> next = new LinkedHashMap<>();
        if (memberships != null) {
            for (SharedWorldModels.HostHeartbeatMembershipDto membership : memberships) {
                if (membership == null) {
                    continue;
                }
                String name = membership.playerName();
                String uuid = membership.playerUuid();
                if (name == null || name.isBlank() || uuid == null || uuid.isBlank()) {
                    continue;
                }
                Identity identity = new Identity(name, uuid.toLowerCase(Locale.ROOT));
                next.put(identity.lowercaseName(), identity);
            }
        }
        byLowercaseName = Map.copyOf(next);
    }

    public static void clear() {
        byLowercaseName = Map.of();
    }

    public static Collection<Identity> identities() {
        return byLowercaseName.values();
    }

    /** Vanilla's rule for unauthenticated players: a version-3 UUID of "OfflinePlayer:&lt;name&gt;". */
    public static String offlinePlayerUuid(String playerName) {
        return UUID.nameUUIDFromBytes(
                ("OfflinePlayer:" + playerName).getBytes(StandardCharsets.UTF_8)
        ).toString();
    }
}

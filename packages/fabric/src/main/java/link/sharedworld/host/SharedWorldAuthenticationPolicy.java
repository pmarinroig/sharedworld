package link.sharedworld.host;

/**
 * Whether the hosted world requires authenticated (Mojang-verified) logins.
 *
 * <p>Vanilla LAN servers always run offline, which is what splits a player's
 * identity in two: the offline UUID as a guest, the real account UUID as the
 * host. Forcing authentication for the hosted world makes both roles resolve to
 * the same UUID, so playerdata, stats and advancements survive a handoff — and
 * guests keep their skins, since an authenticated profile carries textures.
 *
 * <p>Kept as pure policy so every combination is pinned by a test rather than
 * living inside a mixin.
 */
public final class SharedWorldAuthenticationPolicy {
    private SharedWorldAuthenticationPolicy() {
    }

    /**
     * @param vanillaValue what the server would have used on its own
     * @param managedHost  a SharedWorld-managed host is running this login path
     */
    public static boolean requireAuthenticatedLogins(boolean vanillaValue, boolean managedHost) {
        return vanillaValue || managedHost;
    }
}

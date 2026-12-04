package link.sharedworld.host;

import java.util.Locale;

/**
 * Which transport publishes this computer's world.
 *
 * <p>Historically the host's world was always published through the e4mc tunnel. 0.5.0 added a
 * per-computer custom join address (VPN/Tailscale style) that skips e4mc entirely. This adds the
 * third option: the Safra P2P mod, when it is installed, which punches a direct QUIC path between
 * the host and each guest and only falls back to a relay when the punch fails.
 *
 * <p>The choice is deliberately separate from {@link CustomJoinAddressPolicy}: that class validates
 * an address a player typed, this one decides which publisher runs at all. Keeping them apart means
 * the custom-address path (and its tests) stay untouched.
 */
public final class JoinTransportPolicy {
    /** Value of {@code hosting.transport} in sharedworld-client.json. */
    public enum Preference {
        /** Use Safra when it is installed, otherwise e4mc. */
        AUTO,
        /** Always publish through the e4mc tunnel. */
        E4MC,
        /** Always publish through Safra; fail when Safra is missing. */
        SAFRA
    }

    /** What this hosting attempt should do. */
    public enum Transport {
        /** Publish on the configured address and pin it as the join target. */
        CUSTOM_ADDRESS,
        /** Publish on a free port and pin the share code Safra hands back. */
        SAFRA,
        /** Publish on a free port and wait for e4mc's assigned domain. */
        E4MC,
        FAIL_INVALID_ADDRESS,
        FAIL_NEEDS_E4MC_OR_SAFRA,
        FAIL_SAFRA_UNAVAILABLE
    }

    private JoinTransportPolicy() {
    }

    public static Preference parsePreference(String raw) {
        if (raw == null) {
            return Preference.AUTO;
        }
        return switch (raw.trim().toLowerCase(Locale.ROOT)) {
            case "e4mc" -> Preference.E4MC;
            case "safra", "p2p" -> Preference.SAFRA;
            default -> Preference.AUTO;
        };
    }

    /**
     * @param configuredAddress this computer's custom join address, or null
     * @param preference        the player's configured transport preference
     * @param e4mcAvailable     whether the e4mc mod is installed
     * @param safraAvailable    whether the Safra mod is installed and loadable
     */
    public static Transport choose(String configuredAddress,
                                   Preference preference,
                                   boolean e4mcAvailable,
                                   boolean safraAvailable) {
        // An explicit address always wins: it is the only option the player can point at their own
        // network, so silently preferring a tunnel over it would be surprising.
        String address = CustomJoinAddressPolicy.normalize(configuredAddress);
        if (address != null) {
            return CustomJoinAddressPolicy.isValid(address)
                    ? Transport.CUSTOM_ADDRESS
                    : Transport.FAIL_INVALID_ADDRESS;
        }

        Preference effective = preference == null ? Preference.AUTO : preference;
        return switch (effective) {
            case E4MC -> e4mcAvailable ? Transport.E4MC : Transport.FAIL_NEEDS_E4MC_OR_SAFRA;
            case SAFRA -> safraAvailable ? Transport.SAFRA : Transport.FAIL_SAFRA_UNAVAILABLE;
            case AUTO -> safraAvailable
                    ? Transport.SAFRA
                    : (e4mcAvailable ? Transport.E4MC : Transport.FAIL_NEEDS_E4MC_OR_SAFRA);
        };
    }
}

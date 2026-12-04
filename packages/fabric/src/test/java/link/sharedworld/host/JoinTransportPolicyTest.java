package link.sharedworld.host;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** The transport choice is pure policy: every combination is pinned here. */
final class JoinTransportPolicyTest {
    @Test
    void autoPrefersSafraWhenItIsInstalled() {
        assertEquals(
                JoinTransportPolicy.Transport.SAFRA,
                JoinTransportPolicy.choose(null, JoinTransportPolicy.Preference.AUTO, true, true));
        assertEquals(
                JoinTransportPolicy.Transport.SAFRA,
                JoinTransportPolicy.choose(null, JoinTransportPolicy.Preference.AUTO, false, true));
    }

    @Test
    void autoFallsBackToE4mcWithoutSafra() {
        assertEquals(
                JoinTransportPolicy.Transport.E4MC,
                JoinTransportPolicy.choose(null, JoinTransportPolicy.Preference.AUTO, true, false));
    }

    @Test
    void autoFailsWhenNeitherTransportIsInstalled() {
        assertEquals(
                JoinTransportPolicy.Transport.FAIL_NEEDS_E4MC_OR_SAFRA,
                JoinTransportPolicy.choose(null, JoinTransportPolicy.Preference.AUTO, false, false));
    }

    @Test
    void explicitE4mcPreferenceIgnoresSafra() {
        assertEquals(
                JoinTransportPolicy.Transport.E4MC,
                JoinTransportPolicy.choose(null, JoinTransportPolicy.Preference.E4MC, true, true));
        assertEquals(
                JoinTransportPolicy.Transport.FAIL_NEEDS_E4MC_OR_SAFRA,
                JoinTransportPolicy.choose(null, JoinTransportPolicy.Preference.E4MC, false, true));
    }

    @Test
    void explicitSafraPreferenceFailsLoudlyWhenSafraIsMissing() {
        assertEquals(
                JoinTransportPolicy.Transport.SAFRA,
                JoinTransportPolicy.choose(null, JoinTransportPolicy.Preference.SAFRA, true, true));
        assertEquals(
                JoinTransportPolicy.Transport.FAIL_SAFRA_UNAVAILABLE,
                JoinTransportPolicy.choose(null, JoinTransportPolicy.Preference.SAFRA, true, false));
    }

    @Test
    void aCustomAddressAlwaysWinsOverEveryTransport() {
        assertEquals(
                JoinTransportPolicy.Transport.CUSTOM_ADDRESS,
                JoinTransportPolicy.choose("100.64.0.12:25565", JoinTransportPolicy.Preference.AUTO, true, true));
        assertEquals(
                JoinTransportPolicy.Transport.CUSTOM_ADDRESS,
                JoinTransportPolicy.choose("100.64.0.12:25565", JoinTransportPolicy.Preference.SAFRA, true, true));
        assertEquals(
                JoinTransportPolicy.Transport.CUSTOM_ADDRESS,
                JoinTransportPolicy.choose("100.64.0.12:25565", JoinTransportPolicy.Preference.E4MC, true, true));
    }

    @Test
    void aBrokenCustomAddressFailsInsteadOfSilentlyUsingATunnel() {
        assertEquals(
                JoinTransportPolicy.Transport.FAIL_INVALID_ADDRESS,
                JoinTransportPolicy.choose("host:port", JoinTransportPolicy.Preference.AUTO, true, true));
    }

    @Test
    void parsesTheConfigValueCaseInsensitively() {
        assertEquals(JoinTransportPolicy.Preference.AUTO, JoinTransportPolicy.parsePreference(null));
        assertEquals(JoinTransportPolicy.Preference.AUTO, JoinTransportPolicy.parsePreference(" "));
        assertEquals(JoinTransportPolicy.Preference.AUTO, JoinTransportPolicy.parsePreference("auto"));
        assertEquals(JoinTransportPolicy.Preference.AUTO, JoinTransportPolicy.parsePreference("nonsense"));
        assertEquals(JoinTransportPolicy.Preference.E4MC, JoinTransportPolicy.parsePreference("e4mc"));
        assertEquals(JoinTransportPolicy.Preference.E4MC, JoinTransportPolicy.parsePreference(" E4MC "));
        assertEquals(JoinTransportPolicy.Preference.SAFRA, JoinTransportPolicy.parsePreference("safra"));
        assertEquals(JoinTransportPolicy.Preference.SAFRA, JoinTransportPolicy.parsePreference("P2P"));
    }
}

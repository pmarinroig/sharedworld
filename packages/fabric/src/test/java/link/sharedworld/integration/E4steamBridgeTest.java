package link.sharedworld.integration;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class E4steamBridgeTest {
    @Test
    void acceptsShortAndLegacySteamAddresses() {
        assertTrue(E4steamBridge.isSteamJoinTarget("s-1c6p7abc-1z2y3x.steam"));
        assertTrue(E4steamBridge.isSteamJoinTarget("  s-abc-0.steam  "));
        assertTrue(E4steamBridge.isSteamJoinTarget("S-ABC-DEF.STEAM."));
        assertTrue(E4steamBridge.isSteamJoinTarget(
                "e4steam-76561198000000000-0123456789abcdef0123456789abcdef.steam"));
    }

    @Test
    void rejectsNonSteamOrMalformedTargets() {
        assertFalse(E4steamBridge.isSteamJoinTarget(null));
        assertFalse(E4steamBridge.isSteamJoinTarget(""));
        assertFalse(E4steamBridge.isSteamJoinTarget("   "));
        assertFalse(E4steamBridge.isSteamJoinTarget("s--abc.steam"));
        assertFalse(E4steamBridge.isSteamJoinTarget("s-abc-.steam"));
        // steamId base36 part is bounded to 13 chars and token to 25 chars
        assertFalse(E4steamBridge.isSteamJoinTarget("s-12345678901234-abcdef.steam"));
        assertFalse(E4steamBridge.isSteamJoinTarget("s-abc-12345678901234567890123456.steam"));
        assertFalse(E4steamBridge.isSteamJoinTarget("s-abc-def.steam:25565"));
        assertFalse(E4steamBridge.isSteamJoinTarget("s-abc-def.e4mc.com"));
        assertFalse(E4steamBridge.isSteamJoinTarget("some-server.example.com:25565"));
    }

    @Test
    void onlyReturnsReadyAddressAfterSessionStarted() {
        E4steamBridge.SessionSnapshot startingWithAddress =
                E4steamBridge.evaluateSessionSnapshot("STARTING", "s-abc-def.steam", null);
        assertEquals(E4steamBridge.SessionStatus.PENDING, startingWithAddress.status());
        assertNull(startingWithAddress.joinTarget());

        E4steamBridge.SessionSnapshot started =
                E4steamBridge.evaluateSessionSnapshot("STARTED", "s-abc-def.steam", null);
        assertEquals(E4steamBridge.SessionStatus.READY, started.status());
        assertEquals("s-abc-def.steam", started.joinTarget());

        assertEquals(E4steamBridge.SessionStatus.PENDING,
                E4steamBridge.evaluateSessionSnapshot("STARTED", null, null).status());
        assertEquals(E4steamBridge.SessionStatus.PENDING,
                E4steamBridge.evaluateSessionSnapshot("STARTED", "not-a-steam-address", null).status());
    }

    @Test
    void unhealthyOrFailureCauseProducesFailedSnapshot() {
        E4steamBridge.SessionSnapshot unhealthy =
                E4steamBridge.evaluateSessionSnapshot("UNHEALTHY", "s-abc-def.steam", "Steam is not running");
        assertEquals(E4steamBridge.SessionStatus.FAILED, unhealthy.status());
        assertEquals("Steam is not running", unhealthy.detail());
        assertNull(unhealthy.joinTarget());

        assertEquals(E4steamBridge.SessionStatus.FAILED,
                E4steamBridge.evaluateSessionSnapshot("STARTING", null, "lobby failed").status());
        assertEquals(E4steamBridge.SessionStatus.FAILED,
                E4steamBridge.evaluateSessionSnapshot("UNHEALTHY", null, null).status());
        assertEquals(E4steamBridge.SessionStatus.PENDING,
                E4steamBridge.evaluateSessionSnapshot("STOPPING", null, null).status());
    }

    @Test
    void prefersClassicE4mcWhenBothTunnelModsAreInstalled() {
        assertFalse(E4steamBridge.shouldUseE4steamTunnel(true, true));
        assertTrue(E4steamBridge.shouldUseE4steamTunnel(false, true));
        assertFalse(E4steamBridge.shouldUseE4steamTunnel(true, false));
        assertFalse(E4steamBridge.shouldUseE4steamTunnel(false, false));
    }

    @Test
    void bridgeDegradesGracefullyWhenE4steamIsNotOnClasspath() {
        assertFalse(E4steamBridge.ensureSessionStarting(25565));
        assertEquals(E4steamBridge.SessionStatus.FAILED,
                E4steamBridge.currentSessionSnapshot(25565).status());
        assertEquals(-1, E4steamBridge.localPortOf(null));
    }

    private static final class FakePublishedServer {
        @SuppressWarnings("unused")
        public int getPort() {
            return 31234;
        }
    }

    private static final class FakeServerWithoutPort {
    }

    @Test
    void readsLocalPortFromPublishedServerViaReflection() {
        assertEquals(31234, E4steamBridge.localPortOf(new FakePublishedServer()));
        assertEquals(-1, E4steamBridge.localPortOf(new FakeServerWithoutPort()));
    }
}

package link.sharedworld.integration;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.regex.Pattern;

/**
 * Reflection-only bridge to e4steam (the Steam P2P fork of e4mc). e4steam ships
 * {@code link.e4steam.*} and tunnels Minecraft TCP over Steam rather than a
 * Quiclime relay domain, so there is no QuiclimeSession to hook: a LAN publish
 * starts {@code E4steamClient.session} (a SteamSession), and once its state is
 * STARTED {@code address().inviteString()} yields a {@code s-...steam} target
 * that guests can pass straight to ServerAddress.parseString via ConnectScreen.
 */
public final class E4steamBridge {
    private static final Logger LOGGER = LoggerFactory.getLogger("sharedworld/e4steam-bridge");

    private static final String E4STEAM_CLIENT_CLASS = "link.e4steam.E4steamClient";
    private static final String STEAM_SESSION_CLASS = "link.e4steam.steam.SteamSession";
    private static final String STEAM_ACCESS_MODE_CLASS = "link.e4steam.steam.SteamAccessMode";

    private static final Pattern SHORT_ADDRESS_PATTERN = Pattern.compile(
            "^s-[0-9a-z]{1,13}-[0-9a-z]{1,25}\\.steam\\.?$",
            Pattern.CASE_INSENSITIVE
    );
    private static final Pattern LEGACY_ADDRESS_PATTERN = Pattern.compile(
            "^e4steam-[0-9]{1,20}-[0-9a-f]{32}\\.steam\\.?$",
            Pattern.CASE_INSENSITIVE
    );

    private static volatile Handles handles;

    private E4steamBridge() {
    }

    public enum SessionStatus {
        PENDING,
        READY,
        FAILED
    }

    public record SessionSnapshot(SessionStatus status, String joinTarget, String detail) {
        static SessionSnapshot pending() {
            return new SessionSnapshot(SessionStatus.PENDING, null, null);
        }

        static SessionSnapshot ready(String joinTarget) {
            return new SessionSnapshot(SessionStatus.READY, joinTarget, null);
        }

        static SessionSnapshot failed(String detail) {
            return new SessionSnapshot(SessionStatus.FAILED, null, detail);
        }
    }

    /** Pure decision used by publishIfNeeded when no custom join address is set. */
    public static boolean shouldUseE4steamTunnel(boolean classicE4mcPresent, boolean e4steamPresent) {
        return !classicE4mcPresent && e4steamPresent;
    }

    /** Matches e4steam's SteamAddress.tryParse host formats (s-...steam or legacy e4steam-...). */
    public static boolean isSteamJoinTarget(String value) {
        if (value == null) {
            return false;
        }
        String trimmed = value.trim();
        if (trimmed.isEmpty()) {
            return false;
        }
        return SHORT_ADDRESS_PATTERN.matcher(trimmed).matches()
                || LEGACY_ADDRESS_PATTERN.matcher(trimmed).matches();
    }

    /**
     * Maps raw SteamSession fields to a snapshot without touching e4steam classes.
     * The address field is populated before lobby creation finishes, so it must
     * only be trusted once state == STARTED.
     */
    static SessionSnapshot evaluateSessionSnapshot(String stateName, String inviteAddress, String failureDetail) {
        if ("STARTED".equals(stateName)) {
            if (isSteamJoinTarget(inviteAddress)) {
                return SessionSnapshot.ready(inviteAddress.trim());
            }
            return SessionSnapshot.pending();
        }
        if ("UNHEALTHY".equals(stateName) || failureDetail != null) {
            return SessionSnapshot.failed(failureDetail != null ? failureDetail : "SteamSession state: " + stateName);
        }
        return SessionSnapshot.pending();
    }

    /**
     * Ensures a FRIENDS_ONLY SteamSession is starting on {@code localPort}. e4steam's own
     * LAN mixin normally starts one during publishServer; we reuse it when it already
     * matches and otherwise replace it with a FRIENDS_ONLY session so guests can join
     * directly via its s-...steam address (INVITE_ONLY requires lobby invites).
     */
    public static boolean ensureSessionStarting(int localPort) {
        try {
            Handles h = handles();
            Object current = h.sessionField.get(null);
            if (localPort < 1 && current != null) {
                localPort = (int) h.localPortMethod.invoke(current);
            }
            if (localPort < 1 || localPort > 65535) {
                LOGGER.warn("Cannot start e4steam session with invalid local port {}", localPort);
                return false;
            }
            if (current != null) {
                int currentPort = (int) h.localPortMethod.invoke(current);
                Object modeObj = h.accessModeMethod.invoke(current);
                String modeName = modeObj == null ? "" : modeObj.toString();
                String stateName = stateNameOf(current, h);
                boolean reusable = currentPort == localPort
                        && "FRIENDS_ONLY".equals(modeName)
                        && ("STARTING".equals(stateName) || "STARTED".equals(stateName));
                if (reusable) {
                    return true;
                }
                stopQuietly(current, h);
                if (h.sessionField.get(null) == current) {
                    h.sessionField.set(null, null);
                }
            }

            Object friendsOnly = h.friendsOnlyField.get(null);
            h.selectedAccessModeField.set(null, friendsOnly);
            h.selectedCustomAccessModeField.set(null, "");

            Object fresh = h.sessionConstructor.newInstance(localPort, friendsOnly);
            h.sessionField.set(null, fresh);
            h.startAsyncMethod.invoke(fresh);
            LOGGER.info("Started e4steam session on local port {}", localPort);
            return true;
        } catch (ReflectiveOperationException | RuntimeException | LinkageError exception) {
            LOGGER.warn("Could not ensure e4steam session on local port {}", localPort, exception);
            return false;
        }
    }

    /** Reads E4steamClient.session (matching expectedLocalPort when positive) without initializing anything. */
    public static SessionSnapshot currentSessionSnapshot(int expectedLocalPort) {
        try {
            Handles h = handles();
            Object session = h.sessionField.get(null);
            if (session == null) {
                return SessionSnapshot.pending();
            }
            int actualPort = (int) h.localPortMethod.invoke(session);
            if (expectedLocalPort > 0 && actualPort != expectedLocalPort) {
                return SessionSnapshot.pending();
            }
            String stateName = stateNameOf(session, h);
            String inviteAddress = null;
            if ("STARTED".equals(stateName)) {
                Object address = h.addressMethod.invoke(session);
                if (address != null) {
                    inviteAddress = String.valueOf(h.inviteStringMethod.invoke(address));
                }
            }
            Throwable failureCause = (Throwable) h.failureCauseField.get(session);
            String failureDetail = failureCause == null
                    ? null
                    : (failureCause.getMessage() == null ? failureCause.getClass().getSimpleName() : failureCause.getMessage());
            return evaluateSessionSnapshot(stateName, inviteAddress, failureDetail);
        } catch (ReflectiveOperationException | RuntimeException | LinkageError exception) {
            return SessionSnapshot.failed("e4steam bridge error: " + exception.getClass().getSimpleName()
                    + (exception.getMessage() == null ? "" : ": " + exception.getMessage()));
        }
    }

    /** Best-effort MinecraftServer.getPort() for an already-published LAN server. */
    public static int localPortOf(Object server) {
        if (server == null) {
            return -1;
        }
        try {
            Object value = server.getClass().getMethod("getPort").invoke(server);
            return value instanceof Integer port ? port : -1;
        } catch (ReflectiveOperationException | RuntimeException | LinkageError exception) {
            return -1;
        }
    }

    private static String stateNameOf(Object session, Handles h) throws IllegalAccessException {
        Object state = h.stateField.get(session);
        return state == null ? null : state.toString();
    }

    private static void stopQuietly(Object session, Handles h) {
        try {
            h.stopMethod.invoke(session);
        } catch (ReflectiveOperationException | RuntimeException | LinkageError exception) {
            LOGGER.debug("Ignoring failure while stopping previous e4steam session", exception);
        }
    }

    private static Handles handles() throws ClassNotFoundException, NoSuchFieldException, NoSuchMethodException {
        Handles cached = handles;
        if (cached != null) {
            return cached;
        }
        synchronized (E4steamBridge.class) {
            if (handles == null) {
                handles = new Handles();
            }
            return handles;
        }
    }

    private static final class Handles {
        final Class<?> sessionClass;
        final Field sessionField;
        final Field stateField;
        final Field failureCauseField;
        final Field selectedAccessModeField;
        final Field selectedCustomAccessModeField;
        final Field friendsOnlyField;
        final Method localPortMethod;
        final Method accessModeMethod;
        final Method addressMethod;
        final Method inviteStringMethod;
        final Method startAsyncMethod;
        final Method stopMethod;
        final Constructor<?> sessionConstructor;

        Handles() throws ClassNotFoundException, NoSuchFieldException, NoSuchMethodException {
            ClassLoader loader = E4steamBridge.class.getClassLoader();
            Class<?> clientClass = Class.forName(E4STEAM_CLIENT_CLASS, false, loader);
            this.sessionClass = Class.forName(STEAM_SESSION_CLASS, false, loader);
            Class<?> accessModeClass = Class.forName(STEAM_ACCESS_MODE_CLASS, false, loader);
            Class<?> addressClass = Class.forName("link.e4steam.steam.SteamAddress", false, loader);

            this.sessionField = clientClass.getField("session");
            this.selectedAccessModeField = clientClass.getField("selectedAccessMode");
            this.selectedCustomAccessModeField = clientClass.getField("selectedCustomAccessMode");
            this.friendsOnlyField = accessModeClass.getField("FRIENDS_ONLY");
            this.stateField = sessionClass.getField("state");
            this.failureCauseField = sessionClass.getField("failureCause");
            this.localPortMethod = sessionClass.getMethod("localPort");
            this.accessModeMethod = sessionClass.getMethod("accessMode");
            this.addressMethod = sessionClass.getMethod("address");
            this.inviteStringMethod = addressClass.getMethod("inviteString");
            this.startAsyncMethod = sessionClass.getMethod("startAsync");
            this.stopMethod = sessionClass.getMethod("stop");
            this.sessionConstructor = sessionClass.getConstructor(int.class, accessModeClass);
        }
    }
}

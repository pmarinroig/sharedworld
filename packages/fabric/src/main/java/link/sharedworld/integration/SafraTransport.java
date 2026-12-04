package link.sharedworld.integration;

import link.sharedworld.platform.SharedWorldPlatform;
import net.minecraft.client.Minecraft;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.lang.reflect.Constructor;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Consumer;

/**
 * Optional bridge to the Safra P2P mod ({@code safra}).
 *
 * <p>The bridge is reflective on purpose: Safra is licensed all-rights-reserved and is not a build
 * dependency of SharedWorld, so nothing here may reference its types at compile time, and a missing,
 * renamed or reshaped Safra must degrade to "transport unavailable" instead of breaking SharedWorld.
 * The three entry points used are Safra's own:
 *
 * <ul>
 *   <li>{@code org.developerkubilay.safra.client.p2p.P2pManager#startHostingAsync(int, String, String, Runnable)}
 *       for the host: publishes a share code for the given local port and hands back a
 *       {@code P2pShareCode};</li>
 *   <li>{@code P2pShareCode#toStoredAddress()} / {@code P2pShareCode.parse(String)} to move that
 *       share code through SharedWorld's opaque join-target string;</li>
 *   <li>{@code org.developerkubilay.safra.p2p.P2pClientProxy} for each guest: dials the share code and
 *       exposes a loopback port the vanilla connect screen can dial.</li>
 * </ul>
 *
 * <p>Safra's own join screen does exactly this rewrite; SharedWorld needs it headless because the
 * join target arrives from the backend instead of from a text box.
 */
public final class SafraTransport {
    private static final Logger LOGGER = LoggerFactory.getLogger("sharedworld/safra");

    /** Safra's Fabric and NeoForge mod ids. */
    private static final String[] MOD_IDS = {"safra"};

    private static final String P2P_MANAGER_CLASS = "org.developerkubilay.safra.client.p2p.P2pManager";
    private static final String SHARE_CODE_CLASS = "org.developerkubilay.safra.p2p.P2pShareCode";
    private static final String CLIENT_PROXY_CLASS = "org.developerkubilay.safra.p2p.P2pClientProxy";

    /** Prefix of the address form Safra persists in its own server list ("p2p://..."). */
    private static final String STORED_ADDRESS_SCHEME = "p2p://";

    private static final ExecutorService EXECUTOR = Executors.newSingleThreadExecutor(runnable -> {
        Thread thread = new Thread(runnable, "sharedworld-safra");
        thread.setDaemon(true);
        return thread;
    });

    private static final Object LOCK = new Object();

    /** Tri-state: null = not probed yet, so a missing platform never caches a wrong answer. */
    private static volatile Boolean available;
    private static volatile Object manager;
    private static volatile Method managerTick;
    private static volatile boolean hosting;
    private static volatile Object guestProxy;

    private SafraTransport() {
    }

    /** Whether Safra is installed and its P2P entry points can be reached on this loader. */
    public static boolean available() {
        Boolean cached = available;
        if (cached != null) {
            return cached;
        }
        if (!isModLoaded()) {
            return false;
        }
        try {
            Class.forName(P2P_MANAGER_CLASS, false, SafraTransport.class.getClassLoader());
        } catch (ClassNotFoundException | LinkageError exception) {
            LOGGER.info("Safra is installed but its P2P manager is not reachable; using the default transport", exception);
            return false;
        }
        available = Boolean.TRUE;
        return true;
    }

    /** Whether a join target from the backend is a Safra share code rather than a hostname. */
    public static boolean isSafraTarget(String joinTarget) {
        return joinTarget != null
                && joinTarget.regionMatches(true, 0, STORED_ADDRESS_SCHEME, 0, STORED_ADDRESS_SCHEME.length())
                && available();
    }

    /**
     * Opens a Safra host tunnel for the already-published LAN world and reports the share code to pin
     * as the join target. The callback runs on Safra's background thread; callers must hop to the
     * client thread themselves.
     */
    public static void startHosting(int lanPort, String worldCode, Consumer<String> onTarget, Consumer<Throwable> onFailure) {
        if (!available()) {
            onFailure.accept(new IllegalStateException("Safra is not installed"));
            return;
        }
        EXECUTOR.execute(() -> {
            try {
                Object p2pManager = manager();
                ensureRendezvousConfigured();
                Method start = p2pManager.getClass()
                        .getMethod("startHostingAsync", int.class, String.class, String.class, Runnable.class);
                Runnable relayReady = () -> LOGGER.warn(
                        "Safra: no direct path to a guest could be punched, so that connection runs over a relay "
                                + "and may lag more than a direct one");
                Object pending = invoke(start, p2pManager, lanPort, null, worldCode, relayReady);
                CompletableFuture<?> future = (CompletableFuture<?>) pending;
                future.whenComplete((shareCode, error) -> {
                    if (error != null) {
                        onFailure.accept(unwrap(error));
                        return;
                    }
                    try {
                        String storedAddress = storedAddress(shareCode);
                        synchronized (LOCK) {
                            hosting = true;
                        }
                        LOGGER.info("Safra host tunnel ready for port {}", lanPort);
                        LOGGER.debug("Safra share code published: {}", storedAddress);
                        onTarget.accept(storedAddress);
                    } catch (Throwable throwable) {
                        onFailure.accept(unwrap(throwable));
                    }
                });
            } catch (Throwable throwable) {
                onFailure.accept(unwrap(throwable));
            }
        });
    }

    /**
     * Opens a Safra client tunnel for a share code and reports the loopback address to connect to
     * ({@code 127.0.0.1:port}). Blocking — always runs off the client thread.
     */
    public static void prepareGuestTarget(String storedAddress, Consumer<String> onTarget, Consumer<Throwable> onFailure) {
        if (!available()) {
            onFailure.accept(new IllegalStateException("Safra is not installed"));
            return;
        }
        EXECUTOR.execute(() -> {
            Object proxy = null;
            try {
                // Guests hit the same unset-rendezvous-URL failure as hosts when Safra's own
                // bootstrap has not run in this process; the probe found this on the guest side.
                ensureRendezvousConfigured();
                Class<?> shareCodeClass = Class.forName(SHARE_CODE_CLASS, true, SafraTransport.class.getClassLoader());
                Object shareCode = invoke(shareCodeClass.getMethod("parse", String.class), null, storedAddress);
                Class<?> proxyClass = Class.forName(CLIENT_PROXY_CLASS, true, SafraTransport.class.getClassLoader());
                Constructor<?> constructor = proxyClass.getConstructor(shareCodeClass, Runnable.class);
                // The close callback must only clear this proxy, never a newer one that replaced it.
                java.util.concurrent.atomic.AtomicReference<Object> self = new java.util.concurrent.atomic.AtomicReference<>();
                proxy = constructor.newInstance(shareCode, (Runnable) () -> {
                    synchronized (LOCK) {
                        if (guestProxy == self.get()) {
                            guestProxy = null;
                        }
                    }
                });
                self.set(proxy);
                int localPort = (Integer) invoke(proxyClass.getMethod("start"), proxy);
                synchronized (LOCK) {
                    closeGuestProxyQuietly();
                    guestProxy = proxy;
                }
                LOGGER.info("Safra client tunnel ready; dialing loopback port {}", localPort);
                onTarget.accept("127.0.0.1:" + localPort);
            } catch (Throwable throwable) {
                closeQuietly(proxy);
                onFailure.accept(unwrap(throwable));
            }
        });
    }

    /** Safra's host service stops itself when the world closes; drive that check from the client tick. */
    public static void tick(Minecraft client) {
        if (!hosting || client == null) {
            return;
        }
        try {
            Object p2pManager = manager;
            if (p2pManager == null) {
                return;
            }
            Method tick = managerTick;
            if (tick == null) {
                tick = p2pManager.getClass().getMethod("tick", Minecraft.class);
                managerTick = tick;
            }
            tick.invoke(p2pManager, client);
        } catch (Throwable throwable) {
            LOGGER.debug("Safra host tick failed", unwrap(throwable));
        }
    }

    /** Drops the host tunnel; safe to call when nothing is hosting. */
    public static void stopHosting() {
        Object p2pManager = manager;
        if (p2pManager == null) {
            return;
        }
        try {
            invoke(p2pManager.getClass().getMethod("stopHosting"), p2pManager);
        } catch (Throwable throwable) {
            LOGGER.debug("Safra host stop failed", unwrap(throwable));
        } finally {
            hosting = false;
        }
    }

    /** Drops the guest tunnel after a disconnect. */
    public static void closeGuestProxy() {
        synchronized (LOCK) {
            closeGuestProxyQuietly();
        }
    }

    /** Client shutdown: drop both sides. */
    public static void shutdown() {
        stopHosting();
        closeGuestProxy();
    }

    private static boolean isModLoaded() {
        try {
            for (String modId : MOD_IDS) {
                if (SharedWorldPlatform.get().isModLoaded(modId)) {
                    return true;
                }
            }
        } catch (Throwable throwable) {
            // No loader in unit tests, or a platform that cannot answer yet: treat as not installed.
            LOGGER.debug("Safra mod-presence probe failed", throwable);
        }
        return false;
    }

    /**
     * Safra derives its rendezvous URL from a remote config its own client bootstrap fetches. When
     * SharedWorld starts hosting before that fetch lands (or when Safra's bootstrap never ran), the
     * host service throws "rendezvous URL is not configured". Safra exposes the default it would
     * have applied itself, so apply it.
     */
    private static void ensureRendezvousConfigured() {
        try {
            Class<?> constants = Class.forName(
                    "org.developerkubilay.safra.p2p.P2pConstants", true, SafraTransport.class.getClassLoader());
            constants.getMethod("applyDefaultRendezvousUrlIfAbsent").invoke(null);
        } catch (ClassNotFoundException | NoSuchMethodException exception) {
            LOGGER.debug("Safra rendezvous default unavailable; assuming Safra configured itself", exception);
        } catch (Throwable throwable) {
            LOGGER.debug("Safra rendezvous default could not be applied", unwrap(throwable));
        }
    }

    private static Object manager() throws ReflectiveOperationException {
        Object cached = manager;
        if (cached != null) {
            return cached;
        }
        Class<?> managerClass = Class.forName(P2P_MANAGER_CLASS, true, SafraTransport.class.getClassLoader());
        Object instance = invoke(managerClass.getMethod("getInstance"), null);
        manager = instance;
        return instance;
    }

    private static String storedAddress(Object shareCode) throws ReflectiveOperationException {
        return (String) invoke(shareCode.getClass().getMethod("toStoredAddress"), shareCode);
    }

    private static Object invoke(Method method, Object target, Object... arguments) throws ReflectiveOperationException {
        try {
            return method.invoke(target, arguments);
        } catch (InvocationTargetException exception) {
            throw new ReflectiveOperationException(exception.getCause());
        }
    }

    private static void closeGuestProxyQuietly() {
        Object proxy = guestProxy;
        guestProxy = null;
        closeQuietly(proxy);
    }

    private static void closeQuietly(Object proxy) {
        if (proxy == null) {
            return;
        }
        try {
            invoke(proxy.getClass().getMethod("close"), proxy);
        } catch (Throwable throwable) {
            LOGGER.debug("Safra client tunnel close failed", unwrap(throwable));
        }
    }

    private static Throwable unwrap(Throwable throwable) {
        if (throwable instanceof CompletionException || throwable instanceof java.lang.reflect.InvocationTargetException) {
            Throwable cause = throwable.getCause();
            if (cause != null) {
                return cause;
            }
        }
        return throwable;
    }
}

package link.sharedworld.integration;

import link.sharedworld.SharedWorldClient;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Objects;
import java.util.function.Consumer;

public final class SharedWorldConnector {
    private static final Logger LOGGER = LoggerFactory.getLogger(SharedWorldConnector.class);

    private SharedWorldConnector() {
    }

    public static void connect(Screen parent, String target, String worldId, String worldName, long runtimeEpoch, Consumer<Throwable> failureHandler) {
        Objects.requireNonNull(failureHandler, "failureHandler");
        // A Safra share code is not a dialable address: open the P2P tunnel first, then connect to
        // the loopback port it hands back. Off-thread because the rendezvous round trip blocks.
        if (SafraTransport.isSafraTarget(target)) {
            SafraTransport.prepareGuestTarget(
                    target,
                    localAddress -> runOnClientThread(
                            () -> connect(parent, localAddress, worldId, worldName, runtimeEpoch, failureHandler)),
                    error -> runOnClientThread(() -> failureHandler.accept(error)));
            return;
        }
        Minecraft minecraft = Minecraft.getInstance();
        connect(parent, target, worldId, worldName, runtimeEpoch, minecraft, link.sharedworld.versioned.ConnectCompat::startConnecting, (currentParent, error) -> failureHandler.accept(error));
    }

    static void connect(
            Screen parent,
            String target,
            String worldId,
            String worldName,
            long runtimeEpoch,
            Minecraft minecraft,
            ConnectStarter connectStarter,
            ConnectFailureHandler connectFailureHandler
    ) {
        if (worldId != null) {
            SharedWorldClient.playSessionTracker().beginGuestConnect(worldId, worldName, target, runtimeEpoch);
        }

        try {
            connectStarter.start(parent, minecraft, target, worldId, worldName);
        } catch (RuntimeException exception) {
            LOGGER.error("Failed to open the Minecraft connect screen for SharedWorld target {}", target, exception);
            if (worldId != null) {
                SharedWorldClient.playSessionTracker().clear();
            }
            connectFailureHandler.onFailure(parent, exception);
        }
    }

    @FunctionalInterface
    interface ConnectStarter {
        void start(Screen parent, Minecraft minecraft, String target, String worldId, String worldName);
    }

    /** Hops back to the client thread; a no-op-or-drop is safer than an NPE during shutdown. */
    private static void runOnClientThread(Runnable runnable) {
        Minecraft minecraft = Minecraft.getInstance();
        if (minecraft == null) {
            return;
        }
        minecraft.execute(runnable);
    }

    @FunctionalInterface
    interface ConnectFailureHandler {
        void onFailure(Screen parent, Throwable error);
    }
}

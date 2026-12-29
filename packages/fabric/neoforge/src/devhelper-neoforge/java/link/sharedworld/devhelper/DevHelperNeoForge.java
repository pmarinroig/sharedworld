package link.sharedworld.devhelper;

import net.neoforged.api.distmarker.Dist;
import net.neoforged.bus.api.IEventBus;
import net.neoforged.fml.common.Mod;
import net.neoforged.neoforge.client.event.ClientTickEvent;
import net.neoforged.neoforge.common.NeoForge;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * NeoForge twin of the Fabric DevHelperClient safety net: if the
 * WindowDevHelperMixin's injection point drifted and the window is still
 * visible on the first tick, hide it late and warn. Same timing rationale as
 * the Fabric twin: GLFW is not initialized at mod-construction time.
 */
@Mod(value = "sharedworld_dev_helper", dist = Dist.CLIENT)
public final class DevHelperNeoForge {
    private static final Logger LOGGER = LoggerFactory.getLogger("sharedworld-dev-helper");

    private boolean windowHidden;

    public DevHelperNeoForge(IEventBus modBus) {
        if (!DevHelperWindowPolicy.hideWindowRequested()) {
            return;
        }
        NeoForge.EVENT_BUS.addListener((ClientTickEvent.Post event) -> {
            if (this.windowHidden) {
                return;
            }
            this.windowHidden = true;
            switch (DevHelperWindowPolicy.hideCurrentWindow()) {
                case NO_WINDOW -> LOGGER.warn("SHAREDWORLD_HIDE_WINDOW is set but no game window was found on the first tick; leaving it visible.");
                case WAS_VISIBLE -> LOGGER.warn("SharedWorld dev helper hid the game window on the first tick; the WindowDevHelperMixin should have kept it invisible from creation - check its injection point against this Minecraft version.");
                case ALREADY_HIDDEN -> LOGGER.info("SharedWorld dev helper confirmed the game window is hidden (SHAREDWORLD_HIDE_WINDOW).");
            }
        });
    }
}

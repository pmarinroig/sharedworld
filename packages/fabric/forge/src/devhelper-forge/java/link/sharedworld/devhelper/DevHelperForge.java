package link.sharedworld.devhelper;

import net.minecraftforge.api.distmarker.Dist;
import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.event.TickEvent;
import net.minecraftforge.fml.ModLoader;
import net.minecraftforge.fml.common.Mod;
import net.minecraftforge.fml.loading.FMLEnvironment;
import org.lwjgl.glfw.GLFW;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Forge twin of the Fabric DevHelperClient safety net: if the
 * WindowDevHelperMixin's injection point drifted and the window is still
 * visible on the first tick, hide it late and warn. Same timing rationale as
 * the Fabric twin: GLFW is not initialized at mod-construction time.
 *
 * <p>It also logs the loader's mod-loading warnings once: Forge parks the
 * client on a warning screen for them, which the smoke check would otherwise
 * miss (it waits for a log line, not a screen).
 */
@Mod("sharedworld_dev_helper")
public final class DevHelperForge {
    private static final Logger LOGGER = LoggerFactory.getLogger("sharedworld-dev-helper");

    private boolean windowHidden;
    private boolean loadWarningsReported;

    public DevHelperForge() {
        if (FMLEnvironment.dist != Dist.CLIENT) {
            return;
        }
        MinecraftForge.EVENT_BUS.addListener((TickEvent.ClientTickEvent event) -> {
            if (this.loadWarningsReported) {
                return;
            }
            this.loadWarningsReported = true;
            var warnings = ModLoader.get().getWarnings();
            if (!warnings.isEmpty()) {
                LOGGER.error("Forge reported mod loading warnings: {}", warnings.stream().map(warning -> warning.formatToString()).toList());
            }
        });
        if (!DevHelperWindowPolicy.hideWindowRequested()) {
            return;
        }
        MinecraftForge.EVENT_BUS.addListener((TickEvent.ClientTickEvent event) -> {
            if (event.phase != TickEvent.Phase.END || this.windowHidden) {
                return;
            }
            this.windowHidden = true;
            long window = GLFW.glfwGetCurrentContext();
            if (window == 0L) {
                LOGGER.warn("SHAREDWORLD_HIDE_WINDOW is set but no GL context is current on the first tick; leaving the window visible.");
                return;
            }
            boolean wasVisible = GLFW.glfwGetWindowAttrib(window, GLFW.GLFW_VISIBLE) == GLFW.GLFW_TRUE;
            GLFW.glfwHideWindow(window);
            if (wasVisible) {
                LOGGER.warn("SharedWorld dev helper hid the game window on the first tick; the WindowDevHelperMixin should have kept it invisible from creation - check its injection point against this Minecraft version.");
            } else {
                LOGGER.info("SharedWorld dev helper confirmed the game window is hidden (SHAREDWORLD_HIDE_WINDOW).");
            }
        });
    }
}

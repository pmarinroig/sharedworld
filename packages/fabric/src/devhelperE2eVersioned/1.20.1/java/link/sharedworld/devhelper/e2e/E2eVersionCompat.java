package link.sharedworld.devhelper.e2e;

import net.minecraft.client.gui.components.AbstractButton;
import net.minecraft.client.gui.components.AbstractSelectionList;
import net.minecraft.client.gui.components.events.GuiEventListener;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.client.server.IntegratedServer;

/**
 * Minecraft 1.20.1 copy of the shared E2eVersionCompat (Fabric and Forge): camelCase gamerule
 * ids, no-argument button presses, three-argument wheel events,
 * GameProfile-keyed ban lists and rectangle-based list geometry.
 */
final class E2eVersionCompat {
    private E2eVersionCompat() {
    }

    static final String KEEP_INVENTORY_RULE = "keepInventory";

    static void press(AbstractButton button) {
        button.onPress();
    }

    /** One vertical wheel step of {@code amount} at (x, y). */
    static void scroll(GuiEventListener target, double x, double y, double amount) {
        target.mouseScrolled(x, y, amount);
    }

    static boolean isBanned(IntegratedServer server, LocalPlayer player) {
        return server.getPlayerList().getBans().isBanned(player.getGameProfile());
    }

    static String geometry(AbstractSelectionList<?> list) {
        var bounds = list.getRectangle();
        return "x=" + bounds.left() + " y=" + bounds.top() + " w=" + bounds.width() + " h=" + bounds.height();
    }
}

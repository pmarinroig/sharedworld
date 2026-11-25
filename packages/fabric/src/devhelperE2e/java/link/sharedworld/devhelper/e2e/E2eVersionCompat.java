package link.sharedworld.devhelper.e2e;

import net.minecraft.client.gui.components.AbstractButton;
import net.minecraft.client.gui.components.AbstractSelectionList;
import net.minecraft.client.gui.components.events.GuiEventListener;
import net.minecraft.client.input.InputWithModifiers;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.client.server.IntegratedServer;
import net.minecraft.server.players.NameAndId;

/**
 * The few input and server APIs the e2e driver touches that changed shape
 * across Minecraft versions; this copy targets 1.21.9+. Older buckets that
 * run the driver carry their own copy in src/devhelperE2eVersioned/<bucket>.
 */
final class E2eVersionCompat {
    private E2eVersionCompat() {
    }

    /** keepInventory's /gamerule id: registry gamerules use snake_case ids since 1.21.11. */
    static final String KEEP_INVENTORY_RULE = "keep_inventory";

    /** A plain Enter press, as if the button were focused and activated. */
    private static final InputWithModifiers ENTER_PRESS = new InputWithModifiers() {
        @Override
        public int input() {
            return 257;
        }

        @Override
        public int modifiers() {
            return 0;
        }
    };

    static void press(AbstractButton button) {
        button.onPress(ENTER_PRESS);
    }

    /** One vertical wheel step of {@code amount} at (x, y). */
    static void scroll(GuiEventListener target, double x, double y, double amount) {
        target.mouseScrolled(x, y, 0.0, amount);
    }

    static boolean isBanned(IntegratedServer server, LocalPlayer player) {
        return server.getPlayerList().getBans().isBanned(new NameAndId(player.getUUID(), player.getName().getString()));
    }

    static String geometry(AbstractSelectionList<?> list) {
        return "x=" + list.getX() + " y=" + list.getY()
                + " w=" + list.getWidth() + " h=" + list.getHeight()
                + " visible=" + list.visible;
    }
}

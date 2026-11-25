package link.sharedworld.devhelper.e2e;

import net.minecraft.client.Minecraft;
import net.minecraftforge.api.distmarker.Dist;
import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.event.TickEvent;
import net.minecraftforge.fml.common.Mod;
import net.minecraftforge.fml.event.lifecycle.FMLClientSetupEvent;
import net.minecraftforge.fml.javafmlmod.FMLJavaModLoadingContext;
import net.minecraftforge.fml.loading.FMLEnvironment;

/**
 * Forge entrypoint shim for the loader-neutral e2e driver. Arming waits for
 * FMLClientSetupEvent like the main mod (the driver's init touches
 * SharedWorld singletons, which initialize there).
 */
@Mod("sharedworld_dev_e2e")
public final class SharedWorldE2eDriverForge {
    public SharedWorldE2eDriverForge() {
        if (FMLEnvironment.dist != Dist.CLIENT) {
            return;
        }
        FMLJavaModLoadingContext.get().getModEventBus().addListener((FMLClientSetupEvent event) -> event.enqueueWork(() -> {
            SharedWorldE2eDriver driver = new SharedWorldE2eDriver();
            if (driver.init()) {
                MinecraftForge.EVENT_BUS.addListener((TickEvent.ClientTickEvent tick) -> {
                    if (tick.phase == TickEvent.Phase.END) {
                        driver.tick(Minecraft.getInstance());
                    }
                });
            }
        }));
    }
}

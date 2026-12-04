package link.sharedworld.mixin;

import link.sharedworld.host.SharedWorldAuthenticationPolicy;
import link.sharedworld.host.SharedWorldHostServerGate;
import net.minecraft.server.MinecraftServer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Makes a hosted shared world authenticate its guests.
 *
 * <p>LAN worlds never verify sessions, so guests are assigned offline UUIDs
 * derived from their name while the host uses the real account UUID. A handoff
 * then swaps everyone's identity and they lose their inventory. Verifying the
 * session gives guests their real UUID (and skin) so both roles match.
 *
 * <p>Gated on {@link SharedWorldHostServerGate}, so a vanilla singleplayer world
 * is untouched.
 */
@Mixin(MinecraftServer.class)
abstract class MinecraftServerAuthenticationMixin {
    @Inject(method = "usesAuthentication", at = @At("RETURN"), cancellable = true)
    private void sharedworld$requireAuthenticatedGuests(CallbackInfoReturnable<Boolean> cir) {
        MinecraftServer server = (MinecraftServer) (Object) this;
        cir.setReturnValue(
                SharedWorldAuthenticationPolicy.requireAuthenticatedLogins(
                        cir.getReturnValueZ(),
                        SharedWorldHostServerGate.isManagedSharedWorldHost(server)
                )
        );
    }
}

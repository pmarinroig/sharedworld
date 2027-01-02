package link.sharedworld.mixin;

import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import org.junit.jupiter.api.Test;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;

final class E4steamSingleplayerOwnerCompatMixinTest {
    private static final String INTERMEDIARY_DESCRIPTOR =
            "isSingleplayerOwner(Lnet/minecraft/server/MinecraftServer;Lnet/minecraft/class_3222;)Z";
    private static final String NAMED_DESCRIPTOR =
            "isSingleplayerOwner(Lnet/minecraft/server/MinecraftServer;Lnet/minecraft/server/level/ServerPlayer;)Z";

    @Test
    void targetsE4steamMirrorWithPackagedRuntimeDescriptor() throws Exception {
        assertInjectTarget(E4steamSingleplayerOwnerCompatIntermediaryMixin.class, INTERMEDIARY_DESCRIPTOR);
    }

    @Test
    void targetsE4steamMirrorWithLoomRuntimeDescriptor() throws Exception {
        assertInjectTarget(E4steamSingleplayerOwnerCompatNamedMixin.class, NAMED_DESCRIPTOR);
    }

    @Test
    void mixinsDeclareNoNonPrivateStaticFields() {
        assertEquals(0, countNonPrivateStaticFields(E4steamSingleplayerOwnerCompatIntermediaryMixin.class));
        assertEquals(0, countNonPrivateStaticFields(E4steamSingleplayerOwnerCompatNamedMixin.class));
    }

    private static void assertInjectTarget(Class<?> mixinClass, String expectedMethod) throws NoSuchMethodException {
        Method handler = mixinClass.getDeclaredMethod(
                "sharedworld$applySharedWorldOwnerCheck",
                MinecraftServer.class,
                ServerPlayer.class,
                CallbackInfoReturnable.class
        );
        Inject inject = handler.getDeclaredAnnotation(Inject.class);
        assertNotNull(inject);
        assertArrayEquals(new String[]{expectedMethod}, inject.method());
        assertFalse(inject.remap());
    }

    private static long countNonPrivateStaticFields(Class<?> mixinClass) {
        long count = 0;
        for (Field field : mixinClass.getDeclaredFields()) {
            int modifiers = field.getModifiers();
            if (Modifier.isStatic(modifiers) && !Modifier.isPrivate(modifiers)) {
                count++;
            }
        }
        return count;
    }
}

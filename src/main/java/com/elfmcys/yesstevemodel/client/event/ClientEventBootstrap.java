package com.elfmcys.yesstevemodel.client.event;

import com.elfmcys.yesstevemodel.client.input.AnimationRouletteKey;
import com.elfmcys.yesstevemodel.client.input.DebugAnimationKey;
import com.elfmcys.yesstevemodel.client.input.ExtraAnimationKey;
import com.elfmcys.yesstevemodel.client.input.ExtraPlayerRenderKey;
import com.elfmcys.yesstevemodel.client.input.InputStateKey;
import com.elfmcys.yesstevemodel.client.input.PlayerModelToggleKey;
import com.elfmcys.yesstevemodel.client.renderer.RendererManager;
import com.elfmcys.yesstevemodel.event.EntityJoinCallbackEvent;
import net.fabricmc.api.EnvType;
import net.fabricmc.api.Environment;

import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientEntityEvents;
import net.minecraft.world.entity.player.Player;
import com.elfmcys.yesstevemodel.capability.PlayerCapability;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;

@Environment(EnvType.CLIENT)
public final class ClientEventBootstrap {

    private ClientEventBootstrap() {
    }

    private static final long UNLOADED_CAPABILITY_GRACE_MS = 60_000L;
    private static int pruneTicks;

    public static void register() {
        ClientEntityEvents.ENTITY_UNLOAD.register((entity, level) -> {
            if (entity instanceof Player player) {
                PlayerCapability.onEntityUnload(player);
            } else {
                // Раньше записи транспорта/снарядов не удалялись никогда: каждая стрела оставалась в памяти.
                com.elfmcys.yesstevemodel.capability.fabric.client.ProjectileCapabilityClientStore.remove(entity.getUUID());
                com.elfmcys.yesstevemodel.capability.fabric.client.VehicleCapabilityClientStore.remove(entity.getUUID());
            }
        });
        ClientTickEvents.END_CLIENT_TICK.register(client -> {
            if (++pruneTicks >= 200) {
                pruneTicks = 0;
                PlayerCapability.pruneUnloaded(UNLOADED_CAPABILITY_GRACE_MS);
            }
        });

        EntityJoinCallbackEvent.register();

        ClientSetupEvent.register();
        ClientTickEvent.register();
        ClientPlayerJoinNotification.register();
        ClientPlayerCloneEvent.register();
        AnimationLockEvent.register();
        PlayerSkinTextureManager.register();
        RendererManager.register();
        PlayerModelToggleKey.register();
        AnimationRouletteKey.register();
        DebugAnimationKey.register();
        ExtraPlayerRenderKey.register();
        ExtraAnimationKey.register();
        InputStateKey.register();
    }
}

package com.elfmcys.yesstevemodel.fabric.mixin;

import com.elfmcys.yesstevemodel.client.event.ShieldBlockCooldownEvent;
import net.minecraft.server.level.ServerPlayer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Fabric-замена тик-части Forge-хука ShieldBlockCooldownForgeHook: раз в тик уменьшает
 * счётчик ysm$shield_block_cooldown (молянг ysm.in_shield_block_cooldown, флаг 1024 пакета 21).
 */
@Mixin(ServerPlayer.class)
public abstract class ShieldBlockTickMixin {

    @Inject(remap = false, method = "tick", at = @At("HEAD"))
    private void ysm$shieldCooldownTick(CallbackInfo ci) {
        ShieldBlockCooldownEvent.onLivingTick((ServerPlayer) (Object) this);
    }
}

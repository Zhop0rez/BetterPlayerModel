package com.elfmcys.yesstevemodel.fabric.mixin;

import com.elfmcys.yesstevemodel.client.event.ShieldBlockCooldownEvent;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.damagesource.DamageSource;
import net.minecraft.world.entity.LivingEntity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Fabric-замена Forge ShieldBlockEvent: игрок заблокировал удар (щитом или другим предметом
 * с BlocksAttacks) -> ysm$shield_block_cooldown на 5 тиков, как в YSM.
 */
@Mixin(LivingEntity.class)
public abstract class ShieldBlockMixin {

    @Inject(remap = false, method = "applyItemBlocking", at = @At("RETURN"))
    private void ysm$onItemBlocking(ServerLevel level, DamageSource source, float amount, CallbackInfoReturnable<Float> cir) {
        if (cir.getReturnValueF() > 0.0f && (Object) this instanceof ServerPlayer player) {
            ShieldBlockCooldownEvent.onShieldBlock(player);
        }
    }
}

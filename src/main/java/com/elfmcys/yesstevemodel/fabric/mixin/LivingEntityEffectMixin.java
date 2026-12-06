package com.elfmcys.yesstevemodel.fabric.mixin;

import com.elfmcys.yesstevemodel.client.event.MobEffectEvent;
import net.minecraft.world.effect.MobEffectInstance;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Server-side effect hooks: forward effect changes to PlayerStateSynchronizer (flag 4),
 * so observers get effects without waiting for a full sync. 1.21.1 has per-instance onEffectRemoved.
 */
@Mixin(LivingEntity.class)
public abstract class LivingEntityEffectMixin {

    @Inject(method = "onEffectAdded", at = @At("TAIL"))
    private void ysm$onEffectAdded(MobEffectInstance instance, Entity source, CallbackInfo ci) {
        MobEffectEvent.onEffectAdded((LivingEntity) (Object) this, instance.getEffect().value(), instance.getAmplifier());
    }

    @Inject(method = "onEffectRemoved", at = @At("HEAD"))
    private void ysm$onEffectRemoved(MobEffectInstance instance, CallbackInfo ci) {
        MobEffectEvent.onEffectRemoved((LivingEntity) (Object) this, instance.getEffect().value());
    }
}

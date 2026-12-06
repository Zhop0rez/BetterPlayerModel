package com.elfmcys.yesstevemodel.fabric.mixin;

import com.elfmcys.yesstevemodel.client.event.ShieldBlockCooldownEvent;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.player.Player;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Fabric-замена Forge ShieldBlockEvent: в 1.21.1 LivingEntity.hurt вызывает hurtCurrentlyUsedShield
 * только когда isDamageSourceBlocked == true -> ysm$shield_block_cooldown на 5 тиков, как в YSM.
 */
@Mixin(Player.class)
public abstract class ShieldBlockMixin {

    @Inject(method = "hurtCurrentlyUsedShield", at = @At("HEAD"))
    private void ysm$onShieldBlock(float damage, CallbackInfo ci) {
        if ((Object) this instanceof ServerPlayer player) {
            ShieldBlockCooldownEvent.onShieldBlock(player);
        }
    }
}

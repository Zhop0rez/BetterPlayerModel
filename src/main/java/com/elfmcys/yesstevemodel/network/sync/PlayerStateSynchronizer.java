package com.elfmcys.yesstevemodel.network.sync;

import com.elfmcys.yesstevemodel.client.event.ShieldBlockCooldownEvent;
import com.elfmcys.yesstevemodel.geckolib3.core.molang.util.StringPool;
import com.elfmcys.yesstevemodel.network.NetworkHandler;
import com.elfmcys.yesstevemodel.network.message.S2CSyncPlayerStatePacket;
import com.elfmcys.yesstevemodel.util.TickCounter;
import it.unimi.dsi.fastutil.objects.Object2ByteArrayMap;
import it.unimi.dsi.fastutil.objects.Object2ByteMap;
import it.unimi.dsi.fastutil.objects.Object2ByteMaps;
import it.unimi.dsi.fastutil.objects.Object2FloatMap;
import net.minecraft.core.Holder;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.util.Mth;
import net.minecraft.world.effect.MobEffect;
import net.minecraft.world.effect.MobEffectInstance;
import net.minecraft.world.entity.ai.attributes.Attributes;
import net.minecraft.world.entity.player.Input;
import org.apache.commons.lang3.StringUtils;

import java.util.Collection;

public class PlayerStateSynchronizer {

    private TickCounter tickCounter;

    private boolean dirty;

    private boolean isFlying;

    private int experienceLevel = -1;

    private int health = -1;

    private int maxHealth = -1;

    private int foodLevel = -1;

    private float strafeInput = 0.0f;

    private float verticalInput = 0.0f;

    private float forwardInput = 0.0f;

    private boolean isShieldBlocking = false;

    private String syncedModelId = StringPool.EMPTY;

    private S2CSyncPlayerStatePacket syncMessage = new S2CSyncPlayerStatePacket(-1);

    public PlayerStateSynchronizer() {
        setDirty(false);
    }

    public void setDirty(boolean isDirty) {
        if (isDirty != this.dirty || this.tickCounter == null) {
            this.dirty = isDirty;
            if (this.dirty) {
                this.tickCounter = new TickCounter(3, 3.0f);
            } else {
                this.tickCounter = new TickCounter(4, 7.0f);
            }
        }
    }

    private S2CSyncPlayerStatePacket getOrCreateSyncMessage(ServerPlayer serverPlayer, boolean sendNow) {
        if (!sendNow || this.syncMessage.entityId != serverPlayer.getId()) {
            this.syncMessage.reset(serverPlayer.getId());
        }
        return this.syncMessage;
    }

    private void trySendSync(ServerPlayer serverPlayer) {
        if (!this.syncMessage.isEmpty() && this.tickCounter.tryIncrement()) {
            NetworkHandler.sendToTrackingEntityAndSelf(this.syncMessage, serverPlayer);
            this.syncMessage = new S2CSyncPlayerStatePacket(serverPlayer.getId());
        }
    }

    public void updateAndSync(ServerPlayer serverPlayer, boolean sendNow, boolean isDirty) {
        setDirty(isDirty);
        S2CSyncPlayerStatePacket message = getOrCreateSyncMessage(serverPlayer, sendNow);
        if (this.experienceLevel != serverPlayer.experienceLevel) {
            this.experienceLevel = serverPlayer.experienceLevel;
            if (sendNow) {
                message.setExperienceLevel(this.experienceLevel);
            }
        }
        if (this.isFlying != serverPlayer.getAbilities().flying) {
            this.isFlying = serverPlayer.getAbilities().flying;
            if (sendNow) {
                message.setFlying(this.isFlying);
            }
        }
        if (this.health != ((int) serverPlayer.getHealth())) {
            this.health = (int) serverPlayer.getHealth();
            if (sendNow) {
                message.setHealth(this.health);
            }
        }
        if (this.maxHealth != ((int) serverPlayer.getMaxHealth())) {
            this.maxHealth = (int) serverPlayer.getMaxHealth();
            if (sendNow) {
                message.setMaxHealth(this.maxHealth);
            }
        }
        if (this.foodLevel != serverPlayer.getFoodData().getFoodLevel()) {
            this.foodLevel = serverPlayer.getFoodData().getFoodLevel();
            if (sendNow) {
                message.setFoodLevel(this.foodLevel);
            }
        }
        float[] movement = movementInput(serverPlayer);
        if (this.strafeInput != movement[0]) {
            this.strafeInput = movement[0];
            if (sendNow) {
                message.setStrafeInput(this.strafeInput);
            }
        }
        if (this.verticalInput != serverPlayer.yya) {
            this.verticalInput = serverPlayer.yya;
            if (sendNow) {
                message.setVerticalInput(this.verticalInput);
            }
        }
        if (this.forwardInput != movement[1]) {
            this.forwardInput = movement[1];
            if (sendNow) {
                message.setForwardInput(this.forwardInput);
            }
        }
        boolean onCooldown = ShieldBlockCooldownEvent.isOnCooldown(serverPlayer);
        if (this.isShieldBlocking != onCooldown) {
            this.isShieldBlocking = onCooldown;
            if (sendNow) {
                message.setShieldBlockCooldown(this.isShieldBlocking);
            }
        }
        if (sendNow) {
            trySendSync(serverPlayer);
        }
    }

    public void syncEffectAdded(ServerPlayer serverPlayer, Holder<MobEffect> effect, int amplifier) {
        getOrCreateSyncMessage(serverPlayer, true).addEffect(effect, amplifier);
    }

    public void syncEffectRemoved(ServerPlayer serverPlayer, Holder<MobEffect> effect) {
        getOrCreateSyncMessage(serverPlayer, true).removeEffect(effect);
    }

    public void syncModelSwitch(ServerPlayer serverPlayer, boolean sendNow, String modelId) {
        if (!StringUtils.isEmpty(modelId) || !StringUtils.isEmpty(this.syncedModelId)) {
            this.syncedModelId = modelId;
            getOrCreateSyncMessage(serverPlayer, sendNow).setModelSwitch(modelId);
            if (sendNow) {
                trySendSync(serverPlayer);
            }
        }
    }

    public void syncMolangVars(ServerPlayer serverPlayer, boolean sendNow, int hashId, Object2FloatMap<String> variables) {
        if (!this.dirty && sendNow) {
            getOrCreateSyncMessage(serverPlayer, true).setMolangVars(hashId, variables);
            trySendSync(serverPlayer);
        }
    }

    public S2CSyncPlayerStatePacket buildFullSyncMessage(ServerPlayer serverPlayer, boolean resetMessage) {
        if (resetMessage) {
            this.syncMessage.reset(serverPlayer.getId());
        }
        S2CSyncPlayerStatePacket message = new S2CSyncPlayerStatePacket(serverPlayer.getId());
        message.markFullSync();
        message.setFlying(serverPlayer.getAbilities().flying);
        message.setExperienceLevel(serverPlayer.experienceLevel);
        message.setFoodLevel(serverPlayer.getFoodData().getFoodLevel());
        Collection<MobEffectInstance> activeEffects = serverPlayer.getActiveEffects();
        if (activeEffects.isEmpty()) {
            message.setEffects(Object2ByteMaps.emptyMap());
        } else if (activeEffects.size() == 1) {
            MobEffectInstance instance = activeEffects.iterator().next();
            message.setEffects(Object2ByteMaps.singleton(instance.getEffect(), (byte) (instance.getAmplifier() + 1)));
        } else {
            Holder<MobEffect>[] effectIds = new Holder[activeEffects.size()];
            byte[] amplifiers = new byte[activeEffects.size()];
            int i = 0;
            for (MobEffectInstance instance : activeEffects) {
                effectIds[i] = instance.getEffect();
                amplifiers[i] = (byte) (instance.getAmplifier() + 1);
                i++;
            }
            message.setEffects(new Object2ByteArrayMap<>(effectIds, amplifiers));
        }
        message.setHealth((int) serverPlayer.getHealth());
        message.setMaxHealth((int) serverPlayer.getMaxHealth());
        float[] movement = movementInput(serverPlayer);
        message.setStrafeInput(movement[0]);
        message.setVerticalInput(serverPlayer.yya);
        message.setForwardInput(movement[1]);
        if (ShieldBlockCooldownEvent.isOnCooldown(serverPlayer)) {
            message.setShieldBlockCooldown(true);
        }
        message.setModelSwitch(this.syncedModelId);
        return message;
    }

    /**
     * Ввод движения игрока для наблюдателей (query.xxa / query.zza удалённого игрока).
     * Ванильный сервер 1.21.2+ не заполняет xxa/zza у игрока: клиент присылает только нажатые кнопки
     * (ServerboundPlayerInputPacket -> getLastClientInput()). Повторяем расчёт LocalPlayer.applyInput:
     * вектор кнопок, нормализация, *0.98, *0.2 при использовании предмета (не верхом), *SNEAKING_SPEED
     * крадучись/ползком, затем «квадратная» коррекция диагоналей (modifyInputSpeedForSquareMovement).
     * Возвращает {strafe (xxa), forward (zza)}.
     */
    private static float[] movementInput(ServerPlayer serverPlayer) {
        Input input = serverPlayer.getLastClientInput();
        float x = (input.left() ? 1.0f : 0.0f) - (input.right() ? 1.0f : 0.0f);
        float z = (input.forward() ? 1.0f : 0.0f) - (input.backward() ? 1.0f : 0.0f);
        if (x == 0.0f && z == 0.0f) {
            return NO_INPUT;
        }
        float scale = 0.98f / Mth.sqrt(x * x + z * z);
        if (serverPlayer.isUsingItem() && !serverPlayer.isPassenger()) {
            scale *= 0.2f;
        }
        if (serverPlayer.isCrouching() || serverPlayer.isVisuallyCrawling()) {
            scale *= (float) serverPlayer.getAttributeValue(Attributes.SNEAKING_SPEED);
        }
        x *= scale;
        z *= scale;
        float length = Mth.sqrt(x * x + z * z);
        if (length <= 0.0f) {
            return NO_INPUT;
        }
        float dx = x / length;
        float dz = z / length;
        float toSquare = 1.0f / Math.max(Math.abs(dx), Math.abs(dz));
        float squared = Math.min(length * toSquare, 1.0f);
        return new float[]{dx * squared, dz * squared};
    }

    private static final float[] NO_INPUT = {0.0f, 0.0f};
}

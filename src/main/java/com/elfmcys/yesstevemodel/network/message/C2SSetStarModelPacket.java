package com.elfmcys.yesstevemodel.network.message;

import com.elfmcys.yesstevemodel.capability.StarModelsCapability;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.server.level.ServerPlayer;
import rip.ysm.api.network.PacketContext;

public class C2SSetStarModelPacket {

    private static final int MAX_MODEL_ID_LENGTH = 256;
    private static final int MAX_STAR_MODELS = 512;

    private final String modelId;

    private final boolean isAdd;

    private C2SSetStarModelPacket(String modelId, boolean isAdd) {
        this.modelId = modelId;
        this.isAdd = isAdd;
    }

    public static C2SSetStarModelPacket add(String modelId) {
        return new C2SSetStarModelPacket(modelId, true);
    }

    public static C2SSetStarModelPacket remove(String modelId) {
        return new C2SSetStarModelPacket(modelId, false);
    }

    public static void encode(C2SSetStarModelPacket message, FriendlyByteBuf buf) {
        buf.writeUtf(message.modelId);
        buf.writeBoolean(message.isAdd);
    }

    public static C2SSetStarModelPacket decode(FriendlyByteBuf buf) {
        return new C2SSetStarModelPacket(buf.readUtf(MAX_MODEL_ID_LENGTH), buf.readBoolean());
    }

    public static void handle(C2SSetStarModelPacket message, PacketContext ctx) {
        if (ctx.isServerSide()) {
            ctx.enqueueWork(() -> {
                ServerPlayer sender = ctx.getSender();
                if (sender == null || !com.elfmcys.yesstevemodel.network.ServerPacketRateLimiter.tryAcquire(sender, com.elfmcys.yesstevemodel.network.ServerPacketRateLimiter.Kind.STAR_MODEL)) {
                    return;
                }
                handleCapability(message, sender);
            });
        }
    }

    private static void handleCapability(C2SSetStarModelPacket message, ServerPlayer sender) {
        StarModelsCapability.get(sender).ifPresent(cap -> {
            if (message.isAdd) {
                // Только существующие модели и не больше MAX_STAR_MODELS: иначе NBT игрока растёт без ограничений.
                if (cap.getStarModels().size() >= MAX_STAR_MODELS
                        || !com.elfmcys.yesstevemodel.model.ServerModelManager.getServerModelInfo().containsKey(message.modelId)) {
                    return;
                }
                cap.addModel(message.modelId);
            } else {
                cap.removeModel(message.modelId);
            }
        });
    }
}

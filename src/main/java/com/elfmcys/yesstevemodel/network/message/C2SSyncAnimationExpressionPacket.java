package com.elfmcys.yesstevemodel.network.message;

import com.elfmcys.yesstevemodel.network.NetworkHandler;
import com.elfmcys.yesstevemodel.network.ServerPacketRateLimiter;
import it.unimi.dsi.fastutil.floats.FloatArrayList;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.server.level.ServerPlayer;
import rip.ysm.api.network.PacketContext;

public class C2SSyncAnimationExpressionPacket {

    private static final int MAX_FLOAT_VALUES = 64;

    private final FloatArrayList floatData;

    public C2SSyncAnimationExpressionPacket(FloatArrayList floatData) {
        this.floatData = floatData;
    }

    public static void encode(C2SSyncAnimationExpressionPacket message, FriendlyByteBuf buf) {
        buf.writeByte(message.floatData.size());
        for (Float floatDatum : message.floatData) {
            buf.writeFloat(floatDatum);
        }
    }

    public static C2SSyncAnimationExpressionPacket decode(FriendlyByteBuf buf) {
        int size = buf.readUnsignedByte();
        if (size > MAX_FLOAT_VALUES) {
            throw new IllegalArgumentException("Animation expression sync is too large: " + size);
        }
        FloatArrayList floatArrayList = new FloatArrayList(size);
        for (int i = 0; i < size; i++) {
            floatArrayList.add(buf.readFloat());
        }
        return new C2SSyncAnimationExpressionPacket(floatArrayList);
    }

    public static void handle(C2SSyncAnimationExpressionPacket message, PacketContext ctx) {
        ServerPlayer sender = ctx.getSender();
        if (ctx.isServerSide() && sender != null) {
            if (!ServerPacketRateLimiter.tryAcquire(sender, ServerPacketRateLimiter.Kind.SYNC_EXPRESSION)) {
                return;
            }
            ctx.enqueueWork(() -> NetworkHandler.sendToTrackingEntityAndSelf(new S2CSyncAnimationExpressionPacket(sender.getId(), message.floatData), sender));
        }
    }
}

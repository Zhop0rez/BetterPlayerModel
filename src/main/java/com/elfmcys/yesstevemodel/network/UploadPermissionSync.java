package com.elfmcys.yesstevemodel.network;

import com.elfmcys.yesstevemodel.model.ServerModelManager;
import com.elfmcys.yesstevemodel.network.message.S2CVersionCheckPacket;
import net.minecraft.server.level.ServerPlayer;

import java.util.Map;
import java.util.WeakHashMap;

/**
 * Право на загрузку моделей клиент узнаёт из S2CVersionCheckPacket, который раньше уходил только при входе:
 * после /op, /deop или смены ModelUploadPermissionLevel игроку нужно было перезайти.
 * Здесь запоминается последнее отправленное значение, и раз в секунду (тик сервера) оно сверяется с текущим;
 * при изменении пакет отправляется повторно. Повторный пакет безопасен: версия канала уже выставлена
 * (setChannelVersion -> compareAndSet), клиент лишь обновляет allowUpload, его ответ сервер игнорирует.
 * Только серверный поток.
 */
public final class UploadPermissionSync {

    private static final Map<ServerPlayer, Boolean> SENT = new WeakHashMap<>();

    private UploadPermissionSync() {
    }

    public static void onSent(ServerPlayer player, boolean allowUpload) {
        SENT.put(player, allowUpload);
    }

    public static void check(ServerPlayer player) {
        Boolean sent = SENT.get(player);
        if (sent == null) {
            return;
        }
        if (sent != ServerModelManager.isModelUploadAllowed(player)) {
            NetworkHandler.sendToClientPlayer(new S2CVersionCheckPacket(player), player);
        }
    }
}

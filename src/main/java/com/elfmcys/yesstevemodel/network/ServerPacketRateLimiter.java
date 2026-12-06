package com.elfmcys.yesstevemodel.network;

import net.minecraft.server.level.ServerPlayer;

import java.util.Collections;
import java.util.Map;
import java.util.WeakHashMap;

/**
 * Простой token bucket на игрока для C2S-пакетов, которые сервер ретранслирует другим клиентам
 * или которые меняют состояние модели. Лишние пакеты молча отбрасываются.
 * Ключ - объект ServerPlayer в WeakHashMap, поэтому записи исчезают вместе с игроком.
 */
public final class ServerPacketRateLimiter {
    public enum Kind {
        EXECUTE_MOLANG(10, 20),
        SYNC_EXPRESSION(60, 120),
        PLAY_ANIMATION(10, 20),
        SWITCH_MODEL(5, 10),
        STAR_MODEL(10, 20),
        FEEDBACK(60, 120);

        private final double perSecond;
        private final double burst;

        Kind(double perSecond, double burst) {
            this.perSecond = perSecond;
            this.burst = burst;
        }
    }

    private static final class Bucket {
        double tokens;
        long lastNanos;
    }

    private static final Map<ServerPlayer, Bucket[]> BUCKETS = Collections.synchronizedMap(new WeakHashMap<>());

    private ServerPacketRateLimiter() {
    }

    public static boolean tryAcquire(ServerPlayer player, Kind kind) {
        if (player == null) {
            return false;
        }
        long now = System.nanoTime();
        synchronized (BUCKETS) {
            Bucket[] buckets = BUCKETS.computeIfAbsent(player, ignored -> new Bucket[Kind.values().length]);
            Bucket bucket = buckets[kind.ordinal()];
            if (bucket == null) {
                bucket = new Bucket();
                bucket.tokens = kind.burst;
                bucket.lastNanos = now;
                buckets[kind.ordinal()] = bucket;
            }
            double elapsedSeconds = (now - bucket.lastNanos) / 1_000_000_000.0D;
            bucket.lastNanos = now;
            bucket.tokens = Math.min(kind.burst, bucket.tokens + elapsedSeconds * kind.perSecond);
            if (bucket.tokens < 1.0D) {
                return false;
            }
            bucket.tokens -= 1.0D;
            return true;
        }
    }
}

package com.example.bpmplugin;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import org.bukkit.entity.Player;
import rip.ysm.security.YSMByteBuf;
import rip.ysm.security.YsmCrypt;

import java.util.Arrays;
import java.security.SecureRandom;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Semaphore;
import java.util.Comparator;

public class YsmSessionManager {

    private static final SecureRandom RANDOM = new SecureRandom();
    private static final int UPLOAD_CHUNK_SIZE = 16_000;
    private static final int MAX_CLIENT_UPLOAD_BYTES = 512 * 1024 * 1024;
    private static final int MAX_ACTIVE_UPLOADS_PER_PLAYER = 1;
    private static final int MAX_ACTIVE_UPLOAD_SESSIONS = 8;
    private static final long UPLOAD_SESSION_TIMEOUT_MS = 120_000L;
    private static final long UPLOAD_RATE_WINDOW_MS = 1_000L;
    private static final int MAX_MODEL_ID_LENGTH = 256;
    private static final int MAX_FILE_NAME_LENGTH = 256;
    private static final int MAX_EXPRESSION_VALUES = 64;
    private static final short MODEL_SWITCH_FLAG = 2048;
    private static final byte[] CLIENT_KEY = createClientKey();
    public static byte[] SERVER_KEY = new byte[56];

    public static class PlayerSyncState {
        public int step = 0;
        public long lastActiveMs = 0;
        public byte[] key1; // Server-generated key
        public byte[] clientKey = Arrays.copyOf(CLIENT_KEY, CLIENT_KEY.length);
        public byte[] clientNextKey;
        public String modelId = "default";
        public String textureId = "default";
        public String animationId = "";
        public java.util.Queue<PendingTransfer> transferQueue = new java.util.concurrent.ConcurrentLinkedQueue<>();
        public PendingTransfer currentTransfer = null;
        public long tokens = 0;
        // Netty-канал игрока (io.netty.channel.Channel) для проверки isWritable; ищется рефлексией, см. playerChannel.
        public Object channel;
        // The Paper bridge has no client-side "models are ready" acknowledgement.
        // Use a generation to keep bounded compatibility resyncs from overlapping.
        public long modelStateResyncGeneration = 0;
        public boolean resyncAfterTransfers = false;
        // Защита пакетов 04: один ответ на каждый отправленный каталог 03, без повторной отправки тех же моделей.
        public int pendingCatalogReplies = 0;
        public final Set<UUID> sentModelHashes = new HashSet<>();
        public long handshakeStartedMs = 0;
        // Лимиты частоты для ретранслируемых пакетов (token bucket).
        public final RateBucket expressionBucket = new RateBucket(60, 120);
        public final RateBucket animationBucket = new RateBucket(10, 20);
        public final RateBucket switchBucket = new RateBucket(5, 10);
        public final RateBucket feedbackBucket = new RateBucket(60, 120);
        // Последние отправленные значения для дельта-синхронизации S2CSyncPlayerStatePacket (ID 21).
        public int lastFlying = -1;
        public int lastLevel = Integer.MIN_VALUE;
        public int lastFood = Integer.MIN_VALUE;
        public int lastHealth = Integer.MIN_VALUE;
        public int lastMaxHealth = Integer.MIN_VALUE;
        public int lastShield = -1;
        // Статистика DAMAGE_BLOCKED_BY_SHIELD на прошлом проходе: рост = игрок заблокировал удар.
        public int lastBlockedStat = -1;
        // Ввод движения (байт -127..127, как в пакете): strafe = query.xxa, forward = query.zza.
        public int lastStrafe = Integer.MIN_VALUE;
        // Последнее отправленное клиенту право на загрузку (S2CVersionCheckPacket): -1 = ещё не отправляли.
        public int lastUploadAllowed = -1;
        public int lastForward = Integer.MIN_VALUE;
        // Эффекты: сетевой id эффекта -> amplifier+1 (как в PlayerStateSynchronizer мода).
        public Map<Integer, Integer> lastEffects = null;
        // Molang-переменные из C2SCompleteFeedbackPacket (ID 15) для полной синхронизации новым наблюдателям.
        public int molangHashId = 0;
        public final java.util.LinkedHashMap<String, Float> molangVars = new java.util.LinkedHashMap<>();
    }

    /** Простой token bucket; вызывается только из главного потока сервера. */
    public static final class RateBucket {
        private final double perSecond;
        private final double burst;
        private double tokens;
        private long lastNanos = System.nanoTime();

        RateBucket(double perSecond, double burst) {
            this.perSecond = perSecond;
            this.burst = burst;
            this.tokens = burst;
        }

        boolean tryAcquire() {
            long now = System.nanoTime();
            tokens = Math.min(burst, tokens + (now - lastNanos) / 1_000_000_000.0D * perSecond);
            lastNanos = now;
            if (tokens < 1.0D) {
                return false;
            }
            tokens -= 1.0D;
            return true;
        }
    }

    class PendingTransfer {
        public ServerModel sm;
        public byte[] encryptedPayload; // берётся из sm.encryptedPayload, когда он готов
        public int offset;
        public PendingTransfer(ServerModel sm) {
            this.sm = sm;
            this.offset = 0;
        }
    }

    public static class UploadSession {
        public long uploadId;
        public java.util.UUID uploaderId;
        public String modelId;
        public String fileName;
        public int totalBytes;
        public String sha256;
        public byte[] fileData;
        public int bytesReceived;
        public boolean failed;
        public long createdAtMs;
        public long lastActivityMs;
        public long chunkWindowStartedMs;
        public int chunksInWindow;
    }

    public static class ServerModel {
        public String modelId;
        public long hash1;
        public long hash2;
        public byte[] data;
        public String defaultTexture = "default";
        public List<String> textureIds = List.of();
        public List<String> extraAnimationIds = List.of();
        public Map<String, List<String>> classifiedAnimationIds = Map.of();
        /**
         * Зашифрованный пакет модели (encryptServerCache не зависит от игрока), считается один раз
         * в фоновом потоке. Раньше zstd+шифрование выполнялись на главном потоке на каждый запрос 04.
         */
        public volatile byte[] encryptedPayload;
        public volatile boolean payloadFailed;
        public final java.util.concurrent.atomic.AtomicBoolean payloadPreparing = new java.util.concurrent.atomic.AtomicBoolean();

        public UUID hashKey() {
            return new UUID(hash1, hash2);
        }
    }

    private enum UploadImportKind {
        YSM,
        ZIP,
        SEVEN_ZIP,
        UNKNOWN
    }

    private final Map<UUID, PlayerSyncState> sessions = new ConcurrentHashMap<>();
    private final Map<Long, UploadSession> uploadSessions = new ConcurrentHashMap<>();
    private final Map<String, ServerModel> serverModels = new ConcurrentHashMap<>();
    private final Map<UUID, Set<UUID>> trackedViewersByTarget = new ConcurrentHashMap<>();
    private final Map<UUID, Set<UUID>> trackedTargetsByViewer = new ConcurrentHashMap<>();
    private final Set<String> processingModelIds = ConcurrentHashMap.newKeySet();
    
    private final BetterPlayerModelPlugin plugin;
    private final java.io.File modelsDir;

    private final org.bukkit.NamespacedKey MODEL_KEY;
    private final org.bukkit.NamespacedKey TEXTURE_KEY;

    private long globalTokens = 0;
    // Запас токенов не больше двух тиков: после простоя в канал не уходит сразу секунда данных.
    private static final int BANDWIDTH_BURST_TICKS = 2;
    private int stateSyncTick = 0;

    // Флаги S2CSyncPlayerStatePacket (см. мод: network/message/S2CSyncPlayerStatePacket).
    private static final int STATE_FULL_SYNC = 1;
    private static final int STATE_FLYING = 2;
    private static final int STATE_EFFECTS = 4;
    private static final int STATE_XP_LEVEL = 8;
    private static final int STATE_FOOD = 16;
    private static final int STATE_HEALTH = 32;
    private static final int STATE_MAX_HEALTH = 64;
    private static final int STATE_STRAFE_INPUT = 128;
    private static final int STATE_FORWARD_INPUT = 512;
    private static final int STATE_SHIELD_COOLDOWN = 1024;
    private static final int STATE_MOLANG_VARS = 4096;
    private static final int STATE_SYNC_INTERVAL_TICKS = 5;
    private static final int MAX_FEEDBACK_ENTRIES = 128;
    private static final int MAX_FEEDBACK_KEY_BYTES = 256;
    private static final int MAX_STORED_MOLANG_VARS = 1024;
    private long globalBytesPerTick;
    private long playerBytesPerTick;
    private final Semaphore modelProcessingPermits;
    private final java.util.concurrent.atomic.AtomicBoolean reloading = new java.util.concurrent.atomic.AtomicBoolean();
    // Модели, загруженные игроками во время /bpm reload: скан мог их не увидеть, при подмене каталога они сохраняются.
    private final Set<String> modelsAddedDuringReload = new HashSet<>();
    private final java.util.concurrent.atomic.AtomicLong processingBytes = new java.util.concurrent.atomic.AtomicLong();
    private static final long MAX_MODEL_FILE_BYTES = 512L * 1024L * 1024L;
    // Отдельный ограниченный пул для подготовки пакетов моделей (общий async-пул Bukkit не ограничен по потокам).
    private final java.util.concurrent.ExecutorService payloadExecutor = java.util.concurrent.Executors.newFixedThreadPool(
            Math.max(1, Math.min(2, Runtime.getRuntime().availableProcessors() - 1)), runnable -> {
                Thread thread = new Thread(runnable, "PaperBPM payload worker");
                thread.setDaemon(true);
                thread.setPriority(Thread.NORM_PRIORITY - 1);
                return thread;
            });

    public YsmSessionManager(BetterPlayerModelPlugin plugin) {
        this.plugin = plugin;
        this.MODEL_KEY = new org.bukkit.NamespacedKey(plugin, "ysm_model_id");
        this.TEXTURE_KEY = new org.bukkit.NamespacedKey(plugin, "ysm_texture_id");
        this.modelsDir = new java.io.File(plugin.getDataFolder(), "models");
        if (!this.modelsDir.exists()) {
            this.modelsDir.mkdirs();
        }

        java.io.File keyFile = new java.io.File(plugin.getDataFolder(), "server_key.dat");
        if (keyFile.exists()) {
            try {
                byte[] readKey = java.nio.file.Files.readAllBytes(keyFile.toPath());
                if (readKey.length == 56) {
                    System.arraycopy(readKey, 0, SERVER_KEY, 0, 56);
                } else {
                    RANDOM.nextBytes(SERVER_KEY);
                    java.nio.file.Files.write(keyFile.toPath(), SERVER_KEY);
                }
            } catch (Exception e) {
                plugin.getLogger().severe("Failed to read server_key.dat: " + e.getMessage());
                RANDOM.nextBytes(SERVER_KEY);
            }
        } else {
            try {
                RANDOM.nextBytes(SERVER_KEY);
                java.nio.file.Files.write(keyFile.toPath(), SERVER_KEY);
            } catch (Exception e) {
                plugin.getLogger().severe("Failed to write server_key.dat: " + e.getMessage());
            }
        }

        long globalMbps = plugin.getConfig().getLong("network.global-bandwidth-limit", 100);
        long playerMbps = plugin.getConfig().getLong("network.player-bandwidth-limit", 5);
        this.globalBytesPerTick = (globalMbps * 1000000L) / 8L / 20L;
        this.playerBytesPerTick = (playerMbps * 1000000L) / 8L / 20L;
        // Не больше одного импорта на ГБ -Xmx: компиляция держит в памяти несколько копий модели.
        long gib = Math.max(1L, Runtime.getRuntime().maxMemory() / (1024L * 1024L * 1024L));
        int cpuPermits = Math.max(1, Runtime.getRuntime().availableProcessors() - 1);
        this.modelProcessingPermits = new Semaphore((int) Math.max(1L, Math.min(cpuPermits, gib)));

        loadModelsFromDisk();

        // Bukkit player and networking APIs must stay on the server thread.
        plugin.getServer().getScheduler().runTaskTimer(plugin, this::processNetworkQueues, 1L, 1L);
        effectIdsAvailable(); // разрешаем id эффектов сразу, чтобы результат был виден в логе запуска
        movementInputAvailable();
    }

    private static byte[] createClientKey() {
        byte[] key = new byte[56];
        new Random(114514).nextBytes(key);
        return key;
    }

    private void loadModelsFromDisk() {
        serverModels.putAll(buildModelCatalog());
        warmPayloads(serverModels.values());
    }

    /** Готовит зашифрованные пакеты моделей в фоне, чтобы первый запрос 04 не ждал. */
    private void warmPayloads(java.util.Collection<ServerModel> models) {
        for (ServerModel model : List.copyOf(models)) {
            ensurePayloadAsync(model);
        }
    }

    private void ensurePayloadAsync(ServerModel sm) {
        if (sm.encryptedPayload != null || sm.payloadFailed || !sm.payloadPreparing.compareAndSet(false, true)) {
            return;
        }
        try {
            payloadExecutor.execute(() -> {
                try {
                    sm.encryptedPayload = prepareEncryptedPayload(sm);
                } catch (Throwable t) {
                    sm.payloadFailed = true;
                    plugin.getLogger().log(java.util.logging.Level.WARNING, "Could not prepare model " + sm.modelId + " for sending", t);
                }
            });
        } catch (java.util.concurrent.RejectedExecutionException shuttingDown) {
            sm.payloadPreparing.set(false);
        }
    }

    public void shutdown() {
        payloadExecutor.shutdownNow();
    }

    /**
     * Scans the models folder and compiles every model into a fresh map.
     * <p>
     * This is the slow part of loading. It only reads disk and returns a new map,
     * never touching shared state or Bukkit APIs, so it is safe to run off the main
     * thread — which is exactly what {@link #reload} does to avoid the Paper watchdog.
     */
    private Map<String, ServerModel> buildModelCatalog() {
        Map<String, ServerModel> result = new LinkedHashMap<>();
        if (!modelsDir.exists()) return result;
        try {
            java.nio.file.Path modelsPath = modelsDir.toPath();
            // FIX: wrap Files.walk in try-with-resources to avoid file handle leak on Windows
            try (java.util.stream.Stream<java.nio.file.Path> walk = java.nio.file.Files.walk(modelsPath)) {
                java.nio.file.Path[] modelPaths = walk.filter(p -> {
                    UploadImportKind importKind = importKindFromFileName(p.getFileName().toString());
                    return importKind == UploadImportKind.YSM || importKind == UploadImportKind.ZIP;
                }).sorted(Comparator.comparing(p -> modelsPath.relativize(p).toString(), String.CASE_INSENSITIVE_ORDER))
                        .toArray(java.nio.file.Path[]::new);
                for (java.nio.file.Path path : modelPaths) {
                    try {
                        loadCatalogEntry(modelsPath, path, result);
                    } catch (Throwable t) {
                        // Один битый/огромный файл больше не обрывает скан всего каталога.
                        plugin.getLogger().warning("Skipping model " + path.getFileName() + ": " + t);
                    }
                }
            }
        } catch (Exception e) {
            plugin.getLogger().severe("Failed to load models: " + e.getMessage());
        }
        return result;
    }

    private void loadCatalogEntry(java.nio.file.Path modelsPath, java.nio.file.Path path, Map<String, ServerModel> result) throws Exception {
        {
            {
                {
                    // A ZIP may be replaced by its compiled .ysm form while this
                    // snapshot is being processed.  Do not let that stale entry abort
                    // the complete catalog scan.
                    if (!java.nio.file.Files.isRegularFile(path)) {
                        return;
                    }
                    if (java.nio.file.Files.size(path) > MAX_MODEL_FILE_BYTES) {
                        plugin.getLogger().warning("Skipping model larger than " + (MAX_MODEL_FILE_BYTES >> 20) + " MiB: " + path.getFileName());
                        return;
                    }
                    byte[] data = java.nio.file.Files.readAllBytes(path);

                    String relativePath = modelsPath.relativize(path).toString().replace('\\', '/');
                    String modelId = normalizeUploadedModelId(relativePath);
                    if (modelId == null) {
                        plugin.getLogger().warning("Skipping model with invalid id: " + relativePath);
                        return;
                    }
                    if (isReservedModelId(modelId)) {
                        plugin.getLogger().warning("Skipping model with reserved id 'default' (the client bundles its own): " + relativePath);
                        return;
                    }
                    if (result.containsKey(modelId)) {
                        // .ysm/.zip пара с одним ID: раньше ZIP компилировался поверх уже загруженного .ysm и удалялся.
                        plugin.getLogger().warning("Ignoring duplicate model ID: " + modelId + " (" + relativePath + ")");
                        return;
                    }

                    try {
                        byte[] compiled = compileModelToYsm(data, modelId);
                        if (compiled != null) {
                            byte[] finalData = new byte[compiled.length + 4];
                            finalData[0] = 'Y'; finalData[1] = 'S'; finalData[2] = 'M'; finalData[3] = 'M';
                            System.arraycopy(compiled, 0, finalData, 4, compiled.length);
                            data = finalData;

                            // Save as .ysm if it was a zip or legacy model
                            java.nio.file.Path sourcePath = path;
                            path = resolveModelOutput(modelId);
                            if (java.nio.file.Files.exists(path) && !java.nio.file.Files.isSameFile(path, sourcePath)) {
                                plugin.getLogger().warning("Not overwriting existing " + path.getFileName() + " with compiled " + sourcePath.getFileName() + "; remove one of them.");
                                return;
                            }
                            // FIX: write to disk FIRST, then compute hash — so disk and memory are always consistent
                            writeAtomically(path, data);
                            if (importKindFromFileName(sourcePath.getFileName().toString()) == UploadImportKind.ZIP) {
                                java.nio.file.Files.deleteIfExists(sourcePath);
                            }
                            plugin.getLogger().info("Compiled model to YSMM format 32: " + modelId);
                        }
                    } catch (Exception e) {
                        plugin.getLogger().warning("Failed to compile model " + modelId + " from disk: " + e.getMessage());
                        return;
                    }

                    ServerModel sm = createServerModel(modelId, data);
                    result.put(sm.modelId, sm);
                    plugin.getLogger().info("Loaded model from disk: " + sm.modelId);
                }
            }
        }
    }

    /**
     * Hot-reload: re-reads config.yml, re-scans the models folder and pushes the
     * refreshed catalog to every online player that has finished the handshake.
     * Triggered from the {@code /bpm reload} console command.
     * <p>
     * The model scan/compile is the slow part, so it runs on an async worker. Only
     * the cheap map swap and the packet resync touch the server thread, which keeps
     * the reload from tripping the Paper watchdog.
     *
     * @param onComplete called on the server thread with a short summary; the same
     *                   summary is also printed to the console (STDOUT)
     */
    public void reload(java.util.function.Consumer<String> onComplete) {
        if (!reloading.compareAndSet(false, true)) {
            String busy = "Reload is already running.";
            plugin.getLogger().info(busy);
            if (onComplete != null) {
                onComplete.accept(busy);
            }
            return;
        }
        modelsAddedDuringReload.clear();
        // Re-read config.yml and recompute the throttling budgets (cheap, main thread).
        try {
            plugin.reloadConfig();
        } catch (Throwable t) {
            plugin.getLogger().warning("Failed to reload config.yml: " + t.getMessage());
        }
        long globalMbps = plugin.getConfig().getLong("network.global-bandwidth-limit", 100);
        long playerMbps = plugin.getConfig().getLong("network.player-bandwidth-limit", 5);
        this.globalBytesPerTick = (globalMbps * 1000000L) / 8L / 20L;
        this.playerBytesPerTick = (playerMbps * 1000000L) / 8L / 20L;

        // Heavy part off the main thread so the server keeps ticking.
        plugin.getServer().getScheduler().runTaskAsynchronously(plugin, () -> {
            Map<String, ServerModel> fresh;
            try {
                fresh = buildModelCatalog();
            } catch (Throwable t) {
                plugin.getLogger().severe("Reload failed while scanning models: " + t.getMessage());
                reloading.set(false);
                return;
            }

            // Cheap part back on the server thread: swap the catalog and resync players.
            plugin.getServer().getScheduler().runTask(plugin, () -> {
                int previous = serverModels.size();
                // Модели, загруженные игроками во время скана, сохраняем.
                for (String addedId : modelsAddedDuringReload) {
                    ServerModel added = serverModels.get(addedId);
                    if (added != null && !fresh.containsKey(addedId)) {
                        fresh.put(addedId, added);
                    }
                }
                modelsAddedDuringReload.clear();
                // Подмена без пустого окна: каталог никогда не виден пустым.
                serverModels.keySet().retainAll(fresh.keySet());
                serverModels.putAll(fresh);
                int loaded = serverModels.size();
                reloading.set(false);
                warmPayloads(fresh.values());

                int resynced = 0;
                for (Player player : plugin.getServer().getOnlinePlayers()) {
                    PlayerSyncState state = sessions.get(player.getUniqueId());
                    if (state == null || state.step < 2) {
                        continue;
                    }
                    try {
                        sendPacket03(player, state);
                        resynced++;
                    } catch (Exception e) {
                        plugin.getLogger().warning("Failed to resend catalog to " + player.getName() + ": " + e.getMessage());
                    }
                }

                String summary = "Reloaded " + loaded + " model(s) (was " + previous + "), re-synced " + resynced + " player(s).";
                plugin.getLogger().info(summary);
                if (onComplete != null) {
                    onComplete.accept(summary);
                }
            });
        });
    }

    private byte[] compileModelToYsm(byte[] rawData, String modelId) throws Exception {
        if (rawData.length >= 4 && rawData[0] == 'Y' && rawData[1] == 'S' && rawData[2] == 'M' && rawData[3] == 'M') {
            return null; // Already compiled to YSMM format 32
        }

        if (rawData.length >= 4 && rawData[0] == 0x50 && rawData[1] == 0x4B && rawData[2] == 0x03 && rawData[3] == 0x04) {
            java.nio.file.Path tempFile = java.nio.file.Files.createTempFile("ysm_upload_", ".zip");
            try {
                java.nio.file.Files.write(tempFile, rawData);
                try (com.elfmcys.yesstevemodel.resource.YSMFolderDeserializer deserializer = new com.elfmcys.yesstevemodel.resource.YSMFolderDeserializer(tempFile)) {
                    com.elfmcys.yesstevemodel.resource.pojo.RawYsmModel rawModel = deserializer.deserialize();
                    return compileRawModel(rawModel);
                }
            } finally {
                java.nio.file.Files.deleteIfExists(tempFile);
            }
        }

        int ysmCryptoVersion = rip.ysm.legacy.YesModelUtils.getYsmCryptoVersion(rawData);
        if (ysmCryptoVersion == 1 || ysmCryptoVersion == 2) {
            java.util.Map<String, byte[]> input = rip.ysm.legacy.YesModelUtils.input(rawData);
            try (com.elfmcys.yesstevemodel.resource.YSMFolderDeserializer deserializer = new com.elfmcys.yesstevemodel.resource.YSMFolderDeserializer(input)) {
                com.elfmcys.yesstevemodel.resource.pojo.RawYsmModel rawModel = deserializer.deserialize();
                return compileRawModel(rawModel);
            }
        }

        // Check for raw format-32 binary (client uploads without YSMM prefix)
        // First 4 bytes = format dword = 32 (0x20 0x00 0x00 0x00 in little-endian)
        if (rawData.length >= 4 && rawData[0] == 0x20 && rawData[1] == 0x00 && rawData[2] == 0x00 && rawData[3] == 0x00) {
            // Already raw format-32 bytes — return as-is (caller adds YSMM prefix)
            return java.util.Arrays.copyOf(rawData, rawData.length);
        }

        try {
            byte[] decrypted = rip.ysm.security.YsmCrypt.decryptYsmFile(rawData);
            // Use single-arg constructor: it reads and CONSUMES the 4-byte format dword
            // before parsing the body (the explicit-format constructor does NOT skip them)
            try (com.elfmcys.yesstevemodel.resource.YSMBinaryDeserializer deserializer = new com.elfmcys.yesstevemodel.resource.YSMBinaryDeserializer(decrypted)) {
                com.elfmcys.yesstevemodel.resource.pojo.RawYsmModel rawModel = deserializer.deserializeKeepOpen();
                deserializer.parseYSMFooter(rawModel);
                return compileRawModel(rawModel);
            }
        } catch (Exception e) {
            throw new Exception("File is neither a ZIP archive, nor a legacy model, nor a valid encrypted Crypto V3 model.", e);
        }
    }

    private byte[] compileRawModel(com.elfmcys.yesstevemodel.resource.pojo.RawYsmModel rawModel) throws Exception {
        try (rip.ysm.security.YSMByteBuf serialized = com.elfmcys.yesstevemodel.resource.YSMBinarySerializer.serialize(rawModel, 32, true)) {
            io.netty.buffer.ByteBuf raw = serialized.getRawBuf();
            byte[] subArr = new byte[raw.readableBytes()];
            raw.getBytes(raw.readerIndex(), subArr);
            return subArr;
        }
    }

    private ServerModel createServerModel(String modelId, byte[] data) throws Exception {
        long[] hashes = YsmCrypt.calculateModelHashes(sha256Hex(data), SERVER_KEY);

        ServerModel sm = new ServerModel();
        sm.modelId = modelId;
        sm.hash1 = hashes[0];
        sm.hash2 = hashes[1];
        sm.data = data;
        if (!populateAnimationMetadata(sm)) {
            // Модель, которую сервер не может разобрать, сломает клиентов: не публикуем её.
            throw new Exception("Model data could not be parsed");
        }
        return sm;
    }

    private boolean populateAnimationMetadata(ServerModel model) {
        byte[] serialized = model.data;
        if (serialized.length >= 4 && serialized[0] == 'Y' && serialized[1] == 'S' && serialized[2] == 'M' && serialized[3] == 'M') {
            serialized = Arrays.copyOfRange(serialized, 4, serialized.length);
        }

        try (com.elfmcys.yesstevemodel.resource.YSMBinaryDeserializer deserializer =
                     new com.elfmcys.yesstevemodel.resource.YSMBinaryDeserializer(serialized, 32)) {
            com.elfmcys.yesstevemodel.resource.pojo.RawYsmModel rawModel = deserializer.deserializeKeepOpen();
            model.defaultTexture = rawModel.properties.defaultTexture;
            model.textureIds = List.copyOf(rawModel.mainEntity.textures.keySet());
            model.extraAnimationIds = List.copyOf(rawModel.properties.extraAnimations.keySet());

            Map<String, List<String>> classifiedAnimations = new LinkedHashMap<>();
            for (com.elfmcys.yesstevemodel.resource.pojo.RawYsmModel.ExtraAnimationClassify classify
                    : rawModel.properties.extraAnimationClassifies) {
                if (classify.id != null && !classify.id.isEmpty()) {
                    classifiedAnimations.put(classify.id, List.copyOf(classify.extras.keySet()));
                }
            }
            model.classifiedAnimationIds = Map.copyOf(classifiedAnimations);
            return true;
        } catch (Exception e) {
            plugin.getLogger().warning("Could not read model data for " + model.modelId + ": " + e.getMessage());
            return false;
        }
    }

    private static String sha256Hex(byte[] data) throws java.security.NoSuchAlgorithmException {
        byte[] hashBytes = java.security.MessageDigest.getInstance("SHA-256").digest(data);
        StringBuilder hexString = new StringBuilder(hashBytes.length * 2);
        for (byte b : hashBytes) {
            String hex = Integer.toHexString(b & 0xff);
            if (hex.length() == 1) {
                hexString.append('0');
            }
            hexString.append(hex);
        }
        return hexString.toString();
    }

    public void onPlayerJoin(Player player) {
        PlayerSyncState state = new PlayerSyncState();
        sessions.put(player.getUniqueId(), state);
        
        // Delay sending S2CVersionCheckPacket to ensure client registered the channel
        org.bukkit.Bukkit.getScheduler().runTaskLater(plugin, () -> sendVersionCheck(player), 40L);
    }

    public void onPlayerQuit(Player player) {
        clearTrackingFor(player.getUniqueId());
        sessions.remove(player.getUniqueId());
        
        // Clean up pending uploads from this player
        uploadSessions.entrySet().removeIf(entry -> entry.getValue().uploaderId.equals(player.getUniqueId()));
    }

    private void sendVersionCheck(Player player) {
        ByteBuf buf = Unpooled.buffer();
        try {
            buf.writeByte(51); // Packet discriminator for S2CVersionCheckPacket
            
            writeString(buf, "2.6.0");
            writeString(buf, "open_ysm:v1");
            boolean allowed = canUpload(player);
            buf.writeBoolean(allowed);
            PlayerSyncState state = sessions.get(player.getUniqueId());
            if (state != null) state.lastUploadAllowed = allowed ? 1 : 0;
            
            sendRaw(player, buf);
            plugin.getLogger().fine("Sent Version Check to " + player.getName());
        } finally {
            buf.release();
        }
    }

    /** Загрузка разрешена в конфиге и у игрока есть право bpm.upload (по умолчанию - операторы). */
    private boolean canUpload(Player player) {
        return plugin.getConfig().getBoolean("upload.allow-model-upload", true) && player.hasPermission("bpm.upload");
    }

    private void writeString(ByteBuf buf, String str) {
        byte[] bytes = str.getBytes(java.nio.charset.StandardCharsets.UTF_8);
        writeVarInt(buf, bytes.length);
        buf.writeBytes(bytes);
    }

    private void writeVarInt(ByteBuf buf, int value) {
        while ((value & -128) != 0) {
            buf.writeByte(value & 127 | 128);
            value >>>= 7;
        }
        buf.writeByte(value);
    }

    private int readVarInt(ByteBuf buf) {
        int value = 0;
        int position = 0;
        byte currentByte;

        while (true) {
            currentByte = buf.readByte();
            value |= (currentByte & 127) << position;
            if ((currentByte & 128) == 0) break;
            position += 7;
            if (position >= 32) throw new RuntimeException("VarInt is too big");
        }

        return value;
    }

    private String readString(ByteBuf buf) {
        int len = readVarInt(buf);
        if (len < 0 || len > 32767) throw new RuntimeException("String length out of bounds: " + len);
        byte[] bytes = new byte[len];
        buf.readBytes(bytes);
        return new String(bytes, java.nio.charset.StandardCharsets.UTF_8);
    }

    private void writeVarLong(ByteBuf buf, long value) {
        while ((value & -128L) != 0L) {
            buf.writeByte((int)(value & 127L) | 128);
            value >>>= 7;
        }
        buf.writeByte((int)value);
    }

    private long readVarLong(ByteBuf buf) {
        long value = 0L;
        int position = 0;
        byte currentByte;
        while (true) {
            currentByte = buf.readByte();
            value |= (long)(currentByte & 127) << position;
            if ((currentByte & 128) == 0) break;
            position += 7;
            if (position >= 64) throw new RuntimeException("VarLong is too big");
        }
        return value;
    }

    public void handleIncomingPacket(Player player, byte[] data) {
        if (data.length == 0) return;
        
        PlayerSyncState state = sessions.get(player.getUniqueId());
        if (state == null) return;
        state.lastActiveMs = System.currentTimeMillis();

        ByteBuf buf = Unpooled.wrappedBuffer(data);
        int discriminator = buf.readUnsignedByte();

        try {
            if (discriminator == 52) { // C2SVersionCheckPacket
                String clientVersion = readString(buf);
                // Повторный 52 больше не сбрасывает сессию (раньше любой клиент мог перезапускать handshake
                // и заново получать весь каталог). Разрешён только первый раз или если handshake завис >10 с.
                boolean stuck = state.step == 1 && System.currentTimeMillis() - state.handshakeStartedMs > 10_000L;
                if (state.step != 0 && !stuck) {
                    return;
                }
                plugin.getLogger().fine("Received Version Check from " + player.getName() + ": " + clientVersion + ". Initiating Crypto Handshake.");
                initiateHandshake(player, state);
            } else if (discriminator == 2) { // C2SModelSyncPayload (Crypto Handshake Pong)
                byte[] payload = new byte[buf.readableBytes()];
                buf.readBytes(payload);
                handleCryptoPayload(player, state, payload);
            } else if (state.step < 2) {
                return;
            } else if (discriminator == 5) { // C2SRequestSwitchModelPacket
                if (state.switchBucket.tryAcquire()) {
                    handleModelSwitch(player, state, buf);
                }
            } else if (discriminator == 7) { // C2SPlayAnimationPacket
                if (state.animationBucket.tryAcquire()) {
                    handlePlayAnimation(player, state, buf);
                }
            } else if (discriminator == 18) { // C2SSyncAnimationExpressionPacket
                if (state.expressionBucket.tryAcquire()) {
                    handleAnimationExpression(player, buf);
                }
            } else if (discriminator == 15) { // C2SCompleteFeedbackPacket
                if (state.feedbackBucket.tryAcquire()) {
                    handleFeedback(player, state, buf);
                }
            } else if (discriminator == 23) { // C2SSwingArmPacket
                handleSwingArm(player, buf);
            } else if (discriminator == 70) { // C2SModelUploadStartPacket
                handleUploadStart(player, state, buf);
            } else if (discriminator == 72) { // C2SModelUploadChunkPacket
                handleUploadChunk(player, buf);
            } else if (discriminator == 73) { // C2SModelUploadFinishPacket
                handleUploadFinish(player, buf);
            } else {
                // FIX: Only relay known non-crypto animation/state packets.
                // Discriminator 2 is the crypto handshake channel — never relay it raw.
                // Known safe relayable packets: 7 (PlayAnimation), 23 (SwingArm), 6 (SyncPlayerState)
                // Unknown packets are ignored. Sending C2S packets to clients is invalid.
                // Unknown discriminators are silently dropped to prevent crypto payload leaking
            }
        } catch (Exception e) {
            // FIX: Don't spam stack traces for bad packets
            if (e instanceof IndexOutOfBoundsException || e instanceof RuntimeException) {
                plugin.getLogger().warning("Invalid packet data received from " + player.getName() + " (Discriminator: " + discriminator + ")");
            } else {
                plugin.getLogger().severe("Error handling packet ID " + discriminator + " from " + player.getName() + ": " + e.getMessage());
            }
        }
    }

    private void handleModelSwitch(Player player, PlayerSyncState state, ByteBuf buf) {
        String modelId = readString(buf);
        String textureId = readString(buf);
        if (modelId.isEmpty() || modelId.length() > MAX_MODEL_ID_LENGTH || textureId.length() > MAX_MODEL_ID_LENGTH) {
            return;
        }
        if (!"default".equals(modelId) && !serverModels.containsKey(modelId)) {
            plugin.getLogger().warning(player.getName() + " requested an unknown model: " + modelId);
            setModelChoice(player, state, "default", "default");
            sendModelChoice(player, state);
            return;
        }
        if (plugin.getConfig().getBoolean("models.require-model-permission", false)
                && !"default".equals(modelId)
                && !player.hasPermission("bpm.model." + modelId.toLowerCase())) {
            plugin.getLogger().warning(player.getName() + " attempted to use an unpermitted model: " + modelId);
            setModelChoice(player, state, "default", "default");
            sendModelChoice(player, state);
            return;
        }

        String resolvedTexture = "default".equals(modelId)
                ? "default"
                : resolveTextureOrDefault(serverModels.get(modelId), textureId);
        if (resolvedTexture == null) {
            plugin.getLogger().warning(player.getName() + " requested a model without a valid texture: " + modelId);
            setModelChoice(player, state, "default", "default");
        } else {
            if (!resolvedTexture.equals(textureId)) {
                plugin.getLogger().warning("Replaced invalid texture '" + textureId + "' for model '" + modelId
                        + "' on player '" + player.getName() + "' with '" + resolvedTexture + "'.");
            }
            setModelChoice(player, state, modelId, resolvedTexture);
        }
        sendModelChoice(player, state);
    }

    private void setModelChoice(Player player, PlayerSyncState state, String modelId, String textureId) {
        state.modelId = modelId;
        state.textureId = textureId;
        state.animationId = "";

        org.bukkit.persistence.PersistentDataContainer pdc = player.getPersistentDataContainer();
        pdc.set(MODEL_KEY, org.bukkit.persistence.PersistentDataType.STRING, modelId);
        pdc.set(TEXTURE_KEY, org.bukkit.persistence.PersistentDataType.STRING, textureId);
    }

    private void sendModelChoice(Player player, PlayerSyncState state) {
        broadcastModelChange(player, state.modelId, state.textureId, player);
        broadcastModelChange(player, state.modelId, state.textureId, null);
    }

    private String resolveTextureOrDefault(ServerModel model, String requestedTexture) {
        if (model == null || model.textureIds.isEmpty()) {
            return null;
        }
        // Та же логика, что ServerModelManager.resolveTextureOrDefault в моде: id текстур в
        // каталоге хранятся с ".png", поэтому ищем и точное имя, и без расширения, и с ним.
        String requested = findTextureId(model.textureIds, requestedTexture);
        if (requested != null) return requested;

        String modelDefault = findTextureId(model.textureIds, model.defaultTexture);
        if (modelDefault != null) return modelDefault;

        // В старых YSM arrow.png часто идёт раньше настоящего скина, а default не указан:
        // раньше плагин выдавал игроку текстуру стрелы (например rezero_rem -> arrow.png).
        String conventionalTexture = findTextureId(model.textureIds, "texture");
        if (conventionalTexture != null) return conventionalTexture;
        return model.textureIds.get(0);
    }

    private String findTextureId(List<String> textures, String requestedTexture) {
        if (requestedTexture == null) return null;
        if (textures.contains(requestedTexture)) return requestedTexture;
        String normalized = normalizeTextureId(requestedTexture);
        if (normalized != null && textures.contains(normalized)) return normalized;
        if (normalized != null && textures.contains(normalized + ".png")) return normalized + ".png";
        return null;
    }

    private String normalizeTextureId(String textureId) {
        if (textureId == null) {
            return null;
        }
        if (textureId.toLowerCase(Locale.ROOT).endsWith(".png") && textureId.length() > 4) {
            return textureId.substring(0, textureId.length() - 4);
        }
        return textureId;
    }

    private void handlePlayAnimation(Player player, PlayerSyncState state, ByteBuf buf) {
        int animationIndex = readVarInt(buf);
        String category = readString(buf);
        int entityId = buf.isReadable() ? readVarInt(buf) : -1;

        // Paper cannot emulate modded entities such as Touhou Little Maid. Player models are supported.
        if (entityId != -1 && entityId != player.getEntityId()) {
            return;
        }

        String animationId = resolveAnimationId(state.modelId, category, animationIndex);
        if (animationId == null) {
            return;
        }
        state.animationId = animationId;
        broadcastPlayerState(player, animationId);
    }

    private String resolveAnimationId(String modelId, String category, int animationIndex) {
        if (animationIndex == -1) {
            return "";
        }
        if (animationIndex < 0) {
            return null;
        }

        ServerModel model = serverModels.get(modelId);
        if (model == null) {
            return null;
        }
        List<String> animationIds = category.isEmpty()
                ? model.extraAnimationIds
                : model.classifiedAnimationIds.get(category);
        if (animationIds == null || animationIndex >= animationIds.size()) {
            return null;
        }
        return animationIds.get(animationIndex);
    }

    private void handleAnimationExpression(Player player, ByteBuf buf) {
        int count = buf.readUnsignedByte();
        if (count > MAX_EXPRESSION_VALUES || buf.readableBytes() < count * Float.BYTES) {
            return;
        }

        float[] values = new float[count];
        for (int i = 0; i < count; i++) {
            values[i] = buf.readFloat();
        }

        ByteBuf outBuf = Unpooled.buffer(2 + count * Float.BYTES);
        try {
            outBuf.writeByte(19); // S2CSyncAnimationExpressionPacket
            writeVarInt(outBuf, player.getEntityId());
            outBuf.writeByte(count);
            for (float value : values) {
                outBuf.writeFloat(value);
            }
            broadcastToReadyPlayers(player, copyReadableBytes(outBuf), true);
        } finally {
            outBuf.release();
        }
    }

    private void handleSwingArm(Player player, ByteBuf buf) {
        int hand = readVarInt(buf);
        if (hand == 0) {
            player.swingMainHand();
        } else if (hand == 1) {
            player.swingOffHand();
        }
    }

    private void handleUploadStart(Player player, PlayerSyncState state, ByteBuf buf) {
        String requestedModelId = readString(buf);
        String fileName = readString(buf);
        int totalBytes = readVarInt(buf);
        String sha256 = readString(buf);
        int maxTotalBytes = getUploadMaxBytes();

        if (!plugin.getConfig().getBoolean("upload.allow-model-upload", true)) {
            sendUploadStartResult(player, 0L, (byte) 6, maxTotalBytes, "Model import disabled.");
            return;
        }
        if (state.step < 2 || !player.hasPermission("bpm.upload")) {
            sendUploadStartResult(player, 0L, (byte) 3, maxTotalBytes, "No import permission.");
            return;
        }

        String modelId = normalizeUploadedModelId(requestedModelId);
        UploadImportKind importKind = importKindFromFileName(fileName);
        if (requestedModelId.length() > MAX_MODEL_ID_LENGTH || modelId == null || fileName.length() > MAX_FILE_NAME_LENGTH
                || importKind == UploadImportKind.UNKNOWN || !isSha256(sha256)) {
            sendUploadStartResult(player, 0L, (byte) 5, maxTotalBytes, "Invalid model id or hash.");
            return;
        }
        if (importKind == UploadImportKind.SEVEN_ZIP) {
            sendUploadStartResult(player, 0L, (byte) 7, maxTotalBytes, "7z import is not supported yet.");
            return;
        }
        if (totalBytes <= 0 || totalBytes > maxTotalBytes) {
            sendUploadStartResult(player, 0L, (byte) 2, maxTotalBytes, "File exceeds server limit.");
            return;
        }
        if (isReservedModelId(modelId)) {
            // "default" is the model bundled with every client.  A server copy
            // would shadow it in the catalog and break the fallback model.
            sendUploadStartResult(player, 0L, (byte) 5, maxTotalBytes, "Model ID is reserved.");
            return;
        }
        if (serverModels.containsKey(modelId) || processingModelIds.contains(modelId) || hasActiveUploadForModel(modelId)) {
            sendUploadStartResult(player, 0L, (byte) 1, maxTotalBytes, "Model ID already exists.");
            return;
        }
        if (countUploadsFor(player.getUniqueId()) >= MAX_ACTIVE_UPLOADS_PER_PLAYER
                || uploadSessions.size() >= MAX_ACTIVE_UPLOAD_SESSIONS
                || reservedUploadBytes() + totalBytes > getMaxActiveUploadBytes()) {
            sendUploadStartResult(player, 0L, (byte) 8, maxTotalBytes, "Upload memory budget exceeded.");
            return;
        }

        long uploadId = nextUploadId();
        UploadSession session = new UploadSession();
        session.uploadId = uploadId;
        session.uploaderId = player.getUniqueId();
        session.modelId = modelId;
        session.fileName = fileName;
        session.totalBytes = totalBytes;
        session.sha256 = sha256.toLowerCase(Locale.ROOT);
        session.fileData = new byte[totalBytes];
        session.createdAtMs = System.currentTimeMillis();
        session.lastActivityMs = session.createdAtMs;
        uploadSessions.put(uploadId, session);

        plugin.getLogger().info("Accepting model upload from " + player.getName() + " for model " + modelId + " (" + totalBytes + " bytes)");
        sendUploadStartResult(player, uploadId, (byte) 0, maxTotalBytes, "");
    }

    private void handleUploadChunk(Player player, ByteBuf buf) {
        long uploadId = readVarLong(buf);
        UploadSession session = uploadSessions.get(uploadId);
        if (session == null || !session.uploaderId.equals(player.getUniqueId())) {
            return;
        }

        session.lastActivityMs = System.currentTimeMillis();
        int chunkOffset = readVarInt(buf);
        int chunkLength = readVarInt(buf);
        if (chunkLength < 1 || chunkLength > UPLOAD_CHUNK_SIZE || chunkLength > buf.readableBytes()
                || chunkOffset < 0 || (long) chunkOffset + chunkLength > session.totalBytes || chunkOffset != session.bytesReceived) {
            session.failed = true;
            return;
        }
        if (!tryAcceptUploadChunk(session)) {
            session.failed = true;
            return;
        }

        buf.readBytes(session.fileData, chunkOffset, chunkLength);
        session.bytesReceived += chunkLength;
    }

    private void handleUploadFinish(Player player, ByteBuf buf) {
        long uploadId = readVarLong(buf);
        UploadSession session = uploadSessions.remove(uploadId);
        if (session == null || !session.uploaderId.equals(player.getUniqueId())) {
            return;
        }
        if (session.failed || session.bytesReceived != session.totalBytes) {
            sendUploadResult(player, uploadId, (byte) 5, "", 0L, 0L, "Incomplete upload.");
            return;
        }

        if (serverModels.containsKey(session.modelId) || !processingModelIds.add(session.modelId)) {
            sendUploadResult(player, uploadId, (byte) 1, "", 0L, 0L, "Model ID already exists.");
            return;
        }
        // Бюджет памяти на одновременную обработку: компиляция держит несколько копий файла.
        long budget = Math.max(getUploadMaxBytes(), Runtime.getRuntime().maxMemory() / 4L);
        if (processingBytes.addAndGet(session.totalBytes * 4L) > budget) {
            processingBytes.addAndGet(-session.totalBytes * 4L);
            processingModelIds.remove(session.modelId);
            sendUploadResult(player, uploadId, (byte) 8, "", 0L, 0L, "Server is processing too many model imports.");
            return;
        }
        if (!modelProcessingPermits.tryAcquire()) {
            processingBytes.addAndGet(-session.totalBytes * 4L);
            processingModelIds.remove(session.modelId);
            sendUploadResult(player, uploadId, (byte) 8, "", 0L, 0L, "Server is processing too many model imports.");
            return;
        }

        plugin.getLogger().info("Completed model upload from " + player.getName() + " for model " + session.modelId + ". Verifying and compiling asynchronously...");
        // SHA-256 и компиляция - в фоне: на главном потоке хэш 128+ МБ останавливал тик сервера.
        plugin.getServer().getScheduler().runTaskAsynchronously(plugin, () -> processUploadedModel(player, session));
    }

    private void processUploadedModel(Player player, UploadSession session) {
        try {
            try {
                if (!sha256Hex(session.fileData).equals(session.sha256)) {
                    completeUploadProcessing(player, session, null, (byte) 1, "SHA-256 verification failed.");
                    return;
                }
            } catch (Exception e) {
                completeUploadProcessing(player, session, null, (byte) 1, "Could not verify the uploaded file.");
                return;
            }
            byte[] data = session.fileData;
            byte[] compiled = compileModelToYsm(data, session.modelId);
            if (compiled != null) {
                data = new byte[compiled.length + 4];
                data[0] = 'Y';
                data[1] = 'S';
                data[2] = 'M';
                data[3] = 'M';
                System.arraycopy(compiled, 0, data, 4, compiled.length);
            }

            ServerModel model = createServerModel(session.modelId, data);
            java.nio.file.Path output = resolveModelOutput(session.modelId);
            if (java.nio.file.Files.exists(output)) {
                completeUploadProcessing(player, session, null, (byte) 1, "Model ID already exists.");
                return;
            }
            writeAtomically(output, model.data);
            model.encryptedPayload = prepareEncryptedPayload(model);
            completeUploadProcessing(player, session, model, (byte) 0, null);
        } catch (Throwable e) {
            plugin.getLogger().warning("Failed to process uploaded model " + session.modelId + ": " + e);
            completeUploadProcessing(player, session, null, (byte) 2, "The uploaded model could not be processed.");
        }
    }

    private void completeUploadProcessing(Player player, UploadSession session, ServerModel model, byte status, String errorMessage) {
        session.fileData = null;
        Runnable release = () -> {
            processingModelIds.remove(session.modelId);
            processingBytes.addAndGet(-session.totalBytes * 4L);
            modelProcessingPermits.release();
        };
        try {
            plugin.getServer().getScheduler().runTask(plugin, () -> {
                try {
                    if (model != null) {
                        serverModels.put(model.modelId, model);
                        if (reloading.get()) {
                            modelsAddedDuringReload.add(model.modelId);
                        }
                        broadcastPartialCatalog(model);
                        if (player.isOnline()) {
                            sendUploadResult(player, session.uploadId, (byte) 0, model.modelId, model.hash1, model.hash2, "");
                        }
                    } else if (player.isOnline()) {
                        sendUploadResult(player, session.uploadId, status, "", 0L, 0L, errorMessage);
                    }
                } finally {
                    release.run();
                }
            });
        } catch (IllegalStateException ignored) {
            release.run();
        }
    }

    private java.nio.file.Path resolveModelOutput(String modelId) throws java.io.IOException {
        java.nio.file.Path root = modelsDir.toPath().toAbsolutePath().normalize();
        java.nio.file.Path output = root.resolve(modelId + ".ysm").normalize();
        if (!output.startsWith(root)) {
            throw new java.io.IOException("Model path escapes the models directory.");
        }
        return output;
    }

    private void writeAtomically(java.nio.file.Path output, byte[] data) throws java.io.IOException {
        java.nio.file.Files.createDirectories(output.getParent());
        java.nio.file.Path temp = java.nio.file.Files.createTempFile(output.getParent(), output.getFileName().toString(), ".tmp");
        try {
            java.nio.file.Files.write(temp, data);
            try {
                java.nio.file.Files.move(temp, output, java.nio.file.StandardCopyOption.REPLACE_EXISTING, java.nio.file.StandardCopyOption.ATOMIC_MOVE);
            } catch (java.nio.file.AtomicMoveNotSupportedException ignored) {
                java.nio.file.Files.move(temp, output, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            java.nio.file.Files.deleteIfExists(temp);
        }
    }

    private void sendUploadStartResult(Player player, long uploadId, byte status, int maxTotalBytes, String message) {
        ByteBuf outBuf = Unpooled.buffer();
        try {
            outBuf.writeByte(71);
            writeVarLong(outBuf, uploadId);
            outBuf.writeByte(status);
            writeVarInt(outBuf, status == 0 ? UPLOAD_CHUNK_SIZE : 0);
            writeVarInt(outBuf, status == 0 ? maxTotalBytes : 0);
            writeVarInt(outBuf, status == 0 ? getUploadChunksPerTick() : 0);
            writeString(outBuf, message);
            plugin.sendYsmPacket(player, copyReadableBytes(outBuf));
        } finally {
            outBuf.release();
        }
    }

    private void sendUploadResult(Player player, long uploadId, byte status, String modelId, long hash1, long hash2, String message) {
        ByteBuf outBuf = Unpooled.buffer();
        try {
            outBuf.writeByte(74);
            writeVarLong(outBuf, uploadId);
            outBuf.writeByte(status);
            writeString(outBuf, modelId);
            writeVarLong(outBuf, hash1);
            writeVarLong(outBuf, hash2);
            writeString(outBuf, message);
            plugin.sendYsmPacket(player, copyReadableBytes(outBuf));
        } finally {
            outBuf.release();
        }
    }

    private int getUploadMaxBytes() {
        int configuredMiB = plugin.getConfig().getInt("upload.model-upload-max-mib", 128);
        int clampedMiB = Math.max(1, Math.min(configuredMiB, MAX_CLIENT_UPLOAD_BYTES / (1024 * 1024)));
        return clampedMiB * 1024 * 1024;
    }

    private int getUploadChunksPerTick() {
        int configured = plugin.getConfig().getInt("upload.model-upload-chunks-per-tick", 4);
        // Тот же предел, что и в моде (1..32): клиент шлёт столько чанков за тик.
        return Math.max(1, Math.min(32, configured));
    }

    private int getMaxActiveUploadBytes() {
        int maxBytes = getUploadMaxBytes();
        return Math.max(maxBytes, Math.min(MAX_CLIENT_UPLOAD_BYTES, maxBytes * 2));
    }

    private int countUploadsFor(UUID playerId) {
        int count = 0;
        for (UploadSession session : uploadSessions.values()) {
            if (session.uploaderId.equals(playerId)) {
                count++;
            }
        }
        return count;
    }

    private long reservedUploadBytes() {
        long bytes = 0L;
        for (UploadSession session : uploadSessions.values()) {
            bytes += session.totalBytes;
        }
        return bytes;
    }

    private void expireUploadSessions() {
        long now = System.currentTimeMillis();
        uploadSessions.entrySet().removeIf(entry -> now - entry.getValue().lastActivityMs > UPLOAD_SESSION_TIMEOUT_MS);
    }

    private long nextUploadId() {
        long uploadId;
        do {
            uploadId = RANDOM.nextLong();
        } while (uploadId == 0L || uploadSessions.containsKey(uploadId));
        return uploadId;
    }

    private boolean hasActiveUploadForModel(String modelId) {
        return uploadSessions.values().stream().anyMatch(session -> session.modelId.equals(modelId));
    }

    private boolean tryAcceptUploadChunk(UploadSession session) {
        long now = System.currentTimeMillis();
        if (now - session.chunkWindowStartedMs >= UPLOAD_RATE_WINDOW_MS) {
            session.chunkWindowStartedMs = now;
            session.chunksInWindow = 0;
        }

        int expectedPerSecond = getUploadChunksPerTick() * 20;
        int burstAllowance = Math.max(400, expectedPerSecond * 10);
        if (session.chunksInWindow >= expectedPerSecond + burstAllowance) {
            return false;
        }

        session.chunksInWindow++;
        return true;
    }

    private static boolean isReservedModelId(String modelId) {
        return "default".equals(modelId);
    }

    private String normalizeUploadedModelId(String modelId) {
        if (modelId == null) {
            return null;
        }

        String normalized = modelId.trim().replace('\\', '/').toLowerCase(Locale.ROOT);
        while (normalized.startsWith("/")) {
            normalized = normalized.substring(1);
        }

        boolean stripped;
        do {
            stripped = false;
            for (String extension : new String[]{".ysm", ".zip", ".7z"}) {
                if (normalized.endsWith(extension)) {
                    normalized = normalized.substring(0, normalized.length() - extension.length());
                    stripped = true;
                }
            }
        } while (stripped);

        normalized = normalized.replaceAll("/+", "/");
        if (normalized.isBlank() || normalized.contains("..") || normalized.length() > MAX_MODEL_ID_LENGTH) {
            return null;
        }
        for (int i = 0; i < normalized.length(); i++) {
            char c = normalized.charAt(i);
            if (Character.isISOControl(c) || c == '\0' || c == ':' || c == '*' || c == '?' || c == '"'
                    || c == '<' || c == '>' || c == '|') {
                return null;
            }
        }
        return normalized;
    }

    private UploadImportKind importKindFromFileName(String fileName) {
        if (fileName == null) {
            return UploadImportKind.UNKNOWN;
        }

        String normalized = fileName.toLowerCase(Locale.ROOT);
        if (normalized.endsWith(".ysm")) {
            return UploadImportKind.YSM;
        }
        if (normalized.endsWith(".zip")) {
            return UploadImportKind.ZIP;
        }
        if (normalized.endsWith(".7z")) {
            return UploadImportKind.SEVEN_ZIP;
        }
        return UploadImportKind.UNKNOWN;
    }

    private boolean isSha256(String value) {
        if (value.length() != 64) {
            return false;
        }
        for (int i = 0; i < value.length(); i++) {
            if (Character.digit(value.charAt(i), 16) < 0) {
                return false;
            }
        }
        return true;
    }

    private void broadcastPlayerState(Player subject, String animationId) {
        ByteBuf outBuf = Unpooled.buffer();
        try {
            outBuf.writeByte(21); // S2CSyncPlayerStatePacket
            writeVarInt(outBuf, subject.getEntityId());
            outBuf.writeShort(MODEL_SWITCH_FLAG);
            writeString(outBuf, animationId);
            broadcastToReadyPlayers(subject, copyReadableBytes(outBuf), true);
        } finally {
            outBuf.release();
        }
    }

    private void broadcastToReadyPlayers(Player subject, byte[] data, boolean includeSubject) {
        Set<UUID> receivers = new HashSet<>(trackedViewersByTarget.getOrDefault(subject.getUniqueId(), Set.of()));
        if (includeSubject) {
            receivers.add(subject.getUniqueId());
        }
        for (UUID receiverId : receivers) {
            Player receiver = plugin.getServer().getPlayer(receiverId);
            if (receiver == null || !receiver.isOnline() || receiver.getWorld() != subject.getWorld()) {
                continue;
            }
            PlayerSyncState receiverState = sessions.get(receiver.getUniqueId());
            if (receiverState != null && receiverState.step >= 2) {
                plugin.sendYsmPacket(receiver, data);
            }
        }
    }

    private byte[] copyReadableBytes(ByteBuf buf) {
        byte[] data = new byte[buf.readableBytes()];
        buf.getBytes(buf.readerIndex(), data);
        return data;
    }

    private void handleCryptoPayload(Player player, PlayerSyncState state, byte[] data) throws Exception {
        if (state.step == 1) {
            byte[] decrypted = YsmCrypt.decrypt(data, state.key1);
            if (decrypted == null || decrypted.length < 56) return;

            state.clientNextKey = Arrays.copyOfRange(decrypted, decrypted.length - 56, decrypted.length);
            byte[] payload = Arrays.copyOfRange(decrypted, 0, decrypted.length - 56);

            try (YSMByteBuf buf = new YSMByteBuf(Unpooled.wrappedBuffer(payload))) {
                buf.skipGarbageHeader();
                if (buf.getRawBuf().readByte() != 0x02) return;
            }

            plugin.getLogger().fine("Received Packet 02 (Pong) from " + player.getName() + ". Sending Catalog (Packet 03)...");
            
            state.step = 2;
            sendPacket03(player, state);
            
            // Restore saved model choice from PersistentDataContainer
            org.bukkit.persistence.PersistentDataContainer pdc = player.getPersistentDataContainer();
            if (pdc.has(MODEL_KEY, org.bukkit.persistence.PersistentDataType.STRING)) {
                state.modelId = pdc.get(MODEL_KEY, org.bukkit.persistence.PersistentDataType.STRING);
                String storedTexture = pdc.get(TEXTURE_KEY, org.bukkit.persistence.PersistentDataType.STRING);
                state.textureId = storedTexture == null ? "default" : storedTexture;
            }
            if (!"default".equals(state.modelId)) {
                String resolvedTexture = resolveTextureOrDefault(serverModels.get(state.modelId), state.textureId);
                if (resolvedTexture == null) {
                    setModelChoice(player, state, "default", "default");
                } else if (!resolvedTexture.equals(state.textureId)) {
                    setModelChoice(player, state, state.modelId, resolvedTexture);
                }
            }

            broadcastModelChange(player, state.modelId, state.textureId, player);
            resyncPlayer(player);
            scheduleModelStateResyncs(player, state, 10L, 40L, 100L);
            
            // Note: After packet 03, the client is Synced. 
            // It might send Packet 04 via discriminator 2.
        } else if (state.step == 2 || state.step == 3) {
            byte[] decrypted = YsmCrypt.decrypt(data, state.key1);
            if (decrypted == null) return;
            
            try (YSMByteBuf buf = new YSMByteBuf(Unpooled.wrappedBuffer(decrypted))) {
                buf.skipGarbageHeader();
                byte packetId = buf.getRawBuf().readByte();
                
                if (packetId != 0x04) {
                    return;
                }
                // Один 04 на каждый отправленный каталог 03; лишние (спам) игнорируются.
                if (state.pendingCatalogReplies <= 0) {
                    return;
                }
                state.pendingCatalogReplies--;

                int numRequests = buf.readVarInt();
                if (numRequests < 0 || numRequests > serverModels.size()) {
                    plugin.getLogger().warning(player.getName() + " requested " + numRequests + " models, but the catalog has " + serverModels.size() + ". Ignoring.");
                    return;
                }
                // Поиск по хэшу через индекс (раньше - перебор всего каталога на каждый запрошенный хэш).
                Map<UUID, ServerModel> byHash = new java.util.HashMap<>(serverModels.size() * 2);
                for (ServerModel sm : serverModels.values()) {
                    byHash.put(sm.hashKey(), sm);
                }
                Set<UUID> queued = new HashSet<>();
                if (state.currentTransfer != null) {
                    queued.add(state.currentTransfer.sm.hashKey());
                }
                for (PendingTransfer pending : state.transferQueue) {
                    queued.add(pending.sm.hashKey());
                }
                java.util.List<ServerModel> requested = new java.util.ArrayList<>();
                // Одинаковые файлы под разными ID дают один хэш в каталоге несколько раз. Клиенты до 1.1.6
                // запрашивают такой хэш столько же раз и ждут столько же передач (как отдавал 1.0.3),
                // поэтому повтор внутри ОДНОГО запроса отдаём; между запросами повтор по-прежнему отсекается.
                Set<UUID> queuedNow = new HashSet<>();
                for (int i = 0; i < numRequests; i++) {
                    long h1 = readVarLong(buf.getRawBuf());
                    long h2 = readVarLong(buf.getRawBuf());
                    UUID key = new UUID(h1, h2);
                    ServerModel sm = byHash.get(key);
                    if (sm == null) {
                        continue;
                    }
                    if (!queuedNow.contains(key) && (state.sentModelHashes.contains(key) || !queued.add(key))) {
                        continue;
                    }
                    queuedNow.add(key);
                    state.sentModelHashes.add(key);
                    requested.add(sm);
                }
                state.step = 3;
                plugin.getLogger().fine(player.getName() + " requested " + requested.size() + " models.");
                sendPacket05(player, state, requested);
                state.resyncAfterTransfers = !requested.isEmpty();
                broadcastModelChange(player, state.modelId, state.textureId, player);
                resyncPlayer(player);
                if (requested.isEmpty()) {
                    scheduleModelStateResyncs(player, state, 2L, 20L, 60L);
                }
            }
        }
    }

    private void initiateHandshake(Player player, PlayerSyncState state) throws Exception {
        int garbageLen = 16 + RANDOM.nextInt(48);
        byte[] garbage = new byte[garbageLen];
        RANDOM.nextBytes(garbage);

        ByteBuf buf = Unpooled.buffer();
        try (YSMByteBuf outBuf = new YSMByteBuf(buf)) {
            outBuf.writeGarbageHeader(garbageLen, garbage);
            outBuf.writeByte((byte) 0x01); // Packet 01: Public Key Exchange
            YsmCrypt.EncryptedPacket result = YsmCrypt.encrypt(outBuf.toArray(), YsmCrypt.publicKey, true);

            state.step = 1;
            state.key1 = result.nextKey();
            state.lastActiveMs = System.currentTimeMillis();
            state.handshakeStartedMs = state.lastActiveMs;

            sendEncrypted(player, result.data());
            plugin.getLogger().fine("Sent Handshake Packet 01 to " + player.getName());
        }
    }

    public void onPlayerRespawn(Player player) {
        resyncPlayer(player);
    }

    public void onPlayerChangedWorld(Player player) {
        clearTrackingFor(player.getUniqueId());
        resyncPlayer(player);
    }

    private void resyncPlayer(Player player) {
        PlayerSyncState state = sessions.get(player.getUniqueId());
        if (state == null || state.step < 2) return;

        for (UUID viewerId : trackedViewersByTarget.getOrDefault(player.getUniqueId(), Set.of())) {
            Player viewer = plugin.getServer().getPlayer(viewerId);
            PlayerSyncState viewerState = sessions.get(viewerId);
            if (viewer != null && viewer.isOnline() && viewer.getWorld() == player.getWorld()
                    && viewerState != null && viewerState.step >= 2) {
                broadcastModelChange(player, state.modelId, state.textureId, viewer);
            }
        }

        for (UUID targetId : trackedTargetsByViewer.getOrDefault(player.getUniqueId(), Set.of())) {
            Player target = plugin.getServer().getPlayer(targetId);
            PlayerSyncState targetState = sessions.get(targetId);
            if (target != null && target.isOnline() && target.getWorld() == player.getWorld()
                    && targetState != null && targetState.step >= 2) {
                broadcastModelChange(target, targetState.modelId, targetState.textureId, player);
            }
        }
    }

    private void scheduleModelStateResyncs(Player player, PlayerSyncState state, long... delays) {
        UUID playerId = player.getUniqueId();
        long generation = ++state.modelStateResyncGeneration;

        // Model payloads are decoded on a client worker thread while ordinary state
        // packets are applied on the game thread. A few small, bounded retries make
        // the plugin bridge robust without changing the existing client protocol.
        for (long delay : delays) {
            plugin.getServer().getScheduler().runTaskLater(plugin, () -> {
                Player currentPlayer = plugin.getServer().getPlayer(playerId);
                PlayerSyncState currentState = sessions.get(playerId);
                if (currentPlayer == null || !currentPlayer.isOnline()
                        || currentState != state
                        || currentState.step < 2
                        || currentState.modelStateResyncGeneration != generation) {
                    return;
                }

                broadcastModelChange(currentPlayer, currentState.modelId, currentState.textureId, currentPlayer);
                resyncPlayer(currentPlayer);
            }, Math.max(1L, delay));
        }
    }

    public void onPlayerTrack(Player viewer, Player target) {
        if (viewer.getUniqueId().equals(target.getUniqueId())) {
            return;
        }

        trackedViewersByTarget.computeIfAbsent(target.getUniqueId(), ignored -> ConcurrentHashMap.newKeySet()).add(viewer.getUniqueId());
        trackedTargetsByViewer.computeIfAbsent(viewer.getUniqueId(), ignored -> ConcurrentHashMap.newKeySet()).add(target.getUniqueId());

        PlayerSyncState targetState = sessions.get(target.getUniqueId());
        PlayerSyncState viewerState = sessions.get(viewer.getUniqueId());

        if (targetState != null && targetState.step >= 2 && viewerState != null && viewerState.step >= 2) {
            broadcastModelChange(target, targetState.modelId, targetState.textureId, viewer);
        }
    }

    public void onPlayerUntrack(Player viewer, Player target) {
        removeTracking(viewer.getUniqueId(), target.getUniqueId());
    }

    private void clearTrackingFor(UUID playerId) {
        Set<UUID> viewers = trackedViewersByTarget.remove(playerId);
        if (viewers != null) {
            for (UUID viewerId : viewers) {
                Set<UUID> targets = trackedTargetsByViewer.get(viewerId);
                if (targets != null) {
                    targets.remove(playerId);
                    if (targets.isEmpty()) {
                        trackedTargetsByViewer.remove(viewerId, targets);
                    }
                }
            }
        }

        Set<UUID> targets = trackedTargetsByViewer.remove(playerId);
        if (targets != null) {
            for (UUID targetId : targets) {
                Set<UUID> viewersByTarget = trackedViewersByTarget.get(targetId);
                if (viewersByTarget != null) {
                    viewersByTarget.remove(playerId);
                    if (viewersByTarget.isEmpty()) {
                        trackedViewersByTarget.remove(targetId, viewersByTarget);
                    }
                }
            }
        }
    }

    private void removeTracking(UUID viewerId, UUID targetId) {
        Set<UUID> viewers = trackedViewersByTarget.get(targetId);
        if (viewers != null) {
            viewers.remove(viewerId);
            if (viewers.isEmpty()) {
                trackedViewersByTarget.remove(targetId, viewers);
            }
        }

        Set<UUID> targets = trackedTargetsByViewer.get(viewerId);
        if (targets != null) {
            targets.remove(targetId);
            if (targets.isEmpty()) {
                trackedTargetsByViewer.remove(viewerId, targets);
            }
        }
    }

    private void sendPacket03(Player player, PlayerSyncState state) throws Exception {
        int garbageLen = 16 + RANDOM.nextInt(48);
        byte[] garbage = new byte[garbageLen];
        RANDOM.nextBytes(garbage);

        ByteBuf buf = Unpooled.buffer();
        try (YSMByteBuf outBuf = new YSMByteBuf(buf)) {
            outBuf.writeGarbageHeader(garbageLen, garbage);
            outBuf.writeVarInt(3); // Packet 03
            outBuf.writeVarLong(0L); // Full server catalog

            outBuf.getRawBuf().writeBytes(SERVER_KEY);
            if (state.clientKey == null) state.clientKey = new byte[56];
            outBuf.getRawBuf().writeBytes(state.clientKey);

            outBuf.writeVarInt(serverModels.size()); // models
            for (ServerModel sm : serverModels.values()) {
                writeVarLong(outBuf.getRawBuf(), sm.hash1);
                writeVarLong(outBuf.getRawBuf(), sm.hash2);
                outBuf.writeString(sm.modelId);
                outBuf.writeVarInt(0); // isAuth
                outBuf.writeVarInt(0); // isCustomSkinModel
                outBuf.writeVarInt(1); // version
            }
            
            outBuf.writeVarInt(0); // 0 deleted models

            YsmCrypt.EncryptedPacket result = YsmCrypt.encrypt(outBuf.toArray(), state.clientNextKey, false);
            state.sentModelHashes.clear();
            state.pendingCatalogReplies++;
            sendEncrypted(player, result.data());
        }
    }
    
    private void broadcastPartialCatalog(ServerModel sm) {
        for (Player receiver : plugin.getServer().getOnlinePlayers()) {
            PlayerSyncState receiverState = sessions.get(receiver.getUniqueId());
            if (receiverState == null || receiverState.step < 2) continue;

            try {
                int garbageLen = 16 + RANDOM.nextInt(48);
                byte[] garbage = new byte[garbageLen];
                RANDOM.nextBytes(garbage);

                ByteBuf outBuf = Unpooled.buffer();
                try (YSMByteBuf ysmOut = new YSMByteBuf(outBuf)) {
                    ysmOut.writeGarbageHeader(garbageLen, garbage);
                    ysmOut.writeVarInt(3); // Discriminator 03
                    ysmOut.writeVarLong(-1L); // Partial sync indicator (folderHash = -1)
                    
                    ysmOut.getRawBuf().writeBytes(SERVER_KEY);
                    if (receiverState.clientKey == null) receiverState.clientKey = new byte[56];
                    ysmOut.getRawBuf().writeBytes(receiverState.clientKey);

                    ysmOut.writeVarInt(1); // 1 new model
                    writeVarLong(ysmOut.getRawBuf(), sm.hash1);
                    writeVarLong(ysmOut.getRawBuf(), sm.hash2);
                    ysmOut.writeString(sm.modelId);
                    ysmOut.writeVarInt(0); // isAuth
                    ysmOut.writeVarInt(0); // isCustomSkinModel
                    ysmOut.writeVarInt(1); // version
                    
                    ysmOut.writeVarInt(0); // 0 deleted models
                    
                    YsmCrypt.EncryptedPacket result = YsmCrypt.encrypt(ysmOut.toArray(), receiverState.clientNextKey, false);
                    receiverState.sentModelHashes.remove(sm.hashKey());
                    receiverState.pendingCatalogReplies++;
                    sendEncrypted(receiver, result.data());
                }
            } catch (Exception e) {
                plugin.getLogger().log(java.util.logging.Level.WARNING, "Failed to send partial catalog to " + receiver.getName(), e);
            }
        }
    }

    private void sendPacket05(Player player, PlayerSyncState state, java.util.List<ServerModel> requested) {
        for (ServerModel sm : requested) {
            ensurePayloadAsync(sm);
            state.transferQueue.add(new PendingTransfer(sm));
        }
    }

    /** Подготовка пакета модели; выполняется в фоновом потоке (см. ensurePayloadAsync). */
    private byte[] prepareEncryptedPayload(ServerModel sm) throws Exception {
        byte[] payloadData;
        if (sm.data.length >= 4 && sm.data[0] == 'Y' && sm.data[1] == 'S' && sm.data[2] == 'M' && sm.data[3] == 'M') {
            payloadData = Arrays.copyOfRange(sm.data, 4, sm.data.length);
        } else {
            // Fallback for legacy encrypted models that weren't compiled for some reason
            byte[] decompressed = rip.ysm.security.YsmCrypt.decryptYsmFile(sm.data);
            try (com.elfmcys.yesstevemodel.resource.YSMBinaryDeserializer deserializer = new com.elfmcys.yesstevemodel.resource.YSMBinaryDeserializer(decompressed, 32)) {
                com.elfmcys.yesstevemodel.resource.pojo.RawYsmModel rawModel = deserializer.deserializeKeepOpen();
                deserializer.parseYSMFooter(rawModel);
                payloadData = compileRawModel(rawModel);
            }
        }
        return rip.ysm.security.YsmCrypt.encryptServerCache(payloadData, SERVER_KEY, sm.hash1, sm.hash2);
    }

    private int roundRobinIndex = 0;
    private int lastActiveCount = 0;

    private int uploadPermissionTick = 0;

    /**
     * Право на загрузку клиент узнаёт из S2CVersionCheckPacket (51), который уходит при входе. Раз в секунду
     * сверяем текущее право (bpm.upload, конфиг) с отправленным и при изменении шлём 51 повторно — после
     * выдачи/снятия права не нужно перезаходить. Ответ клиента (52) после handshake игнорируется (см. 52 ниже).
     */
    private void refreshUploadPermissions() {
        for (java.util.Map.Entry<UUID, PlayerSyncState> entry : sessions.entrySet()) {
            PlayerSyncState state = entry.getValue();
            if (state.step < 2 || state.lastUploadAllowed < 0) continue;
            Player player = plugin.getServer().getPlayer(entry.getKey());
            if (player == null || !player.isOnline()) continue;
            if ((canUpload(player) ? 1 : 0) != state.lastUploadAllowed) {
                sendVersionCheck(player);
            }
        }
    }

    private void processNetworkQueues() {
        expireUploadSessions();
        if (++uploadPermissionTick >= 20) {
            uploadPermissionTick = 0;
            refreshUploadPermissions();
        }
        if (++stateSyncTick >= STATE_SYNC_INTERVAL_TICKS) {
            stateSyncTick = 0;
            syncPlayerStates();
        }
        globalTokens += globalBytesPerTick;
        if (globalTokens > globalBytesPerTick * BANDWIDTH_BURST_TICKS) globalTokens = globalBytesPerTick * BANDWIDTH_BURST_TICKS;

        java.util.List<java.util.Map.Entry<Player, PlayerSyncState>> activeStates = new java.util.ArrayList<>();

        for (java.util.Map.Entry<java.util.UUID, PlayerSyncState> entry : sessions.entrySet()) {
            Player player = plugin.getServer().getPlayer(entry.getKey());
            if (player == null || !player.isOnline()) continue;
            
            PlayerSyncState state = entry.getValue();
            state.tokens += playerBytesPerTick;
            if (state.tokens > playerBytesPerTick * BANDWIDTH_BURST_TICKS) state.tokens = playerBytesPerTick * BANDWIDTH_BURST_TICKS;
            
            if (state.currentTransfer != null || !state.transferQueue.isEmpty()) {
                activeStates.add(new java.util.AbstractMap.SimpleEntry<>(player, state));
            }
        }

        if (activeStates.isEmpty()) return;

        // FIX: reset round-robin index when player count changes to avoid index-out-of-bounds
        if (activeStates.size() != lastActiveCount) {
            roundRobinIndex = 0;
            lastActiveCount = activeStates.size();
        }

        boolean madeProgress = true;
        while (globalTokens > 0 && madeProgress) {
            madeProgress = false;
            
            for (int i = 0; i < activeStates.size(); i++) {
                roundRobinIndex = (roundRobinIndex + 1) % activeStates.size();
                java.util.Map.Entry<Player, PlayerSyncState> activeEntry = activeStates.get(roundRobinIndex);
                Player player = activeEntry.getKey();
                PlayerSyncState state = activeEntry.getValue();
                
                if (state.currentTransfer == null && !state.transferQueue.isEmpty()) {
                    state.currentTransfer = state.transferQueue.poll();
                }
                
                PendingTransfer pt = state.currentTransfer;
                if (pt == null) continue;
                if (pt.encryptedPayload == null) {
                    if (pt.sm.payloadFailed) {
                        plugin.getLogger().warning("Skipping model " + pt.sm.modelId + " for " + player.getName() + ": it could not be prepared.");
                        state.currentTransfer = null;
                        continue;
                    }
                    byte[] ready = pt.sm.encryptedPayload;
                    if (ready == null) {
                        ensurePayloadAsync(pt.sm);
                        continue; // ещё готовится в фоне
                    }
                    pt.encryptedPayload = ready;
                }
                
                int remaining = pt.encryptedPayload.length - pt.offset;
                int sendSize = Math.min(32000, remaining);
                
                // Кусок уходит, пока запас положительный, и списывается целиком (запас может уйти в минус и
                // вернётся в следующих тиках) — так лимит соблюдается и для хвостов, и для мелких моделей.
                if (state.tokens <= 0 || globalTokens <= 0) continue;
                // Канал игрока забит (медленная связь): не докладываем модели в память сервера впереди игровых
                // пакетов и не тратим общий лимит — его получат остальные игроки.
                if (!isChannelWritable(player, state)) continue;
                
                try {
                    int garbageLen = 16 + RANDOM.nextInt(48);
                    byte[] garbage = new byte[garbageLen];
                    RANDOM.nextBytes(garbage);

                    io.netty.buffer.ByteBuf outBuf = io.netty.buffer.Unpooled.buffer();
                    try (rip.ysm.security.YSMByteBuf ysmOut = new rip.ysm.security.YSMByteBuf(outBuf)) {
                        ysmOut.writeGarbageHeader(garbageLen, garbage);
                        ysmOut.writeVarInt(5); // Discriminator 05
                        
                        writeVarLong(ysmOut.getRawBuf(), pt.sm.hash1);
                        writeVarLong(ysmOut.getRawBuf(), pt.sm.hash2);
                        
                        ysmOut.writeVarInt(pt.encryptedPayload.length);
                        ysmOut.writeVarInt(pt.offset);
                        ysmOut.writeVarInt(sendSize);
                        ysmOut.getRawBuf().writeBytes(pt.encryptedPayload, pt.offset, sendSize);
                        
                        rip.ysm.security.YsmCrypt.EncryptedPacket result = rip.ysm.security.YsmCrypt.encrypt(ysmOut.toArray(), state.key1, false);
                        sendEncrypted(player, result.data());
                    }
                    
                    pt.offset += sendSize;
                    state.tokens -= sendSize;
                    globalTokens -= sendSize;
                    madeProgress = true;
                    
                    if (pt.offset >= pt.encryptedPayload.length) {
                        state.currentTransfer = null;
                        if (state.transferQueue.isEmpty() && state.resyncAfterTransfers) {
                            state.resyncAfterTransfers = false;
                            scheduleModelStateResyncs(player, state, 1L, 20L, 60L);
                        }
                    }
                } catch (Exception e) {
                    plugin.getLogger().log(java.util.logging.Level.WARNING, "Failed to send model chunk to " + player.getName(), e);
                    state.currentTransfer = null;
                }
            }
        }
    }

    private static volatile java.lang.reflect.Method craftGetHandle;
    private static volatile java.lang.reflect.Field playerListenerField;
    private static volatile java.lang.reflect.Field listenerConnectionField;
    private static volatile java.lang.reflect.Field connectionChannelField;
    private static volatile java.lang.reflect.Method channelIsWritable;
    private static volatile boolean channelLookupFailed;

    /** true, если канал игрока принимает данные или проверить это не удалось (тогда работают только лимиты). */
    private boolean isChannelWritable(Player player, PlayerSyncState state) {
        Object channel = playerChannel(player, state);
        if (channel == null) return true;
        try {
            java.lang.reflect.Method m = channelIsWritable;
            if (m == null) {
                m = findChannelInterface(channel.getClass()).getMethod("isWritable");
                channelIsWritable = m;
            }
            return (Boolean) m.invoke(channel);
        } catch (Throwable t) {
            channelLookupFailed = true;
            plugin.getLogger().warning("Could not check player network channels (" + t
                    + "); model transfers will use only the bandwidth limits.");
            return true;
        }
    }

    private static Class<?> findChannelInterface(Class<?> c) throws ClassNotFoundException {
        return Class.forName("io.netty.channel.Channel", false, c.getClassLoader());
    }

    private static boolean isNettyChannel(Class<?> type) {
        for (Class<?> c = type; c != null; c = c.getSuperclass()) {
            if (c.getName().equals("io.netty.channel.Channel")) return true;
            for (Class<?> i : c.getInterfaces()) {
                if (isNettyChannel(i)) return true;
            }
        }
        return false;
    }

    /**
     * Netty-канал игрока: CraftPlayer#getHandle -> ServerPlayer.connection -> Connection.channel.
     * Поля ищутся по типу, а не по имени, чтобы работать и на Mojang-маппингах (1.20.5+), и на Spigot-маппингах
     * Paper 1.20.x (PlayerConnection/NetworkManager). Если найти не удалось, возвращает null и отправка идёт как
     * раньше, только по лимитам скорости.
     */
    private Object playerChannel(Player player, PlayerSyncState state) {
        Object cached = state.channel;
        if (cached != null) return cached;
        if (channelLookupFailed) return null;
        try {
            java.lang.reflect.Method getHandle = craftGetHandle;
            if (getHandle == null) {
                getHandle = player.getClass().getMethod("getHandle");
                craftGetHandle = getHandle;
            }
            Object handle = getHandle.invoke(player);
            java.lang.reflect.Field f1 = playerListenerField;
            if (f1 == null) {
                f1 = findFieldByType(handle.getClass(), t -> t.getSimpleName().equals("ServerGamePacketListenerImpl")
                        || t.getSimpleName().equals("PlayerConnection"));
                playerListenerField = f1;
            }
            Object listener = f1.get(handle);
            if (listener == null) return null; // ещё не подключён
            java.lang.reflect.Field f2 = listenerConnectionField;
            if (f2 == null) {
                f2 = findFieldByType(listener.getClass(), t -> t.getSimpleName().equals("Connection")
                        || t.getSimpleName().equals("NetworkManager"));
                listenerConnectionField = f2;
            }
            Object connection = f2.get(listener);
            if (connection == null) return null;
            java.lang.reflect.Field f3 = connectionChannelField;
            if (f3 == null) {
                f3 = findFieldByType(connection.getClass(), YsmSessionManager::isNettyChannel);
                connectionChannelField = f3;
            }
            Object channel = f3.get(connection);
            state.channel = channel;
            return channel;
        } catch (Throwable t) {
            channelLookupFailed = true;
            plugin.getLogger().warning("Could not access player network channels (" + t
                    + "); model transfers will use only the bandwidth limits.");
            return null;
        }
    }

    private static java.lang.reflect.Field findFieldByType(Class<?> start, java.util.function.Predicate<Class<?>> typeMatches)
            throws NoSuchFieldException {
        for (Class<?> c = start; c != null && c != Object.class; c = c.getSuperclass()) {
            for (java.lang.reflect.Field field : c.getDeclaredFields()) {
                if (java.lang.reflect.Modifier.isStatic(field.getModifiers())) continue;
                if (typeMatches.test(field.getType())) {
                    field.setAccessible(true);
                    return field;
                }
            }
        }
        throw new NoSuchFieldException("no matching field in " + start.getName());
    }

    private void sendEncrypted(Player player, byte[] encryptedData) {
        ByteBuf buf = Unpooled.buffer();
        try {
            buf.writeByte(1); // discriminator for S2CModelSyncPayload
            buf.writeBytes(encryptedData);
            sendRaw(player, buf);
        } finally {
            buf.release();
        }
    }

    private void sendRaw(Player player, ByteBuf buf) {
        byte[] data = new byte[buf.readableBytes()];
        buf.readBytes(data);
        plugin.sendYsmPacket(player, data);
    }

    private void broadcastModelChange(Player subject, String modelId, String textureId, Player receiverOrNull) {
        ByteBuf outBuf = Unpooled.buffer();
        try {
            outBuf.writeByte(4); // ID 4: S2CSetModelAndTexturePacket
            writeVarInt(outBuf, subject.getEntityId());
            writeString(outBuf, modelId);
            writeString(outBuf, textureId);
            outBuf.writeBoolean(false); // disabled
            
            PlayerSyncState subjectState = sessions.get(subject.getUniqueId());

            // Embedded S2CSyncPlayerStatePacket: полная синхронизация (как у серверной части мода),
            // чтобы новый наблюдатель сразу получил полёт/здоровье/еду/опыт/щит и molang-переменные.
            writeFullPlayerState(outBuf, subject, subjectState);
            
            byte[] finalData = copyReadableBytes(outBuf);

            if (receiverOrNull != null) {
                PlayerSyncState receiverState = sessions.get(receiverOrNull.getUniqueId());
                if (receiverState != null && receiverState.step >= 2) {
                    plugin.sendYsmPacket(receiverOrNull, finalData);
                }
            } else {
                broadcastToReadyPlayers(subject, finalData, false);
            }
        } finally {
            outBuf.release(); // FIX: release ByteBuf to prevent off-heap memory leak
        }
    }

    // ---------------------------------------------------------------------------------------------
    // Синхронизация состояния игрока (S2CSyncPlayerStatePacket, ID 21).
    // Эффекты (флаг 4) передаются по числовому id из реестра MOB_EFFECT запущенного сервера (см. effectNetworkId);
    // если id определить не удалось или самопроверка не прошла, эффекты не передаются вовсе.
    // Ввод движения (флаги 128/512): на Paper 1.21.3+ из Player#getCurrentInput() (нажатые кнопки, через
    // рефлексию — плагин собран под API 1.20.1); на старых ядрах не передаётся (клиент оценивает сам). Флаг 256 не шлётся.
    // ---------------------------------------------------------------------------------------------

    private static int stateFlying(Player p) { return p.isFlying() ? 1 : 0; }

    // --- ввод движения -----------------------------------------------------------------------------
    // Ванильный сервер не знает xxa/zza игрока: клиент 1.21.2+ шлёт только нажатые кнопки. Paper отдаёт их
    // через Player#getCurrentInput() (1.21.3+). Расчёт повторяет LocalPlayer.applyInput клиента и мод
    // (PlayerStateSynchronizer.movementInput): вектор кнопок, нормализация, *0.98, *0.2 при использовании
    // предмета (не верхом), *скорость крадучись, «квадратная» коррекция диагоналей.
    private static final Object INPUT_LOCK = new Object();
    private static Boolean inputReady = null;
    private static java.lang.reflect.Method getCurrentInput, inForward, inBackward, inLeft, inRight;
    private static Object sneakingSpeedAttribute;

    private static boolean movementInputAvailable() {
        synchronized (INPUT_LOCK) {
            if (inputReady != null) return inputReady;
            boolean ok = false;
            try {
                getCurrentInput = Player.class.getMethod("getCurrentInput");
                Class<?> in = getCurrentInput.getReturnType();
                inForward = in.getMethod("isForward");
                inBackward = in.getMethod("isBackward");
                inLeft = in.getMethod("isLeft");
                inRight = in.getMethod("isRight");
                ok = true;
            } catch (Throwable ignored) {
                ok = false;
            }
            if (ok) {
                try {
                    sneakingSpeedAttribute = org.bukkit.Registry.ATTRIBUTE.get(org.bukkit.NamespacedKey.minecraft("sneaking_speed"));
                } catch (Throwable ignored) {
                    sneakingSpeedAttribute = null;
                }
            }
            inputReady = ok;
            org.bukkit.Bukkit.getLogger().info("[BPM] Movement input sync: " + (ok
                    ? "enabled (Player#getCurrentInput)" : "disabled (needs Paper 1.21.3+)"));
            return ok;
        }
    }

    private static boolean inputKey(java.lang.reflect.Method m, Object input) throws ReflectiveOperationException {
        return Boolean.TRUE.equals(m.invoke(input));
    }

    /** {strafe, forward} байтами пакета (-127..127); null, если ввод на этом сервере недоступен. */
    private static int[] stateInput(Player p) {
        if (!movementInputAvailable()) return null;
        float x, z;
        try {
            Object input = getCurrentInput.invoke(p);
            if (input == null) return new int[]{0, 0};
            x = (inputKey(inLeft, input) ? 1f : 0f) - (inputKey(inRight, input) ? 1f : 0f);
            z = (inputKey(inForward, input) ? 1f : 0f) - (inputKey(inBackward, input) ? 1f : 0f);
        } catch (Throwable e) {
            return new int[]{0, 0};
        }
        if (x == 0f && z == 0f) return new int[]{0, 0};
        float scale = 0.98f / (float) Math.sqrt(x * x + z * z);
        if (p.isHandRaised() && !p.isInsideVehicle()) scale *= 0.2f;
        boolean crawling = p.getPose() == org.bukkit.entity.Pose.SWIMMING && !p.isSwimming();
        if (p.isSneaking() || crawling) scale *= sneakingSpeed(p);
        x *= scale;
        z *= scale;
        float length = (float) Math.sqrt(x * x + z * z);
        if (length <= 0f) return new int[]{0, 0};
        float dx = x / length, dz = z / length;
        float squared = Math.min(length / Math.max(Math.abs(dx), Math.abs(dz)), 1f);
        return new int[]{inputByte(dx * squared), inputByte(dz * squared)};
    }

    private static float sneakingSpeed(Player p) {
        try {
            if (sneakingSpeedAttribute instanceof org.bukkit.attribute.Attribute a) {
                org.bukkit.attribute.AttributeInstance inst = p.getAttribute(a);
                if (inst != null) return (float) inst.getValue();
            }
        } catch (Throwable ignored) {
        }
        return 0.3f;
    }

    private static int inputByte(float v) {
        return Math.round(Math.max(-1f, Math.min(1f, v)) * 127f);
    }

    // --- id эффектов -------------------------------------------------------------------------------
    // Клиент читает эффект как varint id из BuiltInRegistries.MOB_EFFECT (readById), неизвестный id ломает пакет.
    // Поэтому id берётся из реестра самого сервера (Paper 1.20.5+ работает на мэппингах Mojang), а на старых
    // ядрах — из устаревшего PotionEffectType#getId() (= id реестра + 1). Перед использованием способ
    // проверяется на эффектах, чьи id одинаковы во всех версиях (speed=0, regeneration=9, wither=19).
    private static final Object EFFECT_ID_LOCK = new Object();
    private static Boolean effectIdsReady = null;
    private static java.lang.reflect.Method effectHandleMethod;
    private static Object mobEffectRegistry;
    private static java.lang.reflect.Method registryGetId;
    private static boolean effectIdsUseLegacy;

    private static boolean effectIdsAvailable() {
        synchronized (EFFECT_ID_LOCK) {
            if (effectIdsReady != null) return effectIdsReady;
            boolean ok = false;
            try {
                Class<?> bri = Class.forName("net.minecraft.core.registries.BuiltInRegistries");
                mobEffectRegistry = bri.getField("MOB_EFFECT").get(null);
                registryGetId = findMethod(mobEffectRegistry.getClass(), "getId", Object.class);
                effectHandleMethod = findMethod(org.bukkit.potion.PotionEffectType.SPEED.getClass(), "getHandle");
                effectIdsUseLegacy = false;
                ok = registryGetId != null && effectHandleMethod != null && effectIdsSelfCheck();
            } catch (Throwable ignored) {
                ok = false;
            }
            if (!ok) {
                effectIdsUseLegacy = true;
                try {
                    ok = effectIdsSelfCheck();
                } catch (Throwable ignored) {
                    ok = false;
                }
            }
            effectIdsReady = ok;
            org.bukkit.Bukkit.getLogger().info("[BPM] Effect sync: " + (ok
                    ? (effectIdsUseLegacy ? "enabled (legacy PotionEffectType ids)" : "enabled (server registry ids)")
                    : "disabled (could not resolve effect ids on this server)"));
            return ok;
        }
    }

    private static java.lang.reflect.Method findMethod(Class<?> c, String name, Class<?>... args) {
        for (Class<?> k = c; k != null; k = k.getSuperclass()) {
            try {
                java.lang.reflect.Method m = k.getMethod(name, args);
                m.setAccessible(true);
                return m;
            } catch (NoSuchMethodException ignored) {
            } catch (RuntimeException ignored) {
            }
        }
        return null;
    }

    private static boolean effectIdsSelfCheck() throws Exception {
        return rawEffectId(org.bukkit.potion.PotionEffectType.SPEED) == 0
                && rawEffectId(org.bukkit.potion.PotionEffectType.WITHER) == 19
                && rawEffectId(org.bukkit.potion.PotionEffectType.REGENERATION) == 9;
    }

    @SuppressWarnings("deprecation")
    private static int rawEffectId(org.bukkit.potion.PotionEffectType type) throws Exception {
        if (type == null) return -1;
        if (effectIdsUseLegacy) return type.getId() - 1;
        Object handle = effectHandleMethod.invoke(type);
        Object id = registryGetId.invoke(mobEffectRegistry, handle);
        return id instanceof Integer i ? i : -1;
    }

    /** Текущие эффекты игрока: сетевой id -> amplifier+1. Пустая карта, если синхронизация эффектов недоступна. */
    private static Map<Integer, Integer> stateEffects(Player p) {
        if (!effectIdsAvailable()) return java.util.Collections.emptyMap();
        Map<Integer, Integer> result = new java.util.TreeMap<>();
        for (org.bukkit.potion.PotionEffect e : p.getActivePotionEffects()) {
            try {
                int id = rawEffectId(e.getType());
                if (id >= 0) result.put(id, (int) (byte) (e.getAmplifier() + 1));
            } catch (Throwable ignored) {
            }
            if (result.size() >= 255) break; // MAX_EFFECT_COUNT на клиенте = 256
        }
        return result;
    }

    private void writeEffects(ByteBuf out, Map<Integer, Integer> effects) {
        writeVarInt(out, effects.size());
        for (Map.Entry<Integer, Integer> e : effects.entrySet()) {
            writeVarInt(out, e.getKey());
            out.writeByte(e.getValue());
        }
    }

    @SuppressWarnings("deprecation")
    private static int stateMaxHealth(Player p) { return (int) p.getMaxHealth(); }

    /**
     * Флаг 1024 (ysm.in_shield_block_cooldown): как в YSM, true ~5 тиков после успешного блока щитом.
     * Блок определяется по росту ванильной статистики DAMAGE_BLOCKED_BY_SHIELD (сервер начисляет её
     * ровно при блоке, на всех версиях 1.20.1–26.x): вырос с прошлого прохода -> 1 на один проход (5 тиков).
     */
    private static int stateShield(Player p, PlayerSyncState state) {
        int blocked;
        try {
            blocked = p.getStatistic(org.bukkit.Statistic.DAMAGE_BLOCKED_BY_SHIELD);
        } catch (RuntimeException e) {
            return 0;
        }
        boolean pulse = state.lastBlockedStat >= 0 && blocked > state.lastBlockedStat;
        state.lastBlockedStat = blocked;
        return pulse ? 1 : 0;
    }

    /** Пишет полную синхронизацию (entityId, flags, поля) в буфер. */
    private void writeFullPlayerState(ByteBuf out, Player subject, PlayerSyncState subjectState) {
        String animationId = subjectState == null ? "" : subjectState.animationId;
        boolean hasMolang = subjectState != null && !subjectState.molangVars.isEmpty();
        int flags = STATE_FULL_SYNC | STATE_FLYING | STATE_XP_LEVEL | STATE_FOOD | STATE_HEALTH
                | STATE_MAX_HEALTH | STATE_SHIELD_COOLDOWN | MODEL_SWITCH_FLAG;
        if (hasMolang) {
            flags |= STATE_MOLANG_VARS;
        }
        boolean hasEffects = effectIdsAvailable();
        if (hasEffects) {
            flags |= STATE_EFFECTS;
        }
        int[] input = stateInput(subject);
        if (input != null) {
            flags |= STATE_STRAFE_INPUT | STATE_FORWARD_INPUT;
        }
        writeVarInt(out, subject.getEntityId());
        out.writeShort(flags);
        out.writeBoolean(subject.isFlying());
        if (hasEffects) {
            writeEffects(out, stateEffects(subject));
        }
        writeVarInt(out, subject.getLevel());
        writeVarInt(out, subject.getFoodLevel());
        writeVarInt(out, (int) subject.getHealth());
        writeVarInt(out, stateMaxHealth(subject));
        if (input != null) {
            out.writeByte(input[0]);
            out.writeByte(input[1]);
        }
        out.writeBoolean(subjectState != null && subjectState.lastShield == 1);
        writeString(out, animationId);
        if (hasMolang) {
            writeMolangVars(out, subjectState.molangHashId, subjectState.molangVars);
        }
    }

    private void writeMolangVars(ByteBuf out, int hashId, java.util.Map<String, Float> vars) {
        out.writeInt(hashId);
        writeVarInt(out, vars.size());
        for (java.util.Map.Entry<String, Float> e : vars.entrySet()) {
            writeString(out, e.getKey());
            out.writeFloat(e.getValue());
        }
    }

    /** Каждые STATE_SYNC_INTERVAL_TICKS тиков отправляет изменившиеся поля игрока ему самому и наблюдателям. */
    private void syncPlayerStates() {
        for (java.util.Map.Entry<UUID, PlayerSyncState> entry : sessions.entrySet()) {
            PlayerSyncState state = entry.getValue();
            if (state.step < 2) continue;
            Player player = plugin.getServer().getPlayer(entry.getKey());
            if (player == null || !player.isOnline()) continue;

            int flying = stateFlying(player);
            int level = player.getLevel();
            int food = player.getFoodLevel();
            int health = (int) player.getHealth();
            int maxHealth = stateMaxHealth(player);
            int shield = stateShield(player, state);
            int[] input = stateInput(player);
            Map<Integer, Integer> effects = stateEffects(player);
            Map<Integer, Integer> effectDelta = null;
            if (state.lastEffects == null) {
                if (!effects.isEmpty()) effectDelta = effects;
            } else if (!state.lastEffects.equals(effects)) {
                effectDelta = new java.util.TreeMap<>();
                for (Map.Entry<Integer, Integer> e : effects.entrySet()) {
                    if (!e.getValue().equals(state.lastEffects.get(e.getKey()))) effectDelta.put(e.getKey(), e.getValue());
                }
                for (Integer gone : state.lastEffects.keySet()) {
                    if (!effects.containsKey(gone)) effectDelta.put(gone, 0); // 0 = эффект снят
                }
            }

            int flags = 0;
            if (effectDelta != null && !effectDelta.isEmpty()) flags |= STATE_EFFECTS;
            if (flying != state.lastFlying) flags |= STATE_FLYING;
            if (level != state.lastLevel) flags |= STATE_XP_LEVEL;
            if (food != state.lastFood) flags |= STATE_FOOD;
            if (health != state.lastHealth) flags |= STATE_HEALTH;
            if (maxHealth != state.lastMaxHealth) flags |= STATE_MAX_HEALTH;
            if (shield != state.lastShield) flags |= STATE_SHIELD_COOLDOWN;
            if (input != null && input[0] != state.lastStrafe) flags |= STATE_STRAFE_INPUT;
            if (input != null && input[1] != state.lastForward) flags |= STATE_FORWARD_INPUT;
            if (flags == 0) continue;

            state.lastFlying = flying;
            state.lastLevel = level;
            state.lastFood = food;
            state.lastHealth = health;
            state.lastMaxHealth = maxHealth;
            state.lastShield = shield;
            if (input != null) {
                state.lastStrafe = input[0];
                state.lastForward = input[1];
            }
            state.lastEffects = effects;

            ByteBuf out = Unpooled.buffer();
            try {
                out.writeByte(21); // S2CSyncPlayerStatePacket
                writeVarInt(out, player.getEntityId());
                out.writeShort(flags);
                if ((flags & STATE_FLYING) != 0) out.writeBoolean(flying != 0);
                if ((flags & STATE_EFFECTS) != 0) writeEffects(out, effectDelta);
                if ((flags & STATE_XP_LEVEL) != 0) writeVarInt(out, level);
                if ((flags & STATE_FOOD) != 0) writeVarInt(out, food);
                if ((flags & STATE_HEALTH) != 0) writeVarInt(out, health);
                if ((flags & STATE_MAX_HEALTH) != 0) writeVarInt(out, maxHealth);
                if ((flags & STATE_STRAFE_INPUT) != 0) out.writeByte(input[0]);
                if ((flags & STATE_FORWARD_INPUT) != 0) out.writeByte(input[1]);
                if ((flags & STATE_SHIELD_COOLDOWN) != 0) out.writeBoolean(shield != 0);
                broadcastToReadyPlayers(player, copyReadableBytes(out), true);
            } finally {
                out.release();
            }
        }
    }

    /**
     * C2SCompleteFeedbackPacket (ID 15): int modelHashId, varint entityId, ubyte count, (utf key, float value)*.
     * Принимаются только переменные самого отправителя; ретранслируются наблюдателям как дельта (флаг 4096)
     * и сохраняются для полной синхронизации.
     */
    private void handleFeedback(Player player, PlayerSyncState state, ByteBuf buf) {
        int hashId = buf.readInt();
        int entityId = readVarInt(buf);
        int count = buf.readUnsignedByte();
        if (count > MAX_FEEDBACK_ENTRIES) {
            throw new IllegalArgumentException("Invalid feedback entry count: " + count);
        }
        java.util.LinkedHashMap<String, Float> vars = new java.util.LinkedHashMap<>();
        for (int i = 0; i < count; i++) {
            String key = readString(buf);
            if (key.getBytes(java.nio.charset.StandardCharsets.UTF_8).length > MAX_FEEDBACK_KEY_BYTES) {
                throw new IllegalArgumentException("Feedback key too long");
            }
            float value = buf.readFloat();
            if (Float.isFinite(value)) {
                vars.put(key, value);
            }
        }
        if (entityId != player.getEntityId() || vars.isEmpty()) {
            return; // переменные чужих сущностей (например, горничных) плагин не обрабатывает
        }
        if (state.molangHashId != hashId) {
            state.molangHashId = hashId;
            state.molangVars.clear();
        }
        for (java.util.Map.Entry<String, Float> e : vars.entrySet()) {
            if (state.molangVars.size() >= MAX_STORED_MOLANG_VARS && !state.molangVars.containsKey(e.getKey())) {
                continue;
            }
            state.molangVars.put(e.getKey(), e.getValue());
        }

        ByteBuf out = Unpooled.buffer();
        try {
            out.writeByte(21); // S2CSyncPlayerStatePacket
            writeVarInt(out, player.getEntityId());
            out.writeShort(STATE_MOLANG_VARS);
            writeMolangVars(out, hashId, vars);
            // Отправителю не возвращаем: его клиент уже содержит эти значения.
            broadcastToReadyPlayers(player, copyReadableBytes(out), false);
        } finally {
            out.release();
        }
    }
}

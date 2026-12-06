package com.elfmcys.yesstevemodel.client.model;

import com.elfmcys.yesstevemodel.YesSteveModel;
import com.elfmcys.yesstevemodel.client.ClientModelInfo;
import com.elfmcys.yesstevemodel.client.ClientModelManager;
import com.elfmcys.yesstevemodel.client.gui.metadata.ModelDisplayAssets;
import com.elfmcys.yesstevemodel.client.gui.metadata.LazyModelDisplayAssets;
import com.elfmcys.yesstevemodel.model.format.ServerModelInfo;
import com.elfmcys.yesstevemodel.resource.YSMBinaryDeserializer;
import com.elfmcys.yesstevemodel.resource.YSMClientMapper;
import com.elfmcys.yesstevemodel.resource.YSMFolderDeserializer;
import com.elfmcys.yesstevemodel.resource.pojo.RawYsmModel;
import rip.ysm.security.YsmCrypt;
import net.minecraft.client.renderer.texture.AbstractTexture;
import net.minecraft.resources.Identifier;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.util.List;
import java.util.Map;

public class LazyModelAssembly extends ModelAssembly {
    /**
     * Отдельный пул для ленивой сборки (раньше - общий ForkJoinPool, который делят GUI/рендер/другие моды).
     * Не больше 2 потоков и не больше 1 потока на ГБ -Xmx: каждая сборка держит в памяти распакованную модель.
     */
    private static final java.util.concurrent.ExecutorService LAZY_EXECUTOR;

    static {
        int cpus = Math.max(1, Runtime.getRuntime().availableProcessors() - 1);
        long gib = Math.max(1L, Runtime.getRuntime().maxMemory() / (1024L * 1024L * 1024L));
        int threads = (int) Math.max(1L, Math.min(2L, Math.min(cpus, gib)));
        java.util.concurrent.atomic.AtomicInteger counter = new java.util.concurrent.atomic.AtomicInteger();
        java.util.concurrent.ThreadPoolExecutor executor = new java.util.concurrent.ThreadPoolExecutor(threads, threads, 30L,
                java.util.concurrent.TimeUnit.SECONDS, new java.util.concurrent.LinkedBlockingQueue<>(), runnable -> {
            Thread thread = new Thread(runnable, "BPM Lazy Model Loader #" + counter.incrementAndGet());
            thread.setDaemon(true);
            thread.setPriority(Thread.NORM_PRIORITY - 1);
            return thread;
        });
        executor.allowCoreThreadTimeOut(true);
        LAZY_EXECUTOR = executor;
    }

    private final String modelId;
    private final File cachedFile;
    private final byte[] clientKey;
    private final boolean isAuth;
    private final LazyModelDisplayAssets lazyTextureRegistry;
    private final boolean isLocal;
    private final boolean isLocalDirectory;
    /** Connection generation captured when this lazy parse was queued. */
    private final int syncSessionId;

    private ModelAssembly resolved;
    private boolean isResolving = false;
    /** Set when parsing failed; the wrapper then keeps serving the current fallback. */
    private boolean failed = false;

    public LazyModelAssembly(String modelId, File cachedFile, byte[] clientKey, boolean isAuth) {
        this(modelId, cachedFile, clientKey, isAuth, ClientModelManager.getCurrentSyncSessionId());
    }

    public LazyModelAssembly(String modelId, File cachedFile, byte[] clientKey, boolean isAuth, int syncSessionId) {
        super(null, null, null, null, null, null, null);
        this.modelId = modelId;
        this.cachedFile = cachedFile;
        this.clientKey = clientKey != null ? clientKey.clone() : null;
        this.isAuth = isAuth;
        this.isLocal = false;
        this.isLocalDirectory = false;
        this.syncSessionId = syncSessionId;
        this.lazyTextureRegistry = new LazyModelDisplayAssets(this, isAuth);
    }

    public LazyModelAssembly(String modelId, File cachedFile, boolean isLocalDirectory) {
        this(modelId, cachedFile, isLocalDirectory, ClientModelManager.getCurrentSyncSessionId());
    }

    public LazyModelAssembly(String modelId, File cachedFile, boolean isLocalDirectory, int syncSessionId) {
        super(null, null, null, null, null, null, null);
        this.modelId = modelId;
        this.cachedFile = cachedFile;
        this.clientKey = null;
        this.isAuth = false;
        this.isLocal = true;
        this.isLocalDirectory = isLocalDirectory;
        this.syncSessionId = syncSessionId;
        this.lazyTextureRegistry = new LazyModelDisplayAssets(this, false);
    }

    public boolean isResolved() {
        return resolved != null;
    }

    /** Returns the finished assembly without triggering a parse or fallback. */
    public synchronized ModelAssembly getResolvedAssembly() {
        return resolved;
    }

    public synchronized ModelAssembly resolve() {
        if (!ClientModelManager.isCurrentSyncSession(syncSessionId)) {
            return getFallback();
        }
        if (resolved != null) {
            return resolved;
        }
        if (failed) {
            // Do not freeze a fallback snapshot: it may be the empty placeholder
            // created before the bundled default finished loading.
            return getFallback();
        }
        ModelAssembly fallback = getFallback();
        if (isResolving) {
            return fallback;
        }
        isResolving = true;
        
        java.util.concurrent.CompletableFuture.runAsync(() -> {
            try {
                if (!ClientModelManager.isCurrentSyncSession(syncSessionId)) {
                    return;
                }
                YesSteveModel.LOGGER.info("[BPM] Lazily loading model async: " + modelId);
                long start = System.currentTimeMillis();
                
                RawYsmModel rawModel;
                if (isLocal) {
                    if (isLocalDirectory) {
                        try (com.elfmcys.yesstevemodel.resource.YSMFolderDeserializer deserializer = new com.elfmcys.yesstevemodel.resource.YSMFolderDeserializer(cachedFile.toPath())) {
                            rawModel = deserializer.deserialize();
                        }
                    } else {
                        byte[] fileBytes = java.nio.file.Files.readAllBytes(cachedFile.toPath());
                        rawModel = ClientModelManager.parseImportModel(cachedFile.getName(), fileBytes);
                    }
                } else {
                    byte[] fileBytes = java.nio.file.Files.readAllBytes(cachedFile.toPath());
                    byte[] decompressed = rip.ysm.security.YsmCrypt.readInPlace(fileBytes, clientKey);
                    try (com.elfmcys.yesstevemodel.resource.YSMBinaryDeserializer deserializer = new com.elfmcys.yesstevemodel.resource.YSMBinaryDeserializer(decompressed, 32)) {
                        rawModel = deserializer.deserializeKeepOpen();
                        
                        deserializer.parseYSMFooter(rawModel);
                    }
                }
                
                // The server may claim the same ID while this local task is already
                // parsing.  Do not let that stale result race the authoritative server
                // model back into the selector after its queue entry was removed.
                if (!ClientModelManager.isCurrentSyncSession(syncSessionId)) {
                    YesSteveModel.LOGGER.info("[BPM] Discarded lazy model from an old connection: " + modelId);
                    return;
                }
                if (isLocal && !ClientModelManager.isLocalOnlyModel(modelId)) {
                    YesSteveModel.LOGGER.info("[BPM] Discarded superseded local lazy model: " + modelId);
                    return;
                }

                ClientModelInfo parsedBundle = com.elfmcys.yesstevemodel.resource.YSMClientMapper.buildParsedBundle(rawModel, modelId);
                
                boolean success = ClientModelManager.processModelData(parsedBundle, modelId, false, isAuth);
                if (success) {
                    long duration = System.currentTimeMillis() - start;
                    YesSteveModel.LOGGER.info("[BPM] Successfully built and queued model async: " + modelId + " in " + duration + " ms");
                } else {
                    YesSteveModel.LOGGER.error("[BPM] Failed to build model async: " + modelId);
                }
            } catch (Throwable e) {
                YesSteveModel.LOGGER.error("[BPM] Failed to lazily resolve model async: " + modelId, e);
                synchronized (this) {
                    failed = true;
                    isResolving = false;
                }
            }
        }, LAZY_EXECUTOR);
        
        return fallback;
    }

    private ModelAssembly getFallback() {
        ModelAssembly defaultModel = ClientModelManager.getBuiltinDefaultModel();
        if (defaultModel == null || defaultModel == this) {
            defaultModel = ClientModelManager.getLocalModelContext();
        }
        if (defaultModel != null && defaultModel != this && !(defaultModel instanceof LazyModelAssembly)) {
            return defaultModel;
        } else {
            return new ModelAssembly(
                null,
                java.util.Collections.emptyMap(),
                java.util.Collections.emptyMap(),
                null,
                new ServerModelInfo(
                    null,
                    new com.elfmcys.yesstevemodel.resource.models.ModelProperties(1.0f, 1.0f, "", "idle", new com.elfmcys.yesstevemodel.util.data.OrderedStringMap<>(new String[0], new String[0]), new com.elfmcys.yesstevemodel.client.gui.custom.ExtraAnimationButtons[0], new com.elfmcys.yesstevemodel.util.data.StringMapPair[0], true, false, false),
                    new com.elfmcys.yesstevemodel.resource.models.MainModelInfo(0, 0, 0),
                    65535,
                    // ServerModelInfo derives a compact render key from the first
                    // eight hex characters.  A lazy fallback is rendered briefly
                    // during a connection transition, so it needs a real sentinel
                    // hash instead of the old empty string.
                    "00000000000000000000000000000000",
                    "",
                    0L,
                    ""
                ),
                new ModelDisplayAssets(null, false, null, null),
                java.util.Collections.emptyList()
            );
        }
    }

    @Override
    public PlayerModelBundle getAnimationBundle() {
        return resolve().getAnimationBundle();
    }

    @Override
    public List<AbstractTexture> getTextures() {
        return resolve().getTextures();
    }

    @Override
    public ModelResourceBundle getExpressionCache() {
        return resolve().getExpressionCache();
    }

    @Override
    public Map<Identifier, ProjectileModelBundle> getProjectileModels() {
        return resolve().getProjectileModels();
    }

    @Override
    public Map<Identifier, VehicleModelBundle> getVehicleModels() {
        return resolve().getVehicleModels();
    }

    @Override
    public ServerModelInfo getModelData() {
        return resolve().getModelData();
    }

    @Override
    public ModelDisplayAssets getTextureRegistry() {
        return lazyTextureRegistry;
    }

    @Override
    public String getDisplayName(String str) {
        return resolve().getDisplayName(str);
    }

    public synchronized void setResolved(ModelAssembly assembly) {
        this.resolved = assembly;
        this.isResolving = false;
        this.failed = false;
    }

    public synchronized void unresolve() {
        this.resolved = null;
    }
}

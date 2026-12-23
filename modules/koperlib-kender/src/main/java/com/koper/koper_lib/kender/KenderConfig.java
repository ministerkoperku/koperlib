package com.koper.koper_lib.kender;

import com.koper.koper_lib.api.core.KoperConfigFile;

/**
 * How Kender draws: the Vulkan path or vanilla, and the switches for entities, shadows and
 * shader compatibility. These lived in the KGecko settings file; a first load copies them from
 * there, because the field names are the same.
 */
public final class KenderConfig {
    private static final KoperConfigFile<KenderConfig> FILE = new KoperConfigFile<>(
        "kender", KenderConfig.class, KenderConfig::new);
    private static final KoperConfigFile<KenderConfig> OLD = new KoperConfigFile<>(
        "kgecko", KenderConfig.class, KenderConfig::new);
    private static KenderConfig instance;

    public float kenderBlockCullDistance = 128f;
    public String rendering = "koperlib";
    public boolean kenderEntityRender = true;
    // chests and other block entity models on Kender's GPU batches. the owner's GPU reset (2026-12-17) came after
    // chests on a physics body went through here; bodies now keep theirs on the vanilla path, and the image
    // layout every Kender draw got wrong is fixed
    public boolean kenderBlockEntities = true;
    // true = with a Sulkan pack on, hand body blocks back to MC's own render path. On Sulkan 0.6 that path
    // got neither its lighting nor its shadows either (night-fog/shader-bodies scenes, 2026-11-13), so the
    // default keeps kender's fast path and casts into Sulkan's shadow cascades instead
    public boolean kenderShaderCompat = false;
    public boolean kenderShadowCast = true;
    // what draws Create's moving parts: auto (Kender on a shared Vulkan device), kender, flywheel or off
    public String createRender = "auto";

    public enum RenderMode { VANILLA, KOPERLIB }

    private transient RenderMode modeCache;
    private transient String modeCacheOf;

    public RenderMode renderMode() {
        if (rendering == null) return RenderMode.VANILLA;
        if (modeCache != null && rendering == modeCacheOf) return modeCache;
        RenderMode parsed = switch (rendering.trim().toLowerCase()) {
            case "koperlib", "koper", "vulkan" -> RenderMode.KOPERLIB;
            default -> RenderMode.VANILLA;
        };
        modeCacheOf = rendering;
        modeCache = parsed;
        return parsed;
    }

    public static KenderConfig get() {
        if (instance == null) load();
        return instance;
    }

    public static void load() {
        instance = FILE.exists() || !OLD.exists() ? FILE.load() : FILE.adopt(OLD.load());
    }

    public static void save() { FILE.save(get()); }
}

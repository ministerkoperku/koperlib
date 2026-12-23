package com.koper.koper_lib.kodel;

import com.koper.koper_lib.kender.KenderFrame;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * What Kodel last placed through Kender, per model and path, for shader mods that need the scene
 * as geometry (GreenMarine ray tracing: shadows, reflections, GI). Off unless a bridge turns it on,
 * so Kodel pays nothing without one. Matrices are world space (render origin added back).
 */
public final class KodelRayFeed {
    public record Batch(String model, double[] origin, float[] matrices, int count) {}

    private static final Map<String, Batch> BATCHES = new ConcurrentHashMap<>();
    private static volatile boolean enabled;

    private KodelRayFeed() {}

    public static void enable() { enabled = true; }
    public static boolean enabled() { return enabled; }

    public static java.util.Collection<Batch> batches() { return BATCHES.values(); }

    /** Bind-pose mesh: quads of 4 vertices, {@link KodelModelRender#STRIDE} floats each. */
    public static float[] mesh(String model) { return KodelBlockRenderer.restMesh(model); }

    // data: instance records of `stride` floats whose first 16 are the origin-relative model matrix
    static void put(String key, String model, float[] data, int floats, int stride) {
        if (!enabled) return;
        if (data == null || floats <= 0) { BATCHES.remove(key); return; }
        int count = floats / stride;
        float[] m = new float[count * 16];
        for (int i = 0; i < count; i++) System.arraycopy(data, i * stride, m, i * 16, 16);
        BATCHES.put(key, new Batch(model, new double[]{KenderFrame.renderOriginX(), KenderFrame.renderOriginY(),
            KenderFrame.renderOriginZ()}, m, count));
    }

    static void clear(String key) {
        if (enabled) BATCHES.remove(key);
    }

    static void clearAll() { BATCHES.clear(); }
}

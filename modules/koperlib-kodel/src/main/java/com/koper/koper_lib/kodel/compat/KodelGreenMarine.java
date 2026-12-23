package com.koper.koper_lib.kodel.compat;

import com.koper.greenmarine.api.external.ExternalRenderers;
import com.koper.koper_lib.kodel.KodelModelRender;
import com.koper.koper_lib.kodel.KodelRayFeed;
import org.joml.Matrix3f;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.HashMap;
import java.util.Map;

/**
 * Kodel models drawn by Kender (bots, machines, animated blocks) as GreenMarine ray geometry, so
 * they cast RT shadows and show up in reflections. Bind-pose meshes: an animated part shadows in its
 * rest pose, which is what a shadow needs. Kodel textures are not in the block atlas, so the
 * triangles use GreenMarine's tint mode with a neutral colour. Loaded only with GreenMarine.
 */
public final class KodelGreenMarine {
    private static final Map<String, ExternalRenderers.RayMesh> MESHES = new HashMap<>();
    private static final Matrix3f BASIS = new Matrix3f();
    private static final float GREY = 0.55f;

    private KodelGreenMarine() {}

    public static void install() {
        if (ExternalRenderers.API_VERSION != 1) return;
        KodelRayFeed.enable();
        ExternalRenderers.registerRayGeometry("koper_lib:kodel", KodelGreenMarine::instances);
        com.koper.koper_lib.coremod.KoperCore.LOGGER.info("[Kodel/GreenMarine] model ray geometry bridge installed");
    }

    private static void instances(ExternalRenderers.RayFrame frame, ExternalRenderers.RayInstances out) {
        if (!ExternalRenderers.rayGeometryAvailable()) return;
        for (KodelRayFeed.Batch batch : KodelRayFeed.batches()) {
            ExternalRenderers.RayMesh mesh = MESHES.computeIfAbsent(batch.model(), KodelGreenMarine::build);
            if (mesh == null) continue;
            float[] m = batch.matrices();
            double[] o = batch.origin();
            for (int i = 0; i < batch.count(); i++) {
                int b = i * 16;
                BASIS.set(m[b], m[b + 1], m[b + 2], m[b + 4], m[b + 5], m[b + 6], m[b + 8], m[b + 9], m[b + 10]);
                if (Math.abs(BASIS.determinant()) < 1e-8f) continue;
                if (!out.add(mesh, o[0] + m[b + 12], o[1] + m[b + 13], o[2] + m[b + 14], BASIS)) return;
            }
        }
    }

    private static ExternalRenderers.RayMesh build(String model) {
        float[] v = KodelRayFeed.mesh(model);
        int stride = KodelModelRender.STRIDE;
        if (v == null || v.length < stride * 4) return null;
        int quads = v.length / (stride * 4);
        ByteBuffer buf = ByteBuffer.allocateDirect(quads * 2 * ExternalRenderers.TRIANGLE_BYTES).order(ByteOrder.nativeOrder());
        for (int q = 0; q < quads; q++) {
            int base = q * 4 * stride;
            triangle(buf, v, base, base + stride, base + 2 * stride);
            triangle(buf, v, base, base + 2 * stride, base + 3 * stride);
        }
        buf.flip();
        return ExternalRenderers.createMesh(buf);
    }

    private static void triangle(ByteBuffer buf, float[] v, int a, int b, int c) {
        for (int at : new int[]{a, b, c}) { buf.putFloat(v[at]); buf.putFloat(v[at + 1]); buf.putFloat(v[at + 2]); buf.putFloat(0); }
        for (int i = 0; i < 6; i++) buf.putFloat(0);                 // uvs unused in tint mode
        buf.putFloat(ExternalRenderers.SURFACE_TINT);
        buf.putFloat(0);                                              // emission
        buf.putFloat(GREY); buf.putFloat(GREY); buf.putFloat(GREY);
        buf.putFloat(0);                                              // sunlight transmission
    }
}

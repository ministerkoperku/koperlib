package com.koper.koper_lib.kfx.deep;

import net.minecraft.resources.Identifier;
import org.joml.Matrix4fc;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.List;

// Where an effect puts its textured quads and what it does to the whole screen, once per frame.
// Coordinates are in the effect's own space, like KfxFx.draw. Set #texture and
// #look first, they stay until changed. Quads are drawn in the order they come.
public final class KfxStage {
    // Quads drawn at once by all effects together, the rest of the frame's is dropped.
    public static final int MAX_QUADS = 16384;
    static final int QUAD_BYTES = 6 * 28;

    record Run(Identifier texture, int first, int count) {}

    final List<Run> runs = new ArrayList<>();
    private ByteBuffer data = ByteBuffer.allocateDirect(512 * QUAD_BYTES).order(ByteOrder.nativeOrder());
    private int quads, runStart, packedLight, packedErode;
    private Identifier texture;
    private float ox, oy, oz;
    // Camera axes and position in the effect's space, for quads that face the viewer.
    public float rightX, rightY, rightZ, upX, upY, upZ, camX, camY, camZ;
    // Light at the effect, for layers that do not glow by themselves.
    public float worldR = 1, worldG = 1, worldB = 1;

    float shake, flash, flashR, flashG, flashB, impact, aberration, blur, blurX, blurY, blurZ;

    KfxStage() {}

    void begin(Matrix4fc view) {
        quads = runStart = 0;
        runs.clear();
        texture = null;
        rightX = view.m00(); rightY = view.m10(); rightZ = view.m20();
        upX = view.m01(); upY = view.m11(); upZ = view.m21();
        shake = flash = impact = aberration = blur = 0;
    }

    // from the effect's own space to camera relative
    void origin(double x, double y, double z) {
        ox = (float)x; oy = (float)y; oz = (float)z;
        camX = -ox; camY = -oy; camZ = -oz;
    }

    boolean hasQuads() { return quads > 0; }
    boolean hasScreen() { return flash > 0.003f || impact > 0.01f || aberration > 0.003f || blur > 0.003f; }
    int bytes() { return quads * QUAD_BYTES; }

    ByteBuffer finish() {
        closeRun();
        return data.duplicate().order(ByteOrder.nativeOrder()).position(0).limit(bytes());
    }

    private void closeRun() {
        if (quads > runStart) runs.add(new Run(texture, runStart, quads - runStart));
        runStart = quads;
    }

    public void texture(Identifier id) {
        if (id.equals(texture)) return;
        closeRun();
        texture = id;
    }

    // emission: 0 covers what is behind like paint, 1 only adds light
    // brightness: multiplies the colour, over 1 it blooms; up to 31
    // erode: 0..1, how much of the shape noise has eaten away
    // soft: blend into blocks it cuts through instead of showing the cut
    public void look(float emission, float brightness, float erode, boolean soft) {
        packedLight = Math.round(Math.clamp(emission, 0, 1) * 127) | Math.round(Math.clamp(brightness, 0, 31.8f) * 8) << 7;
        packedErode = Math.round(Math.clamp(erode, 0, 1) * 127) | (soft ? 128 : 0);
    }

    private void vertex(float x, float y, float z, float u, float v, int argb) {
        data.putFloat(x + ox).putFloat(y + oy).putFloat(z + oz).putFloat(u).putFloat(v);
        data.put((byte)(argb >> 16)).put((byte)(argb >> 8)).put((byte)argb).put((byte)(argb >>> 24));
        data.putShort((short)packedLight).putShort((short)packedErode);
    }

    // Corners in order around the quad; ab colours the first two, cd the last two.
    public void quad(float ax, float ay, float az, float au, float av, float bx, float by, float bz, float bu, float bv, int ab,
                     float cx, float cy, float cz, float cu, float cv, float dx, float dy, float dz, float du, float dv, int cd) {
        if (quads >= MAX_QUADS || ((ab | cd) >>> 24) == 0) return;
        data.position(quads * QUAD_BYTES);
        if (data.remaining() < QUAD_BYTES) {
            ByteBuffer more = ByteBuffer.allocateDirect(data.capacity() * 2).order(ByteOrder.nativeOrder());
            data.flip();
            data = more.put(data);
        }
        vertex(ax, ay, az, au, av, ab); vertex(bx, by, bz, bu, bv, ab); vertex(cx, cy, cz, cu, cv, cd);
        vertex(ax, ay, az, au, av, ab); vertex(cx, cy, cz, cu, cv, cd); vertex(dx, dy, dz, du, dv, cd);
        quads++;
    }
    public void sprite(float x, float y, float z, float hx, float hy, float hz, float wx, float wy, float wz,
                       float u0, float v0, float u1, float v1, int argb) {
        quad(x - hx - wx, y - hy - wy, z - hz - wz, u0, v1, x + hx - wx, y + hy - wy, z + hz - wz, u1, v1, argb,
            x + hx + wx, y + hy + wy, z + hz + wz, u1, v0, x - hx + wx, y - hy + wy, z - hz + wz, u0, v0, argb);
    }

    // A sprite that faces the viewer, turned by roll radians.
    public void billboard(float x, float y, float z, float halfWide, float halfHigh, float roll,
                          float u0, float v0, float u1, float v1, int argb) {
        float c = (float)Math.cos(roll), s = (float)Math.sin(roll);
        sprite(x, y, z, (rightX * c + upX * s) * halfWide, (rightY * c + upY * s) * halfWide, (rightZ * c + upZ * s) * halfWide,
            (upX * c - rightX * s) * halfHigh, (upY * c - rightY * s) * halfHigh, (upZ * c - rightZ * s) * halfHigh, u0, v0, u1, v1, argb);
    }

    // A strip through n points that faces the viewer; u is given per point, v runs across.
    public void strip(float[] x, float[] y, float[] z, float[] half, float[] u, int[] argb, int n) {
        float lx = 0, ly = 0, lz = 0;
        for (int i = 0; i < n; i++) {
            int a = Math.max(0, i - 1), b = Math.min(n - 1, i + 1);
            float tx = x[b] - x[a], ty = y[b] - y[a], tz = z[b] - z[a], ex = x[i] - camX, ey = y[i] - camY, ez = z[i] - camZ;
            float sx = ty * ez - tz * ey, sy = tz * ex - tx * ez, sz = tx * ey - ty * ex;
            float len = (float)Math.sqrt(sx * sx + sy * sy + sz * sz);
            // looking straight down the strip has no side, keep the last one
            float k = len > 1.0e-6f ? half[i] / len : 0;
            sx *= k; sy *= k; sz *= k;
            if (i > 0) quad(x[i - 1] + lx, y[i - 1] + ly, z[i - 1] + lz, u[i - 1], 0, x[i - 1] - lx, y[i - 1] - ly, z[i - 1] - lz, u[i - 1], 1, argb[i - 1],
                x[i] - sx, y[i] - sy, z[i] - sz, u[i], 1, x[i] + sx, y[i] + sy, z[i] + sz, u[i], 0, argb[i]);
            lx = sx; ly = sy; lz = sz;
        }
    }

    // Shakes the view by up to so many degrees.
    public void shake(float degrees) { shake = Math.max(shake, degrees); }

    // Washes the screen in a colour, 0..1.
    public void flash(int rgb, float amount) {
        if (amount <= flash) return;
        flash = amount;
        flashR = (rgb >> 16 & 255) / 255f; flashG = (rgb >> 8 & 255) / 255f; flashB = (rgb & 255) / 255f;
    }

    // The drawn black and white hit frame, 0..1; over 0.5 it is inverted.
    public void impact(float amount) { impact = Math.max(impact, amount); }
    // Splits the colours toward the screen edge, 0..1.
    public void aberration(float amount) { aberration = Math.max(aberration, amount); }

    // Zoom blur away from a point in the effect's space, 0..1.
    public void blur(float amount, float x, float y, float z) {
        if (amount <= blur) return;
        blur = amount;
        blurX = x + ox; blurY = y + oy; blurZ = z + oz;
    }
}

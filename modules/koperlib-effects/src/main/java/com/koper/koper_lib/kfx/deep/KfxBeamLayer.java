package com.koper.koper_lib.kfx.deep;

import com.koper.koper_lib.kfx.fx.KfxColors;
import com.koper.koper_lib.kfx.fx.KfxFxFrame;
import com.koper.koper_lib.kfx.fx.KfxFxSpec;
import com.koper.koper_lib.kfx.fx.KfxNoise;

// strips from the start to the end: beams, twisting ribbons, and with jitter lightning
record KfxBeamLayer(Span span, Paint paint, int strands, int segments, KfxCurve width, KfxCurve grow, KfxCurve reachCurve,
                    float length, float[] offset, Aim aim, float jitter, float reroll, float twist, KfxCurve coil,
                    float sag, float tile, float scroll) implements KfxLayer {
    // From start to end, or every strand its own way: anywhere, or flat across the axis.
    enum Aim { END, BALL, RING }

    static KfxBeamLayer read(KfxJson o) {
        return new KfxBeamLayer(Span.read(o), Paint.read(o, "beam", false), Math.round(o.number("strands", 1, 1, 64)),
            Math.round(o.number("segments", 16, 1, 96)), o.curve("width", 0.3f), o.curve("grow", 1), o.curve("reach", 1),
            o.number("length", 0, 0, 512), o.numbers("offset", 3), o.pick("direction", Aim.class, Aim.END), o.number("jitter", 0, 0, 32),
            o.number("reroll", 14, 0, 60), o.number("twist", 0, -3600, 3600), o.curve("coil", 0), o.number("sag", 0, -64, 64),
            o.number("tile", 0, 0, 256), o.number("scroll", 0, -256, 256));
    }

    @Override
    public Live create(KfxFxSpec spec, long seed) {
        Paint look = paint.resolve(spec);
        int n = segments + 1;
        float[] x = new float[n], y = new float[n], z = new float[n], w = new float[n], u = new float[n], at = new float[3];
        int[] c = new int[n];
        return new Live() {
            @Override
            public void stage(KfxFxFrame f, KfxStage stage) {
                float now = f.age / 20;
                if (!span.runs(now)) return;
                float s = spec.size(), life = span.life(now), t = now - span.from(), fade = f.fade * span.fade(now);
                KfxLayer.place(f, offset[0] * s, offset[1] * s, offset[2] * s, at);
                boolean aimed = f.length > 0.05f;
                float full = (length > 0 ? length * s : aimed ? f.length : 3 * s) * reachCurve.at(life), thick = s * grow.at(life);
                if (full <= 0 || thick <= 0) return;
                look.begin(stage, life);
                int main = look.argb(stage, life, fade);
                long bolt = reroll > 0 ? (long)(t * reroll) : 0;
                for (int k = 0; k < strands; k++) {
                    long dice = seed + k * 1009L + (jitter > 0 ? bolt * 7177L : 0);
                    float dx = aimed ? f.dx : 0, dy = aimed ? f.dy : 1, dz = aimed ? f.dz : 0;
                    float ux = aimed ? f.ux : 1, uy = aimed ? f.uy : 0, uz = aimed ? f.uz : 0, vx = aimed ? f.vx : 0, vy = aimed ? f.vy : 0, vz = aimed ? f.vz : 1;
                    if (aim != Aim.END) {
                        float a = KfxNoise.hash01(dice, 1) * 6.2832f, ca = (float)Math.cos(a), sa = (float)Math.sin(a), h = 0;
                        if (aim == Aim.BALL) h = KfxNoise.hash01(dice, 2) * 2 - 1;
                        float q = (float)Math.sqrt(1 - h * h), nx = (ux * ca + vx * sa) * q + dx * h, ny = (uy * ca + vy * sa) * q + dy * h, nz = (uz * ca + vz * sa) * q + dz * h;
                        dx = nx; dy = ny; dz = nz;
                        float px = Math.abs(dy) < 0.9f ? dz : 0, py = Math.abs(dy) < 0.9f ? 0 : -dz, pz = Math.abs(dy) < 0.9f ? -dx : dy;
                        float pl = 1 / (float)Math.sqrt(px * px + py * py + pz * pz);
                        ux = px * pl; uy = py * pl; uz = pz * pl;
                        vx = dy * uz - dz * uy; vy = dz * ux - dx * uz; vz = dx * uy - dy * ux;
                    }
                    float shift = 6.2832f * k / strands + (float)Math.toRadians(twist) * t;
                    for (int i = 0; i < n; i++) {
                        float a = i / (float)segments, along = a * full, ends = Math.min(1, 4 * Math.min(a, aim == Aim.END ? 1 - a : 1));
                        float ju = 0, jv = 0;
                        if (jitter > 0) {
                            // two sizes of kink, a bolt with only one looks like a saw
                            ju = kink(dice, i, 0) * jitter * s * ends; jv = kink(dice, i, 1) * jitter * s * ends;
                        }
                        float r = coil.at(a) * s;
                        if (r != 0) {
                            float turn = shift + a * full * 1.4f / Math.max(0.1f, s);
                            ju += (float)Math.cos(turn) * r; jv += (float)Math.sin(turn) * r;
                        }
                        x[i] = at[0] + dx * along + ux * ju + vx * jv;
                        y[i] = at[1] + dy * along + uy * ju + vy * jv - sag * s * 4 * a * (1 - a);
                        z[i] = at[2] + dz * along + uz * ju + vz * jv;
                        w[i] = Math.max(0, width.at(a)) * thick * 0.5f;
                        u[i] = (tile > 0 ? along / (tile * s) : a) - scroll * t;
                        c[i] = main;
                    }
                    stage.strip(x, y, z, w, u, c, n);
                }
            }

            private float kink(long dice, int i, int side) {
                int k = i / 4;
                float f = (i % 4) / 4f, a = KfxNoise.hash01(dice, 40 + k * 2 + side), b = KfxNoise.hash01(dice, 42 + k * 2 + side);
                return (a + (b - a) * f) * 2 - 1 + (KfxNoise.hash01(dice, 300 + i * 2 + side) - 0.5f) * 0.7f;
            }
        };
    }
}

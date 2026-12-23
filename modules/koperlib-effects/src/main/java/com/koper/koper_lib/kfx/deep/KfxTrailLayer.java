package com.koper.koper_lib.kfx.deep;

import com.koper.koper_lib.kfx.fx.KfxColors;
import com.koper.koper_lib.kfx.fx.KfxFxFrame;
import com.koper.koper_lib.kfx.fx.KfxFxSpec;

// ribbons behind points that move with the effect or run around its axis
record KfxTrailLayer(Span span, Paint paint, int strands, float memory, KfxCurve width, float[] offset, KfxCurve orbit,
                     float turn, KfxCurve rise, float wave) implements KfxLayer {
    private static final int POINTS = 48;

    static KfxTrailLayer read(KfxJson o) {
        return new KfxTrailLayer(Span.read(o), Paint.read(o, "trail", false), Math.round(o.number("strands", 1, 1, 32)),
            o.number("memory", 0.4f, 0.02f, 10), o.curve("width", 0.3f), o.numbers("offset", 3), o.curve("orbit", 0),
            o.number("turn", 360, -7200, 7200), o.curve("rise", 0), o.number("wave", 0, 0, 32));
    }

    @Override
    public Live create(KfxFxSpec spec, long seed) {
        return new Trail(spec);
    }

    private final class Trail implements Live {
        private final KfxFxSpec spec;
        private final Paint look;
        // rings of past points per strand, the newest at head
        private final float[][] px = new float[strands][POINTS], py = new float[strands][POINTS], pz = new float[strands][POINTS];
        private final float[] when = new float[POINTS], at = new float[3];
        private final float[] x = new float[POINTS + 1], y = new float[POINTS + 1], z = new float[POINTS + 1], w = new float[POINTS + 1], u = new float[POINTS + 1];
        private final int[] c = new int[POINTS + 1];
        private int head = -1, kept;

        Trail(KfxFxSpec spec) {
            this.spec = spec;
            look = paint.resolve(spec);
        }

        private void point(KfxFxFrame f, float now, int k) {
            // without an end the climb and the radius go by a two second beat
            float s = spec.size(), t = now - span.from(), life = span.ends() ? span.life(now) : t / 2 % 1;
            float a = (float)Math.toRadians(turn) * t + 6.2832f * k / strands, r = orbit.at(life) * s;
            KfxLayer.place(f, offset[0] * s + (float)Math.cos(a) * r, (offset[1] + rise.at(life) + wave * (float)Math.sin(a * 2.3f + k)) * s,
                offset[2] * s + (float)Math.sin(a) * r, at);
        }

        @Override
        public void update(KfxFxFrame f) {
            float now = f.age / 20;
            if (!span.runs(now)) return;
            // evenly in time, so the ribbon is as long at 30 fps as at 300
            if (head >= 0 && now - when[head] < memory / (POINTS - 2)) return;
            head = (head + 1) % POINTS;
            kept = Math.min(kept + 1, POINTS);
            when[head] = now;
            for (int k = 0; k < strands; k++) {
                point(f, now, k);
                px[k][head] = at[0]; py[k][head] = at[1]; pz[k][head] = at[2];
            }
        }

        @Override
        public void stage(KfxFxFrame f, KfxStage stage) {
            float now = f.age / 20, life = span.life(now), fade = f.fade * (span.ends() ? span.fade(Math.min(now, span.to() - 1.0e-4f)) : span.fade(now));
            if (kept < 2 || now < span.from()) return;
            look.begin(stage, life);
            for (int k = 0; k < strands; k++) {
                int n = 0;
                if (span.runs(now)) {
                    point(f, now, k);
                    x[0] = at[0]; y[0] = at[1]; z[0] = at[2];
                    n = add(stage, 0, 0, fade);
                }
                for (int i = 0; i < kept; i++) {
                    int j = Math.floorMod(head - i, POINTS);
                    float old = (now - when[j]) / memory;
                    if (old >= 1) break;
                    x[n] = px[k][j]; y[n] = py[k][j]; z[n] = pz[k][j];
                    // a jump of the anchor or of the beat is a cut, not a ribbon across the sky
                    if (n > 0) {
                        float a = x[n] - x[n - 1], b = y[n] - y[n - 1], d = z[n] - z[n - 1];
                        if (a * a + b * b + d * d > 36 * spec.size() * spec.size() + 36) break;
                    }
                    n = add(stage, n, old, fade);
                }
                if (n > 1) stage.strip(x, y, z, w, u, c, n);
            }
        }

        private int add(KfxStage stage, int i, float old, float fade) {
            // the newest end is pointed too, a square one reads as a strip of paper
            w[i] = Math.max(0, width.at(old)) * (float)Math.sqrt(Math.min(1, old * 7)) * spec.size() * 0.5f;
            u[i] = old;
            c[i] = look.argb(stage, old, fade * (1 - old));
            return i + 1;
        }
    }
}

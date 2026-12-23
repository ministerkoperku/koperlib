package com.koper.koper_lib.kfx.deep;

import com.koper.koper_lib.kfx.fx.KfxFxFrame;
import com.koper.koper_lib.kfx.fx.KfxFxSpec;
import com.koper.koper_lib.kfx.fx.KfxNoise;
import org.joml.Quaternionf;
import org.joml.Vector3f;

// big textured shapes: the slash, the ring of air, the wall of wind, the sigil and the crack on the floor
record KfxMeshLayer(Span span, Paint paint, Form form, int repeat, float every, float life, KfxCurve size, KfxCurve height,
                    float band, float arc, float top, float[] offset, float scatter, float[] tilt, float[] anyTilt, float spin,
                    float sweep, float[] tile, float[] scroll) implements KfxLayer {
    // A flat plate, a flat band, a blade's arc, an open tube and a ball, all across the axis.
    enum Form { DISC, RING, SLASH, TUBE, BALL }

    static KfxMeshLayer read(KfxJson o) {
        Form form = o.pick("form", Form.class, Form.RING);
        String texture = switch (form) { case DISC -> "circle"; case RING -> "wind"; case SLASH -> "slash"; case TUBE -> "wind"; case BALL -> "energy"; };
        return new KfxMeshLayer(Span.read(o), Paint.read(o, texture, false), form, Math.round(o.number("repeat", 1, 1, 64)),
            o.number("every", 0.05f, 0, 10), o.number("life", 0, 0, 600), o.curve("size", 1), o.curve("height", 1), o.number("band", 0.35f, 0.01f, 1),
            o.number("arc", form == Form.SLASH ? 200 : 360, 5, 360), o.number("top", 1, 0, 8), o.numbers("offset", 3), o.number("scatter", 0, 0, 64),
            o.numbers("tilt", 3), o.numbers("random_tilt", 3), o.number("spin", 0, -7200, 7200), o.number("sweep", 0, 0, 1),
            o.numbers("tile", 1, 1), o.numbers("scroll", 0, 0));
    }

    @Override
    public Live create(KfxFxSpec spec, long seed) {
        return new Mesh(spec, seed);
    }

    private final class Mesh implements Live {
        private final KfxFxSpec spec;
        private final long seed;
        private final Paint look;
        private final Quaternionf turn = new Quaternionf();
        private final Vector3f p = new Vector3f();
        private final float[] at = new float[3];
        private KfxFxFrame f;

        Mesh(KfxFxSpec spec, long seed) {
            this.spec = spec;
            this.seed = seed;
            look = paint.resolve(spec);
        }

        // a point of the shape, y along the axis, into the effect's space
        private void put(float x, float y, float z) {
            p.set(x, y, z).rotate(turn);
            boolean aimed = f.length > 0.05f;
            float a = p.x, b = p.y, c = p.z;
            if (aimed) p.set(f.ux * a + f.dx * b + f.vx * c, f.uy * a + f.dy * b + f.vy * c, f.uz * a + f.dz * b + f.vz * c);
            p.add(at[0], at[1], at[2]);
        }

        @Override
        public void stage(KfxFxFrame frame, KfxStage stage) {
            f = frame;
            float now = f.age / 20, s = spec.size();
            if (now < span.from()) return;
            float each = life > 0 ? life : span.ends() ? span.to() - span.from() : 0;
            for (int i = 0; i < repeat; i++) {
                float start = span.from() + i * every, age = now - start;
                if (age < 0 || each > 0 && age >= each || each == 0 && !span.runs(now)) continue;
                float t = each > 0 ? age / each : 0, fade = f.fade * (each > 0 ? 1 : span.fade(now));
                if (each > 0 && span.fadeIn() > 0) fade *= Math.min(1, age / span.fadeIn());
                if (each > 0 && span.fadeOut() > 0) fade *= Math.min(1, (each - age) / span.fadeOut());
                float r = size.at(t) * s, h = height.at(t) * s;
                int argb = look.argb(stage, t, fade);
                if (r <= 0 || argb >>> 24 == 0) continue;
                long dice = seed + i * 131L;
                KfxLayer.place(f, offset[0] * s + any(dice, 1) * scatter * s, offset[1] * s + any(dice, 2) * scatter * s, offset[2] * s + any(dice, 3) * scatter * s, at);
                turn.identity().rotateXYZ(rad(tilt[0] + any(dice, 4) * anyTilt[0]), rad(tilt[1] + any(dice, 5) * anyTilt[1]), rad(tilt[2] + any(dice, 6) * anyTilt[2]))
                    .rotateY(rad(spin * age));
                look.begin(stage, t);
                shape(stage, r, h, t, age, argb);
            }
        }

        private void shape(KfxStage stage, float r, float h, float t, float age, int argb) {
            int cell = look.frame(t, age, 0);
            float cw = 1f / look.columns(), ch = 1f / look.rows(), u0 = cell % look.columns() * cw, v0 = cell / look.columns() * ch;
            if (form == Form.DISC) {
                float[] c = new float[12];
                for (int k = 0; k < 4; k++) {
                    put(k == 1 || k == 2 ? r : -r, 0, k > 1 ? r : -r);
                    c[k * 3] = p.x; c[k * 3 + 1] = p.y; c[k * 3 + 2] = p.z;
                }
                stage.quad(c[0], c[1], c[2], u0, v0, c[3], c[4], c[5], u0 + cw, v0, argb, c[6], c[7], c[8], u0 + cw, v0 + ch, c[9], c[10], c[11], u0, v0 + ch, argb);
                return;
            }
            // sweep: the blade runs along its arc in that share of its life
            float drawn = sweep > 0 ? Math.min(1, t / sweep) : 1, open = rad(arc);
            int around = Math.max(6, Math.round(arc / 7.5f)), rows = form == Form.BALL ? 12 : form == Form.TUBE ? 4 : 1;
            float su = scroll[0] * age, sv = scroll[1] * age;
            float[] last = new float[(rows + 1) * 3], next = new float[(rows + 1) * 3];
            for (int i = 0; i <= around; i++) {
                float a = i / (float)around, ang = -open / 2 + a * open * drawn, ca = (float)Math.sin(ang), sa = (float)Math.cos(ang);
                for (int j = 0; j <= rows; j++) {
                    float b = j / (float)rows;
                    switch (form) {
                        case TUBE -> { float q = r * (1 + (top - 1) * b); put(ca * q, h * b, sa * q); }
                        case BALL -> { float e = (b - 0.5f) * (float)Math.PI, q = (float)Math.cos(e) * r; put(ca * q, (float)Math.sin(e) * r, sa * q); }
                        default -> { float q = r * (1 - band * b); put(ca * q, 0, sa * q); }
                    }
                    next[j * 3] = p.x; next[j * 3 + 1] = p.y; next[j * 3 + 2] = p.z;
                }
                if (i > 0) for (int j = 0; j < rows; j++) {
                    int m = j * 3, n = m + 3;
                    float ua = (i - 1f) / around * tile[0] + su, ub = a * tile[0] + su, va = j / (float)rows, vb = (j + 1f) / rows;
                    // a tube's texture has its top edge up
                    if (form == Form.TUBE) { va = 1 - va; vb = 1 - vb; }
                    va = va * tile[1] + sv; vb = vb * tile[1] + sv;
                    stage.quad(last[m], last[m + 1], last[m + 2], ua, va, last[n], last[n + 1], last[n + 2], ua, vb, argb,
                        next[n], next[n + 1], next[n + 2], ub, vb, next[m], next[m + 1], next[m + 2], ub, va, argb);
                }
                float[] swap = last; last = next; next = swap;
            }
        }

        private static float rad(float degrees) { return (float)Math.toRadians(degrees); }
        private static float any(long dice, int i) { return KfxNoise.hash01(dice, i) * 2 - 1; }
    }
}

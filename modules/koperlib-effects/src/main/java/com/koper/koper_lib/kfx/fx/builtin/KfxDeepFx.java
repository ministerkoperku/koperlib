package com.koper.koper_lib.kfx.fx.builtin;

import com.koper.koper_lib.kfx.KfxPaint;
import com.koper.koper_lib.kfx.deep.KfxVolume;
import com.koper.koper_lib.kfx.deep.KfxVolume.Kind;
import com.koper.koper_lib.kfx.deep.KfxVolumeSink;
import com.koper.koper_lib.kfx.fx.KfxColors;
import com.koper.koper_lib.kfx.fx.KfxFx;
import com.koper.koper_lib.kfx.fx.KfxFxBook;
import com.koper.koper_lib.kfx.fx.KfxFxFrame;
import com.koper.koper_lib.kfx.fx.KfxFxSpec;
import com.koper.koper_lib.kfx.fx.KfxNoise;
import com.koper.koper_lib.kfx.fx.KfxSwarm;

// raymarched effects: real volumes from the deep renderer, with sparks from the particle side on top
final class KfxDeepFx {
    private static final float TICK = 1 / 20f;

    private KfxDeepFx() {}

    static void register() {
        KfxFxBook.register("koper_lib:deep/fire", Fire::new);
        KfxFxBook.register("koper_lib:deep/smoke", Smoke::new);
        KfxFxBook.register("koper_lib:deep/jet", Jet::new);
        KfxFxBook.register("koper_lib:deep/explosion", Explosion::new);
        KfxFxBook.register("koper_lib:deep/plasma", spec -> new Orb(spec, Kind.PLASMA));
        KfxFxBook.register("koper_lib:deep/singularity", spec -> new Orb(spec, Kind.SINGULARITY));
        KfxFxBook.register("koper_lib:deep/shockwave", Shockwave::new);
    }

    // white is what a node without a colour has, and means the natural one here
    private static int color(KfxFxSpec spec, int natural) {
        return (spec.color() & 0xFFFFFF) == 0xFFFFFF ? natural : spec.color();
    }

    private static int hot(KfxFxSpec spec, int color, int natural, int naturalHot) {
        if ((spec.coreColor() >>> 24) != 0) return spec.coreColor();
        return color == natural ? naturalHot : KfxColors.mix(color, 0xFFFFFFFF, 0.72f) | 0xFF000000;
    }

    private static float seed(KfxFxSpec spec) {
        return KfxNoise.hash01(spec.seed(), 11) * 90;
    }

    private static float turbulence(KfxFxSpec spec) {
        return spec.noise() > 0 ? spec.noise() : 1;
    }

    // a light that never moves reads as a lamp, not as fire
    private static float flicker(float age, float seed) {
        return 0.86f + 0.09f * (float)Math.sin(age * 0.83f + seed) + 0.07f * (float)Math.sin(age * 1.91f + seed * 2.3f);
    }

    private abstract static class Deep implements KfxFx {
        static final int FLAME = 0xFFFF5A14, FLAME_HOT = 0xFFFFDC8C;
        final KfxFxSpec spec;
        final float s, seed;

        Deep(KfxFxSpec spec) {
            this.spec = spec;
            s = Math.max(0.05f, spec.size());
            seed = seed(spec);
        }

        @Override public void update(KfxFxFrame f) {}
        @Override public void draw(KfxFxFrame f, KfxPaint paint) {}

        // the anchors give the direction and height; a single point grows straight up
        void stand(KfxVolume v, KfxFxFrame f, float defaultLength) {
            v.at(f.sx, f.sy, f.sz);
            if (f.length > 0.05f) v.axis(f.dx, f.dy, f.dz).size(s, f.length);
            else v.axis(0, 1, 0).size(s, defaultLength);
            v.time = f.age * TICK;
            v.fade = f.fade;
            v.seed = seed;
        }
    }

    private static final class Fire extends Deep {
        private final KfxVolume v = new KfxVolume(Kind.FIRE);
        private final KfxVolume smoke;
        private final KfxSwarm embers;
        private final int color, hot;

        Fire(KfxFxSpec spec) {
            super(spec);
            color = color(spec, FLAME);
            hot = hot(spec, color, FLAME, FLAME_HOT);
            embers = new KfxSwarm(spec.count(), spec.seed());
            // a bigger fire burns dirty
            smoke = spec.atLeast(1.4f) ? new KfxVolume(Kind.SMOKE) : null;
        }

        @Override
        public void update(KfxFxFrame f) {
            float len = f.length > 0.05f ? f.length : s * 3.2f;
            float ax = f.length > 0.05f ? f.dx : 0, ay = f.length > 0.05f ? f.dy : 1, az = f.length > 0.05f ? f.dz : 0;
            for (int n = embers.emit(spec.count() / 55f * spec.intensity(), f.dt); n > 0; n--) {
                float h = embers.rand() * 0.5f * len, up = (0.04f + 0.05f * embers.rand()) * (float)Math.sqrt(len) * spec.speed();
                embers.spawn(f.sx + ax * h + embers.signed() * s * 0.5f, f.sy + ay * h, f.sz + az * h + embers.signed() * s * 0.5f,
                    ax * up, ay * up, az * up, 18 + embers.rand() * 34, 0.6f + embers.rand() * 0.8f);
            }
            embers.curl(f.dt, 0.010f, 0.9f / (float)Math.sqrt(s), f.age * 0.04f);
            embers.integrate(f.dt, 0.04f, 0, 0.0015f, 0);
        }

        @Override
        public void draw(KfxFxFrame f, KfxPaint p) {
            FxKit.streaks(p, embers, f, hot, color, 0.016f * (float)Math.sqrt(s), 1.3f);
        }

        @Override
        public void volumes(KfxFxFrame f, KfxVolumeSink out) {
            stand(v, f, s * 3.2f);
            v.colors(color, hot).look(turbulence(spec), 1, spec.speed(), 1);
            v.emission = 0.7f + 0.3f * spec.intensity();
            float power = spec.glow() * flicker(f.age, seed);
            v.light(KfxColors.mix(color, hot, 0.35f), 1.5f * power, 3 + 5.5f * s);
            if (smoke != null) {
                float up = v.length * 0.62f;
                smoke.at(v.x + v.ax * up, v.y + v.ay * up, v.z + v.az * up).axis(v.ax * 0.4f, v.ay * 0.4f + 0.6f, v.az * 0.4f)
                    .size(s * 1.1f, v.length * 1.7f).colors(0xFF3A3634, color).look(1, 0.42f * spec.intensity(), 1.1f * spec.speed(), 0);
                smoke.emission = 0.5f;
                smoke.time = v.time; smoke.fade = f.fade; smoke.seed = seed + 5;
                out.add(smoke);
            }
            out.add(v);
        }
    }

    private static final class Smoke extends Deep {
        private final KfxVolume v = new KfxVolume(Kind.SMOKE);

        Smoke(KfxFxSpec spec) { super(spec); }

        @Override
        public void volumes(KfxFxFrame f, KfxVolumeSink out) {
            stand(v, f, s * 5);
            boolean lit = (spec.coreColor() >>> 24) != 0;
            v.colors(color(spec, 0xFF9A9691), lit ? spec.coreColor() : 0).look(turbulence(spec), spec.intensity(), spec.speed(), 0);
            v.emission = lit ? spec.glow() : 0;
            out.add(v);
        }
    }

    private static final class Jet extends Deep {
        private final KfxVolume v = new KfxVolume(Kind.JET);
        private final int color, hot;

        Jet(KfxFxSpec spec) {
            super(spec);
            // variant 1 is a clean burning nozzle, blue with shock diamonds
            int natural = spec.variant() == 1 ? 0xFF3E7BFF : FLAME;
            color = color(spec, natural);
            hot = hot(spec, color, natural, spec.variant() == 1 ? 0xFFE8F4FF : FLAME_HOT);
        }

        @Override
        public void volumes(KfxFxFrame f, KfxVolumeSink out) {
            stand(v, f, s * 8);
            v.colors(color, hot).look(turbulence(spec), 1, spec.speed(), 1.6f);
            v.emission = spec.intensity();
            v.variant = spec.variant();
            v.light(KfxColors.mix(color, hot, 0.4f), 1.3f * spec.glow() * flicker(f.age * 1.7f, seed), 3 + 6 * s);
            out.add(v);
        }
    }

    // fireball, blast wave, flash and burning debris. variant 1 leaves the wave out
    private static final class Explosion extends Deep {
        private final KfxVolume ball = new KfxVolume(Kind.EXPLOSION), wave = new KfxVolume(Kind.SHOCKWAVE);
        private final KfxSwarm debris;
        private final int color, hot;
        private final float ticks;
        private boolean fired;

        Explosion(KfxFxSpec spec) {
            super(spec);
            color = color(spec, FLAME);
            hot = hot(spec, color, FLAME, FLAME_HOT);
            debris = new KfxSwarm(spec.count(), spec.seed());
            // a big blast is slow to the eye
            ticks = (26 + 20 * (float)Math.sqrt(s)) / Math.max(0.1f, spec.speed());
        }

        @Override
        public void update(KfxFxFrame f) {
            if (!fired) {
                fired = true;
                FxKit.spray(debris, debris.capacity(), f.sx, f.sy, f.sz, 0, 0.45f, 0, 1.0f,
                    0.10f * s, 0.34f * s, ticks * 0.3f, ticks * 0.8f, 1);
            }
            debris.integrate(f.dt, 0.06f, 0, -0.018f, 0);
        }

        @Override
        public void draw(KfxFxFrame f, KfxPaint p) {
            FxKit.streaks(p, debris, f, hot, color, 0.028f * (float)Math.sqrt(s), 2.6f);
        }

        @Override
        public void volumes(KfxFxFrame f, KfxVolumeSink out) {
            float life = f.age / ticks;
            if (life >= 1) return;
            ball.at(f.sx, f.sy, f.sz).size(s, 0).colors(color, hot).look(turbulence(spec), 1, spec.speed(), 0);
            ball.time = f.age * TICK; ball.life = life; ball.seed = seed; ball.fade = f.fade;
            ball.emission = spec.intensity();
            float flash = (float)Math.exp(-life * 7);
            ball.light(KfxColors.mix(color, hot, 0.5f), 4.5f * spec.glow() * flash, 5 + 8 * s);
            out.add(ball);
            float t = f.age / (ticks * 0.34f);
            if (spec.variant() != 1 && t < 1) {
                wave.at(f.sx, f.sy, f.sz).size(s * (0.3f + 3.4f * FxKit.easeOut(t)), 0).colors(hot, hot);
                wave.fade = f.fade * (1 - t) * (1 - t);
                wave.emission = 0.6f;
                wave.refraction = 1.4f;
                out.add(wave);
            }
        }
    }

    private static final class Shockwave extends Deep {
        private final KfxVolume v = new KfxVolume(Kind.SHOCKWAVE);

        Shockwave(KfxFxSpec spec) { super(spec); }

        @Override
        public void volumes(KfxFxFrame f, KfxVolumeSink out) {
            float t = f.age / (9 + 5 * (float)Math.sqrt(s)) * spec.speed();
            if (t >= 1) return;
            v.at(f.sx, f.sy, f.sz).size(s * (0.05f + 0.95f * FxKit.easeOut(t)), 0).colors(spec.color(), spec.hot());
            v.fade = f.fade * (1 - t) * (1 - t);
            v.emission = spec.glow();
            v.refraction = 1.4f * spec.intensity();
            out.add(v);
        }
    }

    private static final class Orb extends Deep {
        private final KfxVolume v;
        private final int color, hot;

        Orb(KfxFxSpec spec, Kind kind) {
            super(spec);
            v = new KfxVolume(kind);
            int natural = kind == Kind.PLASMA ? 0xFF6A3CFF : 0xFFFF6A1E;
            color = color(spec, natural);
            hot = hot(spec, color, natural, kind == Kind.PLASMA ? 0xFFF0E4FF : 0xFFFFE9C8);
        }

        @Override
        public void volumes(KfxFxFrame f, KfxVolumeSink out) {
            v.at(f.sx, f.sy, f.sz).size(s, 0).colors(color, hot);
            v.time = f.age * TICK; v.fade = f.fade; v.seed = seed;
            v.emission = spec.intensity();
            if (v.kind == Kind.SINGULARITY) {
                // the disc lies across the line between the anchors, tilted a little when there is none
                if (f.length > 0.05f) v.axis(f.dx, f.dy, f.dz);
                else v.axis(0.28f, 1, 0.16f);
                v.look(1, 1, spec.speed(), 1);
                v.light(color, 0.9f * spec.glow(), 2 + 3 * s);
            } else {
                v.look(turbulence(spec), 1, spec.speed(), 1.4f);
                v.light(color, 1.2f * spec.glow() * flicker(f.age, seed), 3 + 4 * s);
            }
            out.add(v);
        }
    }
}

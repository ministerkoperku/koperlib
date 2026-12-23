package com.koper.koper_lib.kfx.deep;

import com.koper.koper_lib.kfx.fx.KfxFxFrame;
import com.koper.koper_lib.kfx.fx.KfxFxSpec;
import com.koper.koper_lib.kfx.fx.KfxSwarm;

import java.util.Arrays;

// textured particles. the file speaks in seconds and blocks, the swarm in ticks
record KfxEmitterLayer(Span span, Paint paint, float rate, int burst, float every, int count, float[] life, float[] speed,
                       float spread, From from, float[] reach, Aim aim, float[] offset, float[] acceleration, float drag, float curl,
                       float swirl, float pull, KfxCurve size, float[] roll, float[] spin, KfxCurve squash, Face face,
                       float stretch, boolean locked) implements KfxLayer {
    // Where particles are born: a point, in a ball, on a flat ring or disc across the axis, or up a column.
    enum From { POINT, BALL, RING, DISC, COLUMN }
    // Where they fly: along the axis, away from the middle, or into it.
    enum Aim { AXIS, OUT, IN }
    // Toward the viewer, drawn out along their flight, or lying across the axis.
    enum Face { CAMERA, FLIGHT, FLAT }

    private static final int MAX = 1500;

    static KfxEmitterLayer read(KfxJson o) {
        KfxEmitterLayer out = new KfxEmitterLayer(Span.read(o), Paint.read(o, "glow", true), o.number("rate", 0, 0, 5000),
            Math.round(o.number("burst", 0, 0, MAX)), o.number("burst_every", 0, 0, 60), Math.round(o.number("count", 400, 1, MAX)),
            o.range("life", 1, 1), o.range("speed", 0, 0), o.number("spread", 0, 0, 180), o.pick("shape", From.class, From.POINT),
            o.range("shape_size", 0.5f, 0.5f), o.pick("direction", Aim.class, Aim.AXIS), o.numbers("offset", 3), o.numbers("acceleration", 3),
            o.number("drag", 0, 0, 60), o.number("curl", 0, 0, 100), o.number("swirl", 0, -3600, 3600), o.number("pull", 0, -500, 500),
            o.curve("size", 0.2f), o.range("rotation", 0, 0), o.range("rot_speed", 0, 0), o.curve("squash", 0),
            o.pick("face", Face.class, Face.CAMERA), o.number("stretch", 0.06f, 0, 5), o.flag("locked", false));
        if (out.rate == 0 && out.burst == 0) throw o.bad("gives off nothing: set rate or burst");
        if (out.life[0] <= 0 || out.life[1] < out.life[0]) throw KfxJson.bad(o.path + ".life", "must be [least, most] over 0");
        return out;
    }

    @Override
    public Live create(KfxFxSpec spec, long seed) {
        return new Emitter(spec, seed);
    }

    private final class Emitter implements Live {
        private final KfxFxSpec spec;
        private final KfxSwarm swarm;
        private final Paint look;
        private final float[] at = new float[3];
        private final Integer[] order;
        private final float[] depth;
        private final float s;
        private float lastX, lastY, lastZ, nextBurst;
        private boolean placed;

        Emitter(KfxFxSpec spec, long seed) {
            this.spec = spec;
            s = spec.size();
            swarm = new KfxSwarm(count, seed);
            look = paint.resolve(spec);
            // paint covers what is behind it and has to go far to near, pure light adds up in any order
            order = paint.emission() < 0.95f ? new Integer[count] : null;
            depth = order == null ? null : new float[count];
            nextBurst = span.from();
        }

        private float roll(float[] range) { return range[0] + (range[1] - range[0]) * swarm.rand(); }

        @Override
        public void update(KfxFxFrame f) {
            float now = f.age / 20, dt = f.dt;
            KfxLayer.place(f, offset[0] * s, offset[1] * s, offset[2] * s, at);
            if (locked && placed) for (int i = 0; i < swarm.size(); i++) {
                swarm.x[i] += at[0] - lastX; swarm.y[i] += at[1] - lastY; swarm.z[i] += at[2] - lastZ;
            }
            lastX = at[0]; lastY = at[1]; lastZ = at[2];
            placed = true;
            boolean aimed = f.length > 0.05f;
            float dx = aimed ? f.dx : 0, dy = aimed ? f.dy : 1, dz = aimed ? f.dz : 0;
            if (swirl != 0 || pull != 0) for (int i = 0; i < swarm.size(); i++) {
                float rx = swarm.x[i] - at[0], ry = swarm.y[i] - at[1], rz = swarm.z[i] - at[2];
                if (pull != 0) {
                    float k = pull * s / 400 * dt / Math.max(0.05f, (float)Math.sqrt(rx * rx + ry * ry + rz * rz));
                    swarm.vx[i] -= rx * k; swarm.vy[i] -= ry * k; swarm.vz[i] -= rz * k;
                }
                if (swirl != 0) {
                    // turn place and flight about the axis, so a ring of sparks stays a ring
                    float a = (float)Math.toRadians(swirl) / 20 * dt, c = (float)Math.cos(a), q = (float)Math.sin(a);
                    turn(rx, ry, rz, dx, dy, dz, c, q);
                    swarm.x[i] = at[0] + tx; swarm.y[i] = at[1] + ty; swarm.z[i] = at[2] + tz;
                    turn(swarm.vx[i], swarm.vy[i], swarm.vz[i], dx, dy, dz, c, q);
                    swarm.vx[i] = tx; swarm.vy[i] = ty; swarm.vz[i] = tz;
                }
            }
            if (curl != 0) swarm.curl(dt, curl * s / 400, 0.9f / Math.max(0.2f, s), f.age * 0.04f);
            swarm.integrate(dt, 1 - (float)Math.exp(-drag / 20), acceleration[0] * s / 400, acceleration[1] * s / 400, acceleration[2] * s / 400);

            if (!span.runs(now)) return;
            float detail = f.quality == 0 ? 0.5f : f.quality == 1 ? 0.75f : 1;
            for (int n = swarm.emit(rate * detail / 20, dt); n > 0; n--) spawn(f, dx, dy, dz);
            if (burst > 0 && now >= nextBurst) {
                for (int n = Math.max(1, Math.round(burst * detail)); n > 0; n--) spawn(f, dx, dy, dz);
                nextBurst = every > 0 ? Math.max(nextBurst + every, now) : Float.MAX_VALUE;
            }
        }

        private float tx, ty, tz;

        private void turn(float x, float y, float z, float ax, float ay, float az, float c, float q) {
            float d = (x * ax + y * ay + z * az) * (1 - c);
            tx = x * c + (ay * z - az * y) * q + ax * d;
            ty = y * c + (az * x - ax * z) * q + ay * d;
            tz = z * c + (ax * y - ay * x) * q + az * d;
        }

        private void spawn(KfxFxFrame f, float dx, float dy, float dz) {
            float ux = f.length > 0.05f ? f.ux : 1, uy = f.length > 0.05f ? f.uy : 0, uz = f.length > 0.05f ? f.uz : 0;
            float vx = f.length > 0.05f ? f.vx : 0, vy = f.length > 0.05f ? f.vy : 0, vz = f.length > 0.05f ? f.vz : 1;
            float a = swarm.rand() * 6.2832f, ca = (float)Math.cos(a), sa = (float)Math.sin(a), r = roll(reach) * s;
            float ox = 0, oy = 0, oz = 0;
            switch (from) {
                case POINT -> {}
                case BALL -> {
                    float h = swarm.signed(), w = (float)Math.sqrt(1 - h * h), d = r * (float)Math.cbrt(swarm.rand());
                    ox = ca * w * d; oy = h * d; oz = sa * w * d;
                }
                case RING -> { ox = (ux * ca + vx * sa) * r; oy = (uy * ca + vy * sa) * r; oz = (uz * ca + vz * sa) * r; }
                case DISC -> {
                    float d = r * (float)Math.sqrt(swarm.rand());
                    ox = (ux * ca + vx * sa) * d; oy = (uy * ca + vy * sa) * d; oz = (uz * ca + vz * sa) * d;
                }
                case COLUMN -> {
                    float h = swarm.rand() * f.length;
                    ox = (ux * ca + vx * sa) * r + dx * h; oy = (uy * ca + vy * sa) * r + dy * h; oz = (uz * ca + vz * sa) * r + dz * h;
                }
            }
            float mx = dx, my = dy, mz = dz;
            if (aim != Aim.AXIS) {
                float along = from == From.COLUMN ? ox * dx + oy * dy + oz * dz : 0;
                mx = ox - dx * along; my = oy - dy * along; mz = oz - dz * along;
                float l = (float)Math.sqrt(mx * mx + my * my + mz * mz);
                if (l < 1.0e-4f) {
                    float h = swarm.signed(), w = (float)Math.sqrt(1 - h * h);
                    mx = ca * w; my = h; mz = sa * w; l = 1;
                }
                float k = (aim == Aim.IN ? -1 : 1) / l;
                mx *= k; my *= k; mz *= k;
            }
            if (spread > 0) {
                // even over the cap of the sphere, not bunched at its middle
                float ch = 1 - swarm.rand() * (1 - (float)Math.cos(Math.toRadians(spread))), sh = (float)Math.sqrt(1 - ch * ch);
                float b = swarm.rand() * 6.2832f, px = Math.abs(my) < 0.9f ? mz : 0, py = Math.abs(my) < 0.9f ? 0 : -mz, pz = Math.abs(my) < 0.9f ? -mx : my;
                float pl = 1 / Math.max(1.0e-4f, (float)Math.sqrt(px * px + py * py + pz * pz));
                px *= pl; py *= pl; pz *= pl;
                float qx = my * pz - mz * py, qy = mz * px - mx * pz, qz = mx * py - my * px, cb = (float)Math.cos(b) * sh, sb = (float)Math.sin(b) * sh;
                mx = mx * ch + px * cb + qx * sb; my = my * ch + py * cb + qy * sb; mz = mz * ch + pz * cb + qz * sb;
            }
            float v = roll(speed) * s * spec.speed() / 20;
            swarm.spawn(at[0] + ox, at[1] + oy, at[2] + oz, mx * v, my * v, mz * v, roll(life) * 20, swarm.signed());
        }

        @Override
        public void stage(KfxFxFrame f, KfxStage stage) {
            int n = swarm.size();
            if (n == 0) return;
            if (order != null) {
                for (int i = 0; i < n; i++) {
                    order[i] = i;
                    float a = swarm.x[i] - stage.camX, b = swarm.y[i] - stage.camY, c = swarm.z[i] - stage.camZ;
                    depth[i] = a * a + b * b + c * c;
                }
                Arrays.sort(order, 0, n, (a, b) -> Float.compare(depth[b], depth[a]));
            }
            // the frame may be between two ticks of the pause menu, but never past a life
            for (int k = 0; k < n; k++) {
                int i = order == null ? k : order[k];
                float t = swarm.t(i), age = swarm.age[i] / 20, dice = swarm.seed[i] / 1000;
                float half = size.at(t, swarm.size[i]) * s * 0.5f;
                if (half <= 0) continue;
                look.begin(stage, t);
                int argb = look.argb(stage, t, f.fade), cell = look.frame(t, age, dice);
                float cw = 1f / look.columns(), ch = 1f / look.rows(), u = cell % look.columns() * cw, v = cell / look.columns() * ch;
                float sq = squash.at(t), wide = half * (float)Math.pow(2, -sq), high = half * (float)Math.pow(2, sq);
                float other = dice * 7.31f % 1, turn = (float)Math.toRadians(roll[0] + (roll[1] - roll[0]) * dice + (spin[0] + (spin[1] - spin[0]) * other) * age);
                float x = swarm.x[i], y = swarm.y[i], z = swarm.z[i];
                switch (face) {
                    case CAMERA -> stage.billboard(x, y, z, wide, high, turn, u, v, u + cw, v + ch, argb);
                    case FLAT -> {
                        boolean aimed = f.length > 0.05f;
                        float c = (float)Math.cos(turn), q = (float)Math.sin(turn);
                        float ux = aimed ? f.ux : 1, uy = aimed ? f.uy : 0, uz = aimed ? f.uz : 0, vx = aimed ? f.vx : 0, vy = aimed ? f.vy : 0, vz = aimed ? f.vz : 1;
                        stage.sprite(x, y, z, (ux * c + vx * q) * wide, (uy * c + vy * q) * wide, (uz * c + vz * q) * wide,
                            (vx * c - ux * q) * high, (vy * c - uy * q) * high, (vz * c - uz * q) * high, u, v, u + cw, v + ch, argb);
                    }
                    case FLIGHT -> {
                        float mx = swarm.vx[i] * 20, my = swarm.vy[i] * 20, mz = swarm.vz[i] * 20, sp = (float)Math.sqrt(mx * mx + my * my + mz * mz);
                        if (sp < 1.0e-3f) { stage.billboard(x, y, z, wide, high, turn, u, v, u + cw, v + ch, argb); continue; }
                        float ex = x - stage.camX, ey = y - stage.camY, ez = z - stage.camZ, wx = my * ez - mz * ey, wy = mz * ex - mx * ez, wz = mx * ey - my * ex;
                        float wl = (float)Math.sqrt(wx * wx + wy * wy + wz * wz);
                        if (wl < 1.0e-5f) continue;
                        float w = high / wl, l = (wide + sp * stretch * 0.5f) / sp;
                        stage.sprite(x, y, z, mx * l, my * l, mz * l, wx * w, wy * w, wz * w, u, v, u + cw, v + ch, argb);
                    }
                }
            }
        }
    }
}

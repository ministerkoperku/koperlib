package com.koper.koper_lib.kfx.deep;

import net.minecraft.resources.Identifier;

// One raymarched volume for one frame: fire, smoke, a fireball, a jet, plasma, a shockwave or a black hole.
// An effect keeps its volumes in fields, changes them every frame and hands them to a
// KfxVolumeSink. Positions are in the effect's simulation space, like everything else a
// com.koper.koper_lib.kfx.fx.KfxFx draws. The GPU evaluates the matter inside from the values
// below, so a volume costs no particles and looks right from any side, including from the inside.
public final class KfxVolume {
    // The order is shared with kfx_deep_volume.fsh.
    public enum Kind { FIRE, SMOKE, EXPLOSION, JET, PLASMA, SHOCKWAVE, SINGULARITY, CUSTOM }

    // The box a custom shader gets: a column along the axis, or a ball around the position.
    public enum Shape { COLUMN, BALL }

    public final Kind kind;
    // Fragment shader of a Kind#CUSTOM volume, null for the built-in kinds.
    public final Identifier shader;
    public final Shape shape;
    // Free numbers a custom shader reads as v.params.
    public final float[] params = new float[4];
    // Foot of the volume; the middle for an explosion, plasma, shockwave or singularity.
    public float x, y, z;
    // Unit direction it grows in. For a singularity it is the axis of the disc.
    public float ax = 0, ay = 1, az = 0;
    // Blocks along the axis. Round kinds ignore it.
    public float length = 1;
    public float radius = 1;
    public float time;
    // 0..1 progress of a one-shot, drives how an explosion grows, cools and breaks up.
    public float life;
    public float seed;
    public int color = 0xFFFF5A14, hot = 0xFFFFE6A0;
    public float fade = 1;
    // Strength of the light the matter gives off.
    public float emission = 1;
    public float turbulence = 1, density = 1, speed = 1;
    // Bending of what is seen through it: heat haze, or gravity for a singularity.
    public float refraction = 1;
    // Light cast on blocks and mobs around: colour, strength and reach in blocks. 0 reach casts none.
    public int lightColor = 0xFFFF8A3C;
    public float lightPower, lightReach;
    // Kind specific switch: 1 gives a jet standing shock diamonds.
    public int variant;

    public KfxVolume(Kind kind) {
        if (kind == Kind.CUSTOM) throw new IllegalArgumentException("a custom volume needs its shader");
        this.kind = kind;
        shader = null;
        shape = kind == Kind.FIRE || kind == Kind.SMOKE || kind == Kind.JET ? Shape.COLUMN : Shape.BALL;
    }

    // A volume filled by somebody else's shader. mymod:kfx/frostfire is the resource
    // assets/mymod/shaders/core/kfx/frostfire.fsh, which includes
    // <koper_lib:kfx_volume.glsl> and defines matter.
    public KfxVolume(Identifier shader, Shape shape) {
        kind = Kind.CUSTOM;
        this.shader = java.util.Objects.requireNonNull(shader);
        this.shape = shape;
    }

    public KfxVolume at(float x, float y, float z) {
        this.x = x; this.y = y; this.z = z;
        return this;
    }

    public KfxVolume axis(float ax, float ay, float az) {
        float l = (float)Math.sqrt(ax * ax + ay * ay + az * az);
        if (l > 1.0e-5f) { this.ax = ax / l; this.ay = ay / l; this.az = az / l; }
        return this;
    }

    public KfxVolume size(float radius, float length) {
        this.radius = radius; this.length = length;
        return this;
    }

    public KfxVolume colors(int color, int hot) {
        this.color = color; this.hot = hot;
        return this;
    }

    public KfxVolume look(float turbulence, float density, float speed, float refraction) {
        this.turbulence = turbulence; this.density = density; this.speed = speed; this.refraction = refraction;
        return this;
    }

    public KfxVolume light(int color, float power, float reach) {
        lightColor = color; lightPower = power; lightReach = reach;
        return this;
    }

    // nothing to march, or numbers that would poison the whole pass
    boolean drawable() {
        return fade > 0.002f && radius > 0.01f && radius < 512 && length < 1024
            && Float.isFinite(x + y + z + ax + ay + az + length + radius + time + life + emission + density
                + turbulence + speed + refraction + lightPower + lightReach
                + params[0] + params[1] + params[2] + params[3]);
    }

    // box around the matter: {minX, minY, minZ, maxX, maxY, maxZ}, relative to the foot
    void bounds(float[] out) {
        float r = radius, side, low, high;
        switch (kind) {
            case FIRE -> { side = 1.55f * r; low = -0.1f; high = 1.15f; }
            case SMOKE -> { side = 1.75f * r; low = -0.1f; high = 1.12f; }
            case JET -> { side = 1.6f * r; low = 0; high = 1.05f; }
            case EXPLOSION -> { side = 2.0f * r; low = high = 0; }
            case CUSTOM -> {
                side = (shape == Shape.BALL ? 1.1f : 1.6f) * r;
                low = shape == Shape.BALL ? 0 : -0.1f;
                high = shape == Shape.BALL ? 0 : 1.15f;
            }
            default -> { side = 1.05f * r; low = high = 0; }
        }
        axisBounds(out, 0, ax, side, low, high);
        axisBounds(out, 1, ay, side, low, high);
        axisBounds(out, 2, az, side, low, high);
        if (kind == Kind.EXPLOSION) { out[1] = -1.1f * r; out[4] = 2.4f * r; }
    }

    private void axisBounds(float[] out, int i, float a, float side, float low, float high) {
        // a capped cylinder is only as wide on an axis as its disc is seen from there
        boolean round = low == high;
        float pad = round ? side : side * (float)Math.sqrt(Math.max(0, 1 - a * a));
        float p = a * length * low, q = a * length * high;
        out[i] = Math.min(p, q) - pad;
        out[i + 3] = Math.max(p, q) + pad;
    }
}

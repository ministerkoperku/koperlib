package com.koper.koper_lib.kfx.deep;

import com.koper.koper_lib.kfx.fx.KfxColors;
import com.koper.koper_lib.kfx.fx.KfxFxFrame;
import com.koper.koper_lib.kfx.fx.KfxFxSpec;
import com.koper.koper_lib.kfx.fx.KfxNoise;
import net.minecraft.resources.Identifier;

// a raymarched body. a null colour takes the one from the graph node
record KfxVolumeLayer(Span span, KfxVolume.Kind kind, Identifier shader, KfxVolume.Shape shape, float radius, float length,
                      float[] offset, KfxPalette color, KfxPalette hot, KfxCurve emission, float turbulence, float density,
                      float speed, float refraction, int variant, float[] params, Integer lightColor, float lightPower,
                      float lightReach, float flicker, KfxCurve grow) implements KfxLayer {

    static KfxVolumeLayer read(KfxJson o, KfxVolume.Kind kind) {
        Identifier shader = null;
        KfxVolume.Shape shape = KfxVolume.Shape.COLUMN;
        if (kind == KfxVolume.Kind.CUSTOM) {
            Identifier id = Identifier.tryParse(o.text("shader", ""));
            if (id == null || id.getPath().isEmpty()) throw KfxJson.bad(o.path + ".shader", "is not a valid id");
            // "mymod:kfx/frost" is assets/mymod/shaders/core/kfx/frost.fsh, like every vanilla core shader
            shader = id.withPrefix("core/");
            shape = o.pick("shape", KfxVolume.Shape.class, shape);
        }
        KfxJson light = o.child("light");
        KfxVolumeLayer out = new KfxVolumeLayer(Span.read(o), kind, shader, shape, o.number("radius", 1, 0.01f, 256), o.number("length", 3, 0, 512),
            o.numbers("offset", 3), o.palette("color", KfxPalette.NODE), o.palette("hot", new KfxPalette(new float[] {0}, new int[] {KfxPalette.HOT})),
            o.curve("emission", 1), o.number("turbulence", 1, 0, 8), o.number("density", 1, 0, 100), o.number("speed", 1, -20, 20),
            o.number("refraction", shader != null ? 0 : 1, 0, 8), Math.round(o.number("variant", 0, 0, 255)), o.numbers("params", 4),
            light == null ? null : light.color("color"), light == null ? 0 : light.number("power", 1, 0, 20),
            light == null ? 0 : light.number("reach", 6, 0, 128), light == null ? 0 : light.number("flicker", 0, 0, 1), o.curve("grow", 1));
        if (light != null) light.finish();
        return out;
    }

    @Override
    public Live create(KfxFxSpec spec, long seed) {
        KfxVolume v = kind == KfxVolume.Kind.CUSTOM ? new KfxVolume(shader, shape) : new KfxVolume(kind);
        KfxPalette main = color.resolve(spec), core = hot.resolve(spec);
        v.seed = KfxNoise.hash01(seed, 11) * 90;
        float[] at = new float[3];
        return new Live() {
            @Override
            public void volumes(KfxFxFrame f, KfxVolumeSink out) {
                float now = f.age / 20;
                if (!span.runs(now)) return;
                float life = span.life(now), size = spec.size(), scale = size * grow.at(life);
                KfxLayer.place(f, offset[0] * size, offset[1] * size, offset[2] * size, at);
                v.at(at[0], at[1], at[2]);
                if (f.length > 0.05f) v.axis(f.dx, f.dy, f.dz); else v.axis(0, 1, 0);
                v.size(radius * scale, length * scale);
                v.time = now - span.from();
                v.life = life;
                v.fade = f.fade * span.fade(now);
                v.colors(main.at(life), core.at(life));
                v.emission = emission.at(life) * spec.intensity();
                v.look(turbulence * (spec.noise() > 0 ? spec.noise() : 1), density, speed * spec.speed(), refraction);
                v.variant = variant;
                System.arraycopy(params, 0, v.params, 0, 4);
                float dim = 1 - flicker * (0.5f + 0.3f * (float)Math.sin(f.age * 0.83f + v.seed) + 0.2f * (float)Math.sin(f.age * 1.91f + v.seed));
                v.light(lightColor == null ? KfxColors.mix(v.color, v.hot, 0.35f) : lightColor == KfxPalette.MAIN ? spec.color() : lightColor == KfxPalette.HOT ? spec.hot() : lightColor,
                    lightPower * spec.glow() * dim * emission.at(life), lightReach * size);
                out.add(v);
            }
        };
    }
}

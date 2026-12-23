package com.koper.koper_lib.kfx.deep;

import com.koper.koper_lib.kfx.fx.KfxFxFrame;
import com.koper.koper_lib.kfx.fx.KfxFxSpec;

// what a hit does to the viewer: shake, flash, a drawn hit frame, split colours, zoom blur. weaker further away
record KfxScreenLayer(Span span, KfxCurve shake, KfxCurve flash, KfxPalette color, KfxCurve impact, KfxCurve aberration,
                      KfxCurve blur, float reach) implements KfxLayer {
    static KfxScreenLayer read(KfxJson o) {
        KfxScreenLayer out = new KfxScreenLayer(Span.read(o), o.curve("shake", 0), o.curve("flash", 0),
            o.palette("color", new KfxPalette(new float[] {0}, new int[] {-1})), o.curve("impact", 0), o.curve("aberration", 0), o.curve("blur", 0),
            o.number("reach", 48, 1, 512));
        if (!out.span.ends()) throw o.bad("needs to: nobody wants a screen that shakes for good");
        return out;
    }

    @Override
    public Live create(KfxFxSpec spec, long seed) {
        KfxPalette tint = color.resolve(spec);
        return new Live() {
            @Override
            public void stage(KfxFxFrame f, KfxStage stage) {
                float now = f.age / 20;
                if (!span.runs(now)) return;
                float dx = f.sx - stage.camX, dy = f.sy - stage.camY, dz = f.sz - stage.camZ;
                float near = 1 - (float)Math.sqrt(dx * dx + dy * dy + dz * dz) / (reach * spec.size()), t = span.life(now), k = Math.clamp(near * 1.6f, 0, 1) * f.fade * span.fade(now);
                if (k <= 0) return;
                stage.shake(shake.at(t) * k);
                stage.flash(tint.at(t), Math.clamp(flash.at(t) * k, 0, 1));
                stage.impact(k > 0.35f ? impact.at(t) : 0);
                stage.aberration(aberration.at(t) * k);
                stage.blur(blur.at(t) * k, f.sx, f.sy, f.sz);
            }
        };
    }
}

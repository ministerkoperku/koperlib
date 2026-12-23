package com.koper.koper_lib.kfx.deep;

import com.koper.koper_lib.kfx.fx.KfxColors;
import com.koper.koper_lib.kfx.fx.KfxFxFrame;
import com.koper.koper_lib.kfx.fx.KfxFxSpec;
import net.minecraft.resources.Identifier;

// one entry of an effect file. create() makes the part that lives and dies with one playing effect
interface KfxLayer {
    Live create(KfxFxSpec spec, long seed);

    interface Live {
        default void update(KfxFxFrame f) {}
        default void volumes(KfxFxFrame f, KfxVolumeSink out) {}
        default void stage(KfxFxFrame f, KfxStage stage) {}
    }

    // When a layer runs, in seconds. A layer without to lasts as long as the effect.
    record Span(float from, float to, float fadeIn, float fadeOut) {
        static Span read(KfxJson o) {
            Span s = new Span(o.number("from", 0, 0, 3600), o.number("to", -1, -1, 3600), o.number("fade_in", 0, 0, 600), o.number("fade_out", 0, 0, 600));
            if (s.to >= 0 && s.to <= s.from) throw o.bad("ends before it starts: to must be over from");
            return s;
        }

        boolean ends() { return to >= 0; }
        boolean runs(float now) { return now >= from && (to < 0 || now < to); }
        float life(float now) { return to < 0 ? 0 : Math.clamp((now - from) / (to - from), 0, 1); }

        float fade(float now) {
            float fade = fadeIn > 0 ? Math.min(1, (now - from) / fadeIn) : 1;
            return to >= 0 && fadeOut > 0 ? Math.clamp(Math.min(fade, (to - now) / fadeOut), 0, 1) : Math.max(0, fade);
        }
    }

    // How a textured layer is painted; the curves run over a particle's or the layer's life.
    record Paint(Identifier texture, int columns, int rows, float fps, KfxPalette color, KfxCurve alpha, KfxCurve brightness,
                 KfxCurve erode, float emission, float lit, boolean soft) {
        static Paint read(KfxJson o, String texture, boolean soft) {
            float[] book = o.numbers("flipbook", 1, 1);
            if (book[0] < 1 || book[1] < 1 || book[0] > 64 || book[1] > 64) throw o.bad("flipbook is [columns, rows], 1 to 64 each");
            return new Paint(o.texture("texture", texture), (int)book[0], (int)book[1], o.number("flipbook_fps", 0, 0, 240),
                o.palette("color", KfxPalette.NODE), o.curve("alpha", 1), o.curve("brightness", 1), o.curve("erode", 0),
                o.number("emission", 1, 0, 1), o.number("lit", 0, 0, 1), o.flag("soft", soft));
        }

        Paint resolve(KfxFxSpec spec) {
            return new Paint(texture, columns, rows, fps, color.resolve(spec), alpha, brightness, erode, emission, lit, soft);
        }

        void begin(KfxStage s, float t) {
            s.texture(texture);
            s.look(emission, brightness.at(t), erode.at(t), soft);
        }

        int argb(KfxStage s, float t, float fade) {
            int c = color.at(t);
            if (lit > 0) {
                int r = Math.round((c >> 16 & 255) * (1 + (s.worldR - 1) * lit)), g = Math.round((c >> 8 & 255) * (1 + (s.worldG - 1) * lit)),
                    b = Math.round((c & 255) * (1 + (s.worldB - 1) * lit));
                c = 0xFF000000 | Math.min(255, r) << 16 | Math.min(255, g) << 8 | Math.min(255, b);
            }
            return KfxColors.withAlpha(c, Math.round(255 * Math.clamp(alpha.at(t) * fade, 0, 1)));
        }

        // Frame of the flipbook: over the life, or at its own pace.
        int frame(float t, float seconds, float roll) {
            int n = columns * rows;
            if (n == 1) return 0;
            return fps > 0 ? Math.floorMod((int)(seconds * fps + roll * n), n) : Math.clamp((int)(t * n), 0, n - 1);
        }
    }

    // An offset in the effect's axes: x and z across the axis, y along it. Without a direction y is up.
    static void place(KfxFxFrame f, float x, float y, float z, float[] out) {
        boolean aimed = f.length > 0.05f;
        if (!aimed) {
            out[0] = f.sx + x; out[1] = f.sy + y; out[2] = f.sz + z;
            return;
        }
        out[0] = f.sx + f.ux * x + f.dx * y + f.vx * z;
        out[1] = f.sy + f.uy * x + f.dy * y + f.vy * z;
        out[2] = f.sz + f.uz * x + f.dz * y + f.vz * z;
    }
}

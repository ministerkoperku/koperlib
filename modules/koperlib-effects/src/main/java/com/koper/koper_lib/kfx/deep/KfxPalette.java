package com.koper.koper_lib.kfx.deep;

import com.koper.koper_lib.kfx.fx.KfxColors;
import com.koper.koper_lib.kfx.fx.KfxFxSpec;

// A colour over time. #MAIN and #HOT stand for the colours of the node that plays the effect.
final class KfxPalette {
    // alpha is always 255 in a written colour, so these can not be one
    static final int MAIN = 1, HOT = 2;
    static final KfxPalette NODE = new KfxPalette(new float[] {0}, new int[] {MAIN});
    private final float[] times;
    private final int[] colors;

    KfxPalette(float[] times, int[] colors) {
        this.times = times;
        this.colors = colors;
    }

    KfxPalette resolve(KfxFxSpec spec) {
        int[] out = colors.clone();
        for (int i = 0; i < out.length; i++) out[i] = out[i] == MAIN ? spec.color() | 0xFF000000 : out[i] == HOT ? spec.hot() | 0xFF000000 : out[i];
        return new KfxPalette(times, out);
    }

    int at(float t) {
        if (t <= times[0]) return colors[0];
        for (int i = 1; i < times.length; i++)
            if (t <= times[i]) return KfxColors.mix(colors[i - 1], colors[i], (t - times[i - 1]) / Math.max(1.0e-6f, times[i] - times[i - 1]));
        return colors[colors.length - 1];
    }
}

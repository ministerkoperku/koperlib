package com.koper.koper_lib.kfx.deep;

// A number over time: keys of time, value and how far a particle's own roll may move it.
final class KfxCurve {
    private final float[] times, values, spread;

    KfxCurve(float[] times, float[] values, float[] spread) {
        this.times = times;
        this.values = values;
        this.spread = spread;
    }

    static KfxCurve of(float value) {
        return new KfxCurve(new float[] {0}, new float[] {value}, new float[] {0});
    }

    // roll: -1..1, fixed per particle
    float at(float t, float roll) {
        int n = times.length;
        if (t <= times[0]) return values[0] + spread[0] * roll;
        for (int i = 1; i < n; i++) {
            if (t > times[i]) continue;
            float k = (t - times[i - 1]) / Math.max(1.0e-6f, times[i] - times[i - 1]);
            return values[i - 1] + (values[i] - values[i - 1]) * k + (spread[i - 1] + (spread[i] - spread[i - 1]) * k) * roll;
        }
        return values[n - 1] + spread[n - 1] * roll;
    }

    float at(float t) { return at(t, 0); }
}

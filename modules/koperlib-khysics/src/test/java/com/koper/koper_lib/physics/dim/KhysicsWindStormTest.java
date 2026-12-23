package com.koper.koper_lib.physics.dim;

import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

// owner 2026-12-17: a storm must not blow one way, it throws a craft about. fair weather still
// veers 40 degrees over 15 minutes, about 16 in the minute measured here
class KhysicsWindStormTest {

    private static KhysDimensions.Wind wind(float stormVeer, float stormUpdraft) {
        return new KhysDimensions.Wind(3f, 60f, 0f, 0.35f, 7f, 40f, 900f, 1.8f, 3.5f, 2.5f, 0.006f, 2.5f,
            Map.of(), stormVeer, 10f, stormUpdraft);
    }

    // degrees clockwise from north, as the wind file counts them
    private static double heading(float[] w) {
        return Math.toDegrees(Math.atan2(w[0], -w[2]));
    }

    private static double[] spread(KhysDimensions.Wind wind, float thunder) {
        double min = Double.MAX_VALUE, max = -Double.MAX_VALUE, up = 0, down = 0;
        float[] pos = {100f, 120f, -40f};
        for (int i = 0; i < 1200; i++) {
            float[] w = KhysicsWind.windAt(wind, KhysDimensions.Air.DEFAULT, 1f, thunder, thunder, pos, i * 0.05);
            double h = heading(w);
            // unwrap around the base heading of 60 so the spread is not cut at +-180
            while (h - 60 > 180) h -= 360;
            while (h - 60 < -180) h += 360;
            min = Math.min(min, h);
            max = Math.max(max, h);
            up = Math.max(up, w[1]);
            down = Math.min(down, w[1]);
        }
        return new double[]{max - min, up, down};
    }

    @Test
    void calmWeatherKeepsOneWay() {
        double[] s = spread(wind(150f, 2.5f), 0f);
        assertTrue(s[0] < 20, "a minute of fair weather turned the wind by " + s[0] + " degrees");
        assertEquals(0.0, s[1], 1e-6);
        assertEquals(0.0, s[2], 1e-6);
    }

    @Test
    void aStormSwingsTheWindAboutAndLiftsAndDrops() {
        double[] s = spread(wind(150f, 2.5f), 1f);
        assertTrue(s[0] > 150, "a minute of storm only turned the wind by " + s[0] + " degrees");
        assertTrue(s[1] > 1.0 && s[2] < -1.0, "storm air did not both rise and sink: up " + s[1] + " down " + s[2]);
    }

    @Test
    void aStormTurnsSmoothly() {
        var w = wind(150f, 2.5f);
        float[] pos = {0f, 100f, 0f};
        double last = heading(KhysicsWind.windAt(w, KhysDimensions.Air.DEFAULT, 1f, 1f, 1f, pos, 0));
        for (int i = 1; i < 3000; i++) {
            // the game sends the wind every four ticks and the engine eases over half a second
            double now = heading(KhysicsWind.windAt(w, KhysDimensions.Air.DEFAULT, 1f, 1f, 1f, pos, i * 0.2));
            double turn = Math.abs(Math.IEEEremainder(now - last, 360));
            assertTrue(turn < 45, "storm wind turned " + turn + " degrees in four ticks at " + i * 0.2 + " s");
            last = now;
        }
    }

    @Test
    void oldFilesWithoutStormKeysStayAsTheyWere() {
        double[] s = spread(wind(0f, 0f), 1f);
        assertTrue(s[0] < 20, "a storm without storm_veer turned the wind by " + s[0] + " degrees");
        assertEquals(0.0, s[1], 1e-6);
    }
}

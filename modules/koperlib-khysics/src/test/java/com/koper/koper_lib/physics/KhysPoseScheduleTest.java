package com.koper.koper_lib.physics;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class KhysPoseScheduleTest {
    private static final float[] IDENTITY = {0, 0, 0, 1};
    private static final long MS = 1_000_000L;

    /**
     * A body going 10 blocks a second, the server ticking evenly except one 115 ms tick followed by
     * two caught-up ticks a couple of ms apart. The sent poses must still step about half a block a
     * tick: no tick standing still, no tick with twice the motion.
     */
    @Test void aSlowTickAndItsCaughtUpTicksStillSendEvenSteps() {
        var schedule = new KhysPoseSchedule();
        long[] starts = new long[40];
        long now = 0;
        for (int i = 0; i < starts.length; i++) {
            starts[i] = now;
            // tick 20 takes 115 ms, 21 runs at once, 22 waits for its due time like the real server
            now += i == 20 ? 115 * MS : i == 21 ? MS : i == 22 ? 34 * MS : 50 * MS;
        }
        float last = Float.NaN;
        for (int i = 0; i < starts.length; i++) {
            long at = starts[i];
            schedule.tick(at);
            // the physics thread moved the body with wall time
            float x = at / 1e9f * 10f;
            float sent = schedule.pulled(1L, at, new float[]{x, 0, 0}, IDENTITY, false)[0];
            if (i > 2) {
                float step = sent - last;
                assertTrue(step > 0.4f && step < 0.6f, "tick " + i + " stepped " + step);
            }
            last = sent;
        }
    }

    @Test void aTeleportIsNotSmeared() {
        var schedule = new KhysPoseSchedule();
        schedule.tick(0);
        schedule.pulled(1L, 0, new float[]{0, 0, 0}, IDENTITY, false);
        schedule.tick(115 * MS);
        float sent = schedule.pulled(1L, 115 * MS, new float[]{500, 0, 0}, IDENTITY, false)[0];
        assertEquals(500f, sent, 1e-4f);
    }

    @Test void anEvenServerSendsTheNewestPose() {
        var schedule = new KhysPoseSchedule();
        for (int i = 0; i < 20; i++) {
            long at = i * 50 * MS;
            schedule.tick(at);
            float sent = schedule.pulled(1L, at, new float[]{i, 0, 0}, IDENTITY, false)[0];
            assertEquals(i, sent, 1e-4f);
        }
    }
}

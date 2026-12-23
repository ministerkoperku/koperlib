package com.koper.koper_lib.kender;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class KenderPlaybackTest {
    private static final float[] IDENTITY = {0, 0, 0, 1};

    private static KenderPlayback.Pose at(long tick, float x) {
        return new KenderPlayback.Pose(tick, new float[]{x, 0, 0}, IDENTITY, false);
    }

    @Test void historyInterpolatesBetweenTheTwoPosesAroundTheClock() {
        var history = new KenderPlayback.History();
        history.add(at(10, 0));
        history.add(at(11, 4));
        var sample = history.sample(10.75);
        assertEquals(3f, sample.pos()[0], 1e-5);
        assertTrue(sample.interpolated());
    }

    @Test void aSkippedStretchIsARestNotACreep() {
        // the server sends nothing for a body that rests; when it moves again the client must not
        // spread that move over the whole silence
        var history = new KenderPlayback.History();
        history.add(at(100, 0));
        history.add(at(141, 4));
        assertEquals(0f, history.sample(120).pos()[0], 1e-6, "still resting at 120");
        assertEquals(0f, history.sample(140).pos()[0], 1e-6, "still resting at 140");
        assertEquals(2f, history.sample(140.5).pos()[0], 1e-5, "moves only in its last tick");
        assertEquals(4f, history.sample(141).pos()[0], 1e-6);
    }

    @Test void aOneTickGapNeedsNoHold() {
        var history = new KenderPlayback.History();
        history.add(at(10, 0));
        history.add(at(11, 2));
        assertEquals(2, history.size());
    }

    @Test void historyHoldsTheNewestPoseInsteadOfGuessingAhead() {
        var history = new KenderPlayback.History();
        history.add(at(10, 0));
        history.add(at(11, 1));
        var sample = history.sample(14);
        assertEquals(1f, sample.pos()[0], 1e-6);
        assertFalse(sample.interpolated());
    }

    @Test void stalePacketsNeverRewindABody() {
        var history = new KenderPlayback.History();
        assertTrue(history.add(at(10, 0)));
        assertTrue(history.add(at(11, 1)));
        assertFalse(history.add(at(9, -5)));
        assertFalse(history.add(at(11, 99)));
        assertEquals(1f, history.sample(11).pos()[0], 1e-6);
    }

    @Test void slerpTakesTheShortWayAndStaysUnitLength() {
        float s = (float) Math.sqrt(0.5);
        float[] quarterYaw = {0, s, 0, s};
        float[] negated = {0, -s, 0, -s}; // same rotation, other hemisphere
        float[] mid = KenderPlayback.slerp(IDENTITY, quarterYaw, 0.5f);
        float[] midNeg = KenderPlayback.slerp(IDENTITY, negated, 0.5f);
        double len = Math.sqrt(mid[0] * mid[0] + mid[1] * mid[1] + mid[2] * mid[2] + mid[3] * mid[3]);
        assertEquals(1.0, len, 1e-5);
        assertEquals(Math.sin(Math.PI / 8), mid[1], 1e-5);
        assertArrayEquals(mid, midNeg, 1e-5f);
    }

    @Test void clockRunsOneTickBehindTheNewestPoseOnceSettled() {
        var clock = new KenderPlayback.Clock(1.0);
        for (long t = 1; t <= 100; t++) {
            clock.arrived(t);
            clock.advance();
        }
        assertEquals(99.0, clock.tick(), 0.05);
    }

    @Test void clockNeverPassesTheNewestPoseAndCallsAPausedServerIdleNotStarved() {
        var clock = new KenderPlayback.Clock(1.0);
        for (long t = 1; t <= 20; t++) { clock.arrived(t); clock.advance(); }
        boolean starvedDuringPause = false;
        for (int i = 0; i < 40; i++) {
            clock.advance();
            assertTrue(clock.tick() <= 20.0);
            if (i > 3) starvedDuringPause |= clock.starved();
        }
        assertEquals(20.0, clock.tick(), 1e-9);
        assertFalse(starvedDuringPause, "a paused server is idle, not a dry buffer");
    }

    @Test void clockEasesBackAfterAPauseInsteadOfJumping() {
        var clock = new KenderPlayback.Clock(1.0);
        for (long t = 1; t <= 20; t++) { clock.arrived(t); clock.advance(); }
        for (int i = 0; i < 10; i++) clock.advance();
        double last = clock.tick();
        for (long t = 21; t <= 60; t++) {
            clock.arrived(t);
            double now = clock.advance();
            assertFalse(clock.snapped());
            assertTrue(now - last >= 0.74 && now - last <= 1.01, "step " + (now - last));
            last = now;
        }
        assertEquals(59.0, clock.tick(), 0.3);
    }

    /**
     * An integrated server with a slow tick now and then: two server ticks land late and three come together.
     * The first one may hold the drawn body for a tick, after that the clock keeps enough slack that
     * the body never stops again, and ten calm seconds later the slack goes back down.
     */
    @Test void clockGrowsSlackAfterADryBufferAndStopsHolding() {
        var clock = new KenderPlayback.Clock(1.0);
        var body = new KenderPlayback.History();
        long server = 0;
        float lastX = Float.NaN;
        int heldLate = 0;
        for (int clientTick = 0; clientTick < 600; clientTick++) {
            // every 12th client tick the server is slow for over 100 ms: two client ticks with nothing, then three at once
            int phase = clientTick % 12;
            int packets = phase == 5 || phase == 6 ? 0 : phase == 7 ? 3 : 1;
            for (int i = 0; i < packets; i++) {
                server++;
                body.add(at(server, server));
                clock.arrived(server);
            }
            double tick = clock.advance();
            var sample = body.sample(tick);
            if (sample == null) continue;
            float step = sample.pos()[0] - lastX;
            if (clientTick > 60 && !(step > 0.5f)) heldLate++;
            lastX = sample.pos()[0];
        }
        assertEquals(0, heldLate, "the body still stopped after the clock had seen the pattern");
        assertTrue(clock.extraDelay() > 0.0, "a jittery server should leave some slack");
        for (int clientTick = 0; clientTick < 2000; clientTick++) {
            server++;
            clock.arrived(server);
            clock.advance();
        }
        assertEquals(0.0, clock.extraDelay(), 1e-9, "a calm server should take the slack back");
        assertEquals(server - 1.0, clock.tick(), 0.3);
    }

    @Test void clockJumpsOnANewTimeline() {
        var clock = new KenderPlayback.Clock(1.0);
        for (long t = 5000; t <= 5010; t++) { clock.arrived(t); clock.advance(); }
        clock.arrived(3);
        clock.advance();
        assertTrue(clock.snapped());
        assertEquals(2.0, clock.tick(), 1e-9);
    }

    /**
     * The owner's car: packets bunch, two land in one client tick, then none. Two bodies of one
     * machine fed the same packets must be drawn at the same tick every single client tick, and
     * the drawn motion must keep going forward without a backstep.
     */
    @Test void bunchedPacketsKeepEveryBodyOnOneTickAndNeverStepBack() {
        var clock = new KenderPlayback.Clock(1.0);
        var chassis = new KenderPlayback.History();
        var wheel = new KenderPlayback.History();
        long server = 0;
        float lastX = Float.NEGATIVE_INFINITY;
        int pattern = 0;
        for (int clientTick = 0; clientTick < 400; clientTick++) {
            int packets = switch (pattern++ % 6) { case 0 -> 2; case 1 -> 0; case 3 -> 2; case 4 -> 0; default -> 1; };
            for (int i = 0; i < packets; i++) {
                server++;
                // the wheel sits two blocks ahead of the chassis, both move one block a tick
                chassis.add(at(server, server));
                wheel.add(at(server, server + 2));
                clock.arrived(server);
            }
            double tick = clock.advance();
            var c = chassis.sample(tick);
            var w = wheel.sample(tick);
            if (c == null) continue;
            assertEquals(2f, w.pos()[0] - c.pos()[0], 1e-4, "joint gap at client tick " + clientTick);
            assertTrue(c.pos()[0] >= lastX - 1e-4, "stepped back at client tick " + clientTick);
            // smooth = about one block per client tick. the old per-body queue drew 0 then 2 here
            if (clientTick > 40) {
                float step = c.pos()[0] - lastX;
                assertTrue(step > 0.6f && step < 1.4f, "uneven step " + step + " at client tick " + clientTick);
            }
            lastX = c.pos()[0];
        }
    }
}

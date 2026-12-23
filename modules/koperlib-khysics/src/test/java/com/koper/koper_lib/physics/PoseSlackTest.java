package com.koper.koper_lib.physics;

import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.Random;
import java.util.TreeSet;

import static org.junit.jupiter.api.Assertions.*;

class PoseSlackTest {

    // the same cells rebuildLogicCells' rotated path and externalLookup pick, as a sorted set
    private static TreeSet<Long> cells(float[][] offsets, float[] pos, float[] rot, PoseSlack slack) {
        float[][] axes = KoperPhys.quaternionAxes(rot);
        var test = KoperPhys.obbCellTest(axes);
        float ex = .5f * (Math.abs(axes[0][0]) + Math.abs(axes[1][0]) + Math.abs(axes[2][0]));
        float ey = .5f * (Math.abs(axes[0][1]) + Math.abs(axes[1][1]) + Math.abs(axes[2][1]));
        float ez = .5f * (Math.abs(axes[0][2]) + Math.abs(axes[1][2]) + Math.abs(axes[2][2]));
        float[] c = new float[3];
        TreeSet<Long> out = new TreeSet<>();
        for (float[] o : offsets) {
            KoperPhys.localToWorld(o[0], o[1], o[2], pos, rot, c);
            if (slack != null) {
                slack.offset(o[0], o[1], o[2]);
                slack.floorOf(c[0] - ex); slack.floorOf(c[1] - ey); slack.floorOf(c[2] - ez);
                slack.floorOf(c[0] + ex); slack.floorOf(c[1] + ey); slack.floorOf(c[2] + ez);
            }
            for (int x = (int)Math.floor(c[0] - ex); x <= (int)Math.floor(c[0] + ex); x++)
                for (int y = (int)Math.floor(c[1] - ey); y <= (int)Math.floor(c[1] + ey); y++)
                    for (int z = (int)Math.floor(c[2] - ez); z <= (int)Math.floor(c[2] + ez); z++) {
                        if (slack != null) slack.decision(test.slack(c, x, y, z));
                        if (test.touches(c, x, y, z)) out.add(((long)x * 4096 + y) * 4096 + z);
                    }
        }
        return out;
    }

    private static float[] quat(Random r, double tilt) {
        double ax = r.nextGaussian(), ay = r.nextGaussian(), az = r.nextGaussian();
        double n = Math.sqrt(ax * ax + ay * ay + az * az), h = tilt / 2;
        return new float[]{(float)(Math.sin(h) * ax / n), (float)(Math.sin(h) * ay / n), (float)(Math.sin(h) * az / n), (float)Math.cos(h)};
    }

    private static float[] nudge(Random r, float[] v, double size) {
        float[] out = v.clone();
        for (int i = 0; i < out.length; i++) out[i] += (float)(r.nextGaussian() * size);
        return out;
    }

    @Test
    void aSkipThatTheMarginsAllowNeverChangesTheCells() {
        Random r = new Random(7);
        int held = 0, tries = 0;
        for (int body = 0; body < 300; body++) {
            float[][] offsets = new float[1 + r.nextInt(12)][];
            for (int i = 0; i < offsets.length; i++)
                offsets[i] = new float[]{r.nextInt(7) - 3 + .25f, r.nextInt(3) - 1 + .25f, r.nextInt(5) - 2 + .25f};
            float[] pos = {(float)(r.nextDouble() * 200 - 100), (float)(60 + r.nextDouble() * 10), (float)(r.nextDouble() * 200 - 100)};
            float[] rot = quat(r, body % 3 == 0 ? 1e-3 : body % 3 == 1 ? 0.05 : 1.0);
            PoseSlack slack = new PoseSlack();
            slack.start(pos, rot);
            TreeSet<Long> before = cells(offsets, pos, rot, slack);
            int mask = KoperPhys.obbCellTest(KoperPhys.quaternionAxes(rot)).axisMask();
            for (int k = 0; k < 40; k++) {
                double size = Math.pow(10, -7 + r.nextInt(5));
                float[] p2 = nudge(r, pos, size), q2 = nudge(r, rot, size);
                tries++;
                if (!slack.holds(p2, q2)) continue;
                if (KoperPhys.obbCellTest(KoperPhys.quaternionAxes(q2)).axisMask() != mask) continue;
                held++;
                assertEquals(before, cells(offsets, p2, q2, null), "body " + body + " nudge " + size);
            }
        }
        assertTrue(held > tries / 10, "the skip should actually happen sometimes: " + held + "/" + tries);
    }

    @Test
    void floorMarginsGuardTheSnappedPath() {
        Random r = new Random(11);
        int held = 0;
        for (int body = 0; body < 500; body++) {
            float[] pos = {(float)(r.nextDouble() * 64), 64.0001f, (float)(r.nextDouble() * 64)};
            float[] rot = quat(r, 1e-4);
            float[] off = {r.nextInt(9) - 4 + .5f, .5f, r.nextInt(9) - 4 + .5f};
            PoseSlack slack = new PoseSlack();
            slack.start(pos, rot);
            float[] c = KoperPhys.localToWorld(off[0], off[1], off[2], pos, rot);
            slack.offset(off[0], off[1], off[2]);
            for (float v : c) slack.floorOf(v);
            for (int k = 0; k < 20; k++) {
                float[] p2 = nudge(r, pos, 1e-6), q2 = nudge(r, rot, 1e-7);
                if (!slack.holds(p2, q2)) continue;
                held++;
                float[] c2 = KoperPhys.localToWorld(off[0], off[1], off[2], p2, q2);
                for (int i = 0; i < 3; i++) assertEquals(Math.floor(c[i]), Math.floor(c2[i]));
            }
        }
        assertTrue(held > 0);
    }

    @Test
    void theBuildPoseItselfAlwaysHoldsAndAKilledSlackNever() {
        PoseSlack slack = new PoseSlack();
        float[] p = {1.5f, 2.5f, 3.5f}, q = {0, 0, 0, 1};
        slack.start(p, q);
        slack.floorOf(1.5f);
        assertTrue(slack.holds(p, q));
        assertFalse(slack.holds(new float[]{2.1f, 2.5f, 3.5f}, q));
        slack.kill();
        assertFalse(slack.holds(p, q));
    }

    @Test
    void orientationBitsSeeAQuarterTurnButNotAHair() {
        // exact zeros tie, a hair breaks the tie: the bits must see that (it can flip an argmax), so the
        // hair is compared against another hair of the same sign, not against identity
        float[] hair = {1e-6f, 2e-6f, 3e-6f, 1};
        float[] hair2 = {2e-6f, 3e-6f, 4e-6f, 1};
        float s = (float)Math.sqrt(.5);
        float[] quarter = {0, s, 0, s};
        float[] id = {0, 0, 0, 1};
        assertArrayEquals(KoperPhys.orientationBits(hair, false), KoperPhys.orientationBits(hair2, false));
        assertFalse(Arrays.equals(KoperPhys.orientationBits(id, false), KoperPhys.orientationBits(quarter, false)));
    }

    // KontraGrid.recordContactSlack leans on this: a cell outside [floor(c-e), floor(c+e)] never touches,
    // and one two past it misses by a whole block
    @Test
    void theBoxRangeNeverCutsATouchingCell() {
        Random r = new Random(3);
        for (int k = 0; k < 2000; k++) {
            float[] rot = quat(r, k % 2 == 0 ? r.nextDouble() * 1e-3 : r.nextDouble() * 3);
            float[] c = {(float)(r.nextDouble() * 40 - 20), (float)(r.nextDouble() * 40), (float)(r.nextDouble() * 40 - 20)};
            float[][] axes = KoperPhys.quaternionAxes(rot);
            var test = KoperPhys.obbCellTest(axes);
            float ex = .5f * (Math.abs(axes[0][0]) + Math.abs(axes[1][0]) + Math.abs(axes[2][0]));
            int lo = (int)Math.floor(c[0] - ex), hi = (int)Math.floor(c[0] + ex);
            int cy = (int)Math.floor(c[1]), cz = (int)Math.floor(c[2]);
            for (int dy = -2; dy <= 2; dy++) for (int dz = -2; dz <= 2; dz++) {
                assertFalse(test.touches(c, lo - 1, cy + dy, cz + dz));
                assertFalse(test.touches(c, hi + 1, cy + dy, cz + dz));
                assertTrue(test.slack(c, lo - 2, cy + dy, cz + dz) >= .5);
                assertTrue(test.slack(c, hi + 2, cy + dy, cz + dz) >= .5);
            }
        }
    }

    @Test
    void slackBelowNeverHidesASmallerSlack() {
        Random r = new Random(5);
        for (int k = 0; k < 5000; k++) {
            float[] rot = quat(r, r.nextDouble() * 3);
            var test = KoperPhys.obbCellTest(KoperPhys.quaternionAxes(rot));
            float[] c = {(float)(r.nextDouble() * 10), (float)(r.nextDouble() * 10), (float)(r.nextDouble() * 10)};
            int x = (int)Math.floor(c[0]) + r.nextInt(5) - 2, y = (int)Math.floor(c[1]) + r.nextInt(5) - 2, z = (int)Math.floor(c[2]) + r.nextInt(5) - 2;
            double below = r.nextDouble() * .5, full = test.slack(c, x, y, z), quick = test.slackBelow(c, x, y, z, below);
            if (full < below) assertEquals(full, quick);
            else assertTrue(quick >= below);
        }
    }
}

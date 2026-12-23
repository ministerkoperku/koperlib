package com.koper.koper_lib.kodel;

import org.joml.Matrix4f;
import org.joml.Vector3f;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class KodelJiggleTest {
    // root at the origin, "tail" hanging from y=0 with a cube reaching x+ (horizontal), "tip" below tail
    private static KodelModel tail() {
        KodelModel model = new KodelModel();
        model.bones.add(bone("root", -1, 0, 0, 0));
        KodelModel.KodelBone tail = bone("tail", 0, 0, 0, 0);
        KodelModel.KodelCube cube = new KodelModel.KodelCube();
        cube.origin[0] = 0;
        cube.size[0] = 8;
        tail.cubes.add(cube);
        model.bones.add(tail);
        model.bones.add(bone("tip", 1, 8, 0, 0));
        return model;
    }

    private static KodelModel.KodelBone bone(String name, int parent, float x, float y, float z) {
        KodelModel.KodelBone b = new KodelModel.KodelBone();
        b.name = name;
        b.parent = parent;
        b.pivot[0] = x;
        b.pivot[1] = y;
        b.pivot[2] = z;
        return b;
    }

    private static float[] restPose(int bones) {
        float[] pose = new float[bones * KodelSampler.MAT4_FLOATS];
        for (int i = 0; i < bones; i++) new Matrix4f().get(pose, i * KodelSampler.MAT4_FLOATS);
        return pose;
    }

    private static Vector3f tipOf(float[] pose) {
        return new Matrix4f().set(pose, 2 * KodelSampler.MAT4_FLOATS).transformPosition(new Vector3f(8, 0, 0));
    }

    @Test
    void restingWithoutGravityStaysOnTheAnimatedPose() {
        var model = tail();
        var rig = new KodelJiggle.Rig(model, List.of(new KodelJiggle.Spring("tail", 150, 8, 0, 70)));
        Matrix4f toWorld = new Matrix4f().scale(1f / 16f);
        float[] pose = null;
        for (int frame = 0; frame < 60; frame++) {
            pose = restPose(3);
            rig.apply(pose, toWorld, frame / 60.0);
        }
        assertArrayEquals(restPose(3), pose, 1e-4f);
    }

    @Test
    void gravityDroopsAHorizontalBoneAndItsChild() {
        var model = tail();
        var rig = new KodelJiggle.Rig(model, List.of(new KodelJiggle.Spring("tail", 40, 6, 1, 70)));
        Matrix4f toWorld = new Matrix4f().scale(1f / 16f);
        float[] pose = null;
        for (int frame = 0; frame < 240; frame++) {
            pose = restPose(3);
            rig.apply(pose, toWorld, frame / 60.0);
        }
        Vector3f tip = tipOf(pose);
        assertTrue(tip.y < -0.5f, "tail tip should hang below its rest height, got " + tip);
        // the bone turns, it does not stretch
        assertEquals(8f, tip.length(), 1e-3f);
    }

    @Test
    void movingTheModelLeavesTheTailBehind() {
        var model = tail();
        var rig = new KodelJiggle.Rig(model, List.of(new KodelJiggle.Spring("tail", 150, 4, 0, 70)));
        float[] pose = null;
        for (int frame = 0; frame < 10; frame++) {
            pose = restPose(3);
            // dash along +z at 6 blocks per second
            rig.apply(pose, new Matrix4f().translation(0, 0, frame * 0.1f).scale(1f / 16f), frame / 60.0);
        }
        assertTrue(tipOf(pose).z < -0.5f, "tail should trail the motion, got " + tipOf(pose));
    }

    @Test
    void sameTimeTwiceReusesTheStepAndUnknownBonesAreIgnored() {
        var model = tail();
        var rig = new KodelJiggle.Rig(model, List.of(
            new KodelJiggle.Spring("tail", 40, 6, 1, 70), KodelJiggle.Spring.of("missing")));
        Matrix4f toWorld = new Matrix4f().scale(1f / 16f);
        for (int frame = 0; frame < 30; frame++) rig.apply(restPose(3), toWorld, frame / 60.0);
        float[] a = restPose(3), b = restPose(3);
        rig.apply(a, toWorld, 0.5);
        rig.apply(b, toWorld, 0.5);
        assertArrayEquals(a, b, 1e-6f);
    }

    @Test
    void aSwingNeverPassesItsLimit() {
        var model = tail();
        var rig = new KodelJiggle.Rig(model, List.of(new KodelJiggle.Spring("tail", 5, 0.5f, 3, 20)));
        Matrix4f toWorld = new Matrix4f().scale(1f / 16f);
        for (int frame = 0; frame < 300; frame++) {
            float[] pose = restPose(3);
            rig.apply(pose, toWorld, frame / 60.0);
            Vector3f tip = tipOf(pose);
            float angle = (float) Math.toDegrees(new Vector3f(1, 0, 0).angle(tip));
            assertTrue(angle <= 20.5f, "swing " + angle + " passed the 20 degree limit");
        }
    }

    // a drooping tail, then one odd frame: the tip must stay near where it hung, not jump to rest
    private static void assertNoSnap(double oddTime) {
        var model = tail();
        var rig = new KodelJiggle.Rig(model, List.of(new KodelJiggle.Spring("tail", 40, 6, 1, 70)));
        Matrix4f toWorld = new Matrix4f().scale(1f / 16f);
        float[] pose = null;
        for (int frame = 0; frame < 240; frame++) {
            pose = restPose(3);
            rig.apply(pose, toWorld, frame / 60.0);
        }
        Vector3f hung = tipOf(pose);
        pose = restPose(3);
        rig.apply(pose, toWorld, oddTime);
        assertTrue(tipOf(pose).distance(hung) < 0.5f, "tip snapped from " + hung + " to " + tipOf(pose));
    }

    @Test
    void aLagSpikeSwingsOnInsteadOfSnappingToRest() {
        assertNoSnap(239 / 60.0 + 0.6);
    }

    @Test
    void aClockRunningBackDoesNotSnapToRest() {
        assertNoSnap(239 / 60.0 - 0.02);
    }

    @Test
    void strengthScalesTheSwing() {
        var model = tail();
        var rig = new KodelJiggle.Rig(model, List.of(new KodelJiggle.Spring("tail", 40, 6, 1, 70)));
        Matrix4f toWorld = new Matrix4f().scale(1f / 16f);
        float[] full = null;
        for (int frame = 0; frame < 240; frame++) {
            full = restPose(3);
            rig.apply(full, toWorld, frame / 60.0);
        }
        rig.strength(0);
        float[] none = restPose(3);
        rig.apply(none, toWorld, 240 / 60.0);
        assertArrayEquals(restPose(3), none, 1e-4f);
        rig.strength(0.5f);
        float[] half = restPose(3);
        rig.apply(half, toWorld, 241 / 60.0);
        float droop = new Vector3f(1, 0, 0).angle(tipOf(full)), halfDroop = new Vector3f(1, 0, 0).angle(tipOf(half));
        assertEquals(droop / 2, halfDroop, droop * 0.1f);
    }

    // the kavatar fox tail: three short bones straight back along +z, 2px from pivot to cube middle
    private static KodelModel foxTail() {
        KodelModel model = new KodelModel();
        for (int i = 0; i < 3; i++) {
            KodelModel.KodelBone b = bone("t" + i, i - 1, 0, -10, 2 + 4 * i);
            KodelModel.KodelCube cube = new KodelModel.KodelCube();
            cube.origin[0] = -1.5f;
            cube.origin[1] = -11.5f;
            cube.origin[2] = 2 + 4 * i;
            cube.size[0] = 3;
            cube.size[1] = 3;
            cube.size[2] = 4;
            b.cubes.add(cube);
            model.bones.add(b);
        }
        return model;
    }

    private static Vector3f foxTip(float[] pose) {
        return new Matrix4f().set(pose, 2 * KodelSampler.MAT4_FLOATS).transformPosition(new Vector3f(0, -10, 14));
    }

    @Test
    void walkingSteadilyOnAPhoneDoesNotFlingTheTail() {
        var model = foxTail();
        var rig = new KodelJiggle.Rig(model, List.of(
            new KodelJiggle.Spring("t0", 120, 6, 0.5f, 50),
            new KodelJiggle.Spring("t1", 90, 5, 0.5f, 60),
            new KodelJiggle.Spring("t2", 70, 4, 0.5f, 70)));
        var random = new java.util.Random(7);
        double time = 0, z = 0;
        Vector3f previous = null, settled = null;
        float worstJump = 0, worstDrift = 0;
        for (int frame = 0; frame < 900; frame++) {
            // 20-45 fps with a hitch now and then
            double dt = 0.022 + random.nextDouble() * 0.023 + (random.nextInt(40) == 0 ? 0.25 : 0);
            time += dt;
            z -= 4.3 * dt;
            float[] pose = restPose(3);
            rig.apply(pose, new Matrix4f().translation(0, 0, (float) z).scale(1f / 16f), time);
            Vector3f tip = foxTip(pose);
            if (frame == 300) settled = new Vector3f(tip);
            if (frame > 300) {
                worstDrift = Math.max(worstDrift, tip.distance(settled));
                worstJump = Math.max(worstJump, tip.distance(previous));
            }
            previous = tip;
        }
        // a few pixels of wobble from the hitches is fine, flapping around is not
        assertTrue(worstJump < 1.5f, "tail tip jumped " + worstJump + " px in one frame");
        assertTrue(worstDrift < 3f, "tail tip wandered " + worstDrift + " px while walking steadily");
    }

    // a 4px jelly cube sitting on its pivot, like a pudding on a head
    private static KodelModel pudding() {
        KodelModel model = new KodelModel();
        KodelModel.KodelBone b = bone("jelly", -1, 0, 0, 0);
        KodelModel.KodelCube cube = new KodelModel.KodelCube();
        cube.origin[0] = -2;
        cube.origin[2] = -2;
        cube.size[0] = 4;
        cube.size[1] = 4;
        cube.size[2] = 4;
        b.cubes.add(cube);
        model.bones.add(b);
        return model;
    }

    private static Matrix4f bone0(float[] pose) {
        return new Matrix4f().set(pose, 0);
    }

    @Test
    void jellyAtRestKeepsItsShapeAndVolume() {
        var rig = new KodelJiggle.Rig(pudding(), List.of(new KodelJiggle.Spring("jelly", 70, 3, 0, 40, KodelJiggle.Mode.JELLY)));
        float[] pose = null;
        for (int frame = 0; frame < 120; frame++) {
            pose = restPose(1);
            rig.apply(pose, new Matrix4f().scale(1f / 16f), frame / 60.0);
        }
        assertArrayEquals(restPose(1), pose, 1e-4f);
    }

    @Test
    void jellyLeansBackWhenItStartsMovingAndKeepsItsVolume() {
        var rig = new KodelJiggle.Rig(pudding(), List.of(KodelJiggle.Spring.jelly("jelly")));
        float[] pose = null;
        float lean = 0;
        for (int frame = 0; frame < 20; frame++) {
            pose = restPose(1);
            rig.apply(pose, new Matrix4f().translation(0, 0, frame * 0.08f).scale(1f / 16f), frame / 60.0);
            // the top of the pudding, pixel (0,4,0), trails toward -z while the base stays put
            lean = Math.min(lean, bone0(pose).transformPosition(new Vector3f(0, 4, 0)).z);
            assertEquals(1f, bone0(pose).determinant3x3(), 1e-3f, "jelly changed volume");
            assertEquals(0f, bone0(pose).transformPosition(new Vector3f()).length(), 1e-4f, "pivot moved");
        }
        assertTrue(lean < -0.3f, "jelly top should lag behind the motion, got " + lean);
    }

    @Test
    void jellySquashesWhenItLands() {
        var rig = new KodelJiggle.Rig(pudding(), List.of(KodelJiggle.Spring.jelly("jelly")));
        float y = 3, vy = 0, height = Float.MAX_VALUE;
        double time = 0;
        for (int frame = 0; frame < 90; frame++) {
            time += 1 / 60.0;
            vy -= 28 / 60f;
            y = Math.max(0, y + vy / 60f);
            if (y == 0) vy = 0;
            float[] pose = restPose(1);
            rig.apply(pose, new Matrix4f().translation(0, y, 0).scale(1f / 16f), time);
            if (y == 0) height = Math.min(height, bone0(pose).transformPosition(new Vector3f(0, 4, 0)).y);
        }
        assertTrue(height < 3.6f, "jelly should squash on landing, top stayed at " + height);
    }
}

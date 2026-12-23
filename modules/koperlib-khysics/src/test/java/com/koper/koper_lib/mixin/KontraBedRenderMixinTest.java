package com.koper.koper_lib.mixin;

import com.koper.koper_lib.kender.KontraPlayerVisualState;
import com.mojang.blaze3d.vertex.PoseStack;
import net.minecraft.client.renderer.entity.state.AvatarRenderState;
import net.minecraft.world.entity.Pose;
import org.joml.Quaternionf;
import org.joml.Vector3f;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Method;

import static org.junit.jupiter.api.Assertions.*;

class KontraBedRenderMixinTest {
    @Test void yawTurnsTheSleeperAndTheVanillaEyeOffsetTogether() throws Exception {
        var q = new Quaternionf().rotationY((float) Math.PI / 2);
        PoseStack stack = render(q, true);
        stack.translate(0, 0, -0.3f);
        assertVector(new Vector3f(-0.3f, 0, 0), stack.last().pose().transformPosition(new Vector3f()));
        assertVector(new Vector3f(1, 0, 0), stack.last().pose().transformDirection(new Vector3f(0, 0, 1)));
    }

    @Test void tiltedBedKeepsTheSleeperInItsWholeBodyFrame() throws Exception {
        var q = new Quaternionf().rotationXYZ(0.4f, 0.7f, -0.3f);
        PoseStack stack = render(q, true);
        for (Vector3f axis : new Vector3f[]{new Vector3f(1, 0, 0), new Vector3f(0, 1, 0), new Vector3f(0, 0, 1)})
            assertVector(q.transform(new Vector3f(axis)), stack.last().pose().transformDirection(new Vector3f(axis)));
    }

    @Test void awakePlayerIgnoresAStaleSleepingRotation() throws Exception {
        PoseStack stack = render(new Quaternionf().rotationY(1), false);
        assertVector(new Vector3f(0, 0, 1), stack.last().pose().transformDirection(new Vector3f(0, 0, 1)));
    }

    @Test void ordinaryBedWithoutBodyRotationKeepsVanillaPose() throws Exception {
        PoseStack stack = render(null, true);
        assertVector(new Vector3f(0, 0, 1), stack.last().pose().transformDirection(new Vector3f(0, 0, 1)));
    }

    private static PoseStack render(Quaternionf q, boolean sleeping) throws Exception {
        var state = new State();
        state.pose = sleeping ? Pose.SLEEPING : Pose.STANDING;
        state.rot = q == null ? null : new float[]{q.x, q.y, q.z, q.w};
        PoseStack stack = new PoseStack();
        stack.pushPose();
        // Invoke the actual injection body; the client run checks that Minecraft applies the mixin.
        Class<?> type = Class.forName("com.koper.koper_lib.mixin.KontraBedRenderMixin");
        Object mixin = type.getDeclaredConstructor().newInstance();
        Method hook = type.getDeclaredMethod("koperlib$rotateSleeper",
            net.minecraft.client.renderer.entity.state.LivingEntityRenderState.class, PoseStack.class,
            net.minecraft.client.renderer.SubmitNodeCollector.class,
            net.minecraft.client.renderer.state.level.CameraRenderState.class,
            org.spongepowered.asm.mixin.injection.callback.CallbackInfo.class);
        hook.setAccessible(true);
        hook.invoke(mixin, state, stack, null, null, null);
        return stack;
    }

    private static void assertVector(Vector3f expected, Vector3f actual) {
        assertTrue(expected.distance(actual) < 1e-5, "expected " + expected + " but got " + actual);
    }

    private static class State extends AvatarRenderState implements KontraPlayerVisualState {
        float[] rot;
        public void koperlib$setKontraRot(float[] value) { rot = value; }
        public float[] koperlib$getKontraRot() { return rot; }
        public void koperlib$setKontraOffset(float[] value) {}
        public float[] koperlib$getKontraOffset() { return null; }
    }
}

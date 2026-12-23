package com.koper.koper_lib.kodel.bedrock;

import com.google.gson.JsonParser;
import org.junit.jupiter.api.Test;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;

import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class BrRenderFrameTest {
    @Test
    void entitySubmissionsNeverAdvanceTheRenderClock() throws Exception {
        assertEquals(0, frameCalls("BrRysujMixin"),
            "an empty scene freezes first-person animation if entities own the frame clock");
    }

    @Test
    void gameExtractionOwnsTheFrameClockEvenInAnEmptyScene() throws Exception {
        var resource = getClass().getResourceAsStream("/koperlib_kodel.mixins.json");
        assertNotNull(resource);
        try (var reader = new InputStreamReader(resource, StandardCharsets.UTF_8)) {
            var config = JsonParser.parseReader(reader).getAsJsonObject();
            assertTrue(config.getAsJsonArray("client").asList().stream()
                .anyMatch(x -> x.getAsString().equals("BrFrameMixin")), "frame hook must be registered");
        }
        assertEquals(1, frameCalls("BrFrameMixin"));
        var type = Class.forName("com.koper.koper_lib.kodel.mixin.BrFrameMixin");
        var hook = type.getDeclaredMethod("koperlib$bedrockFrame", net.minecraft.client.DeltaTracker.class,
            boolean.class, org.spongepowered.asm.mixin.injection.callback.CallbackInfo.class);
        hook.setAccessible(true);
        Object instance = type.getDeclaredConstructor().newInstance();
        var field = BrAktorzy.class.getDeclaredField("frame");
        field.setAccessible(true);
        long before = field.getLong(null);
        for (int f = 0; f < 3; f++) hook.invoke(instance, null, true, null);
        assertEquals(before + 3, field.getLong(null), "camera-only frames still invalidate the hand pose");
    }

    private int frameCalls(String mixin) throws Exception {
        var input = getClass().getResourceAsStream("/com/koper/koper_lib/kodel/mixin/" + mixin + ".class");
        assertNotNull(input, mixin);
        var calls = new AtomicInteger();
        try (input) {
            new ClassReader(input).accept(new ClassVisitor(Opcodes.ASM9) {
                @Override public MethodVisitor visitMethod(int access, String name, String descriptor, String signature, String[] exceptions) {
                    return new MethodVisitor(Opcodes.ASM9) {
                        @Override public void visitMethodInsn(int opcode, String owner, String name, String descriptor, boolean itf) {
                            if (owner.equals("com/koper/koper_lib/kodel/bedrock/BrAktorzy") && name.equals("frame")) calls.incrementAndGet();
                        }
                    };
                }
            }, 0);
        }
        return calls.get();
    }
}

package com.koper.koper_lib.kodel;

import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexConsumer;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

class KodelSceneGeometryTest {
    @Test
    void emittedVerticesCarryTheCapturedCameraPoseLightAndTint() {
        var pose = new PoseStack();
        pose.translate(0.25, 2, 3);
        pose.rotate(new org.joml.Quaternionf().rotationY((float) (Math.PI / 2)));
        List<Object[]> vertices = new ArrayList<>();
        var consumer = (VertexConsumer) Proxy.newProxyInstance(getClass().getClassLoader(),
            new Class<?>[]{VertexConsumer.class}, (proxy, method, args) -> {
                if (method.getName().equals("addVertex") && args.length == 11) vertices.add(args.clone());
                return method.getReturnType() == VertexConsumer.class ? proxy : null;
            });
        KodelBlockRenderer.renderStatic(new float[]{1, 0, 0, 0.2f, 0.3f, 1, 0, 0},
            pose.last(), consumer, 0x00400020, 0, 0xff123456);
        assertEquals(1, vertices.size());
        Object[] vertex = vertices.getFirst();
        assertEquals(0.25f, (float) vertex[0], 0.00001f);
        assertEquals(2f, (float) vertex[1], 0.00001f);
        assertEquals(2f, (float) vertex[2], 0.00001f);
        assertEquals(0xff123456, vertex[3]);
        assertEquals(0x00400020, vertex[7]);
        assertEquals(-1f, (float) vertex[10], 0.00001f);
    }
}

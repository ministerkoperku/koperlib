package com.koper.koper_lib.kodel.bedrock;

import com.google.gson.JsonParser;
import com.mojang.blaze3d.vertex.PoseStack;
import net.minecraft.client.model.geom.builders.CubeDeformation;
import net.minecraft.client.model.geom.builders.LayerDefinition;
import net.minecraft.client.model.player.PlayerModel;
import net.minecraft.client.renderer.SubmitNodeCollector;
import net.minecraft.resources.Identifier;
import org.joml.Matrix4f;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Proxy;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;

import static org.junit.jupiter.api.Assertions.*;

class BrFirstPersonPlacementTest {
    @Test
    void cameraAnglesDoNotRotateAnAlreadyFirstPersonPose() {
        var pack = new BrPaczki.Paczka(Path.of("."), "test");
        var index = new BrPaczki.Indeks();
        BrTyp type = BrTyp.zbuduj(index, pack, "minecraft:player", JsonParser.parseString("""
            {"geometry":{"default":"geometry.humanoid.custom"},"textures":{"default":"textures/test"}}
            """).getAsJsonObject());
        assertNotNull(type);
        try {
            var model = new PlayerModel(LayerDefinition.create(PlayerModel.createMesh(CubeDeformation.NONE, false), 64, 64).bakeRoot(), false);
            var k = new BrKlatka(type.geos.getFirst().bones.length);
            k.geo = type.geos.getFirst();
            Arrays.fill(k.vis, (byte) 1);
            for (int b = 0; b < k.bones; b++) new Matrix4f().get(k.mats, b * 16);
            var poses = new ArrayList<Matrix4f>();
            var collector = (SubmitNodeCollector) Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[]{SubmitNodeCollector.class},
                (proxy, method, args) -> {
                    if (method.getName().equals("submitModelPart")) poses.add(new Matrix4f(((PoseStack) args[1]).last().pose()));
                    return null;
                });
            for (float[] angles : new float[][] {{0, 0}, {70, 80}, {-45, -120}})
                BrAktorzy.pierwszaOsoba(k, null, model, Identifier.fromNamespaceAndPath("test", "skin"), true,
                    1.62f, angles[0], angles[1], true, new PoseStack(), collector, 0);
            assertEquals(3, poses.size());
            assertTrue(poses.get(0).equals(poses.get(1), 0.00001f), "looking down must not rotate the viewmodel around the player's feet");
            assertTrue(poses.get(0).equals(poses.get(2), 0.00001f));
        } finally {
            type.zwolnij();
        }
    }
}

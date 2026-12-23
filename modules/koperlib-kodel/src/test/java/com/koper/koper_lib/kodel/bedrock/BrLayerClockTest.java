package com.koper.koper_lib.kodel.bedrock;

import com.google.gson.JsonParser;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

class BrLayerClockTest {
    @Test
    void controllersSharingGeometrySampleOnePose() throws Exception {
        verifyFrame(false);
    }

    @Test
    void firstPersonFrameIncludesTextureScaleAndLayers() throws Exception {
        verifyFrame(true);
    }

    private void verifyFrame(boolean firstPerson) throws Exception {
        Assumptions.assumeTrue(BrNatywka.ready(), "Kodel native library is required");
        var pack = new BrPaczki.Paczka(Path.of("."), "test");
        pack.geometries.put("geometry.test", JsonParser.parseString("""
            {"description":{"identifier":"geometry.test","texture_width":16,"texture_height":16},
             "bones":[{"name":"sleeve","pivot":[0,0,0]}]}
            """).getAsJsonObject());
        pack.animations.put("animation.test", JsonParser.parseString("""
            {"loop":true,"animation_length":10,"bones":{"sleeve":{"position":["v.frames","q.anim_time",0]}}}
            """).getAsJsonObject());
        for (String name : new String[] {"base", "sleeve1", "sleeve2"}) {
            pack.renders.put("controller.render." + name, JsonParser.parseString("""
                {"geometry":"Geometry.%s","textures":["Texture.default"],"materials":[{"*":"Material.default"}]}
                """.formatted(name.equals("base") ? "default" : "sleeve")).getAsJsonObject());
        }
        var index = new BrPaczki.Indeks();
        index.packs.add(pack);
        var description = JsonParser.parseString("""
            {"geometry":{"default":"geometry.humanoid.custom","sleeve":"geometry.test"},
             "textures":{"default":"textures/test"},"materials":{"default":"entity_alphatest"},
             "animations":{"test":"animation.test"},
             "scripts":{"scale":"2","pre_animation":["v.frames = (v.frames ?? 0) + 1;"],"animate":["test"]},
             "render_controllers":["controller.render.base","controller.render.sleeve1","controller.render.sleeve2"]}
            """).getAsJsonObject();
        BrTyp type = BrTyp.zbuduj(index, pack, "minecraft:player", description);
        assertNotNull(type);
        Class<?> instanceClass = Class.forName(BrAktorzy.class.getName() + "$Inst");
        var constructor = instanceClass.getDeclaredConstructor(BrTyp.class);
        constructor.setAccessible(true);
        Object instance = constructor.newInstance(type);
        var handlesField = instanceClass.getDeclaredField("handles");
        handlesField.setAccessible(true);
        long[] handles = (long[]) handlesField.get(instance);
        try {
            for (int g = 0; g < handles.length; g++) handles[g] = BrNatywka.spawn(type.geos.get(g).def, 7);
            BrKlatka frame;
            if (firstPerson) {
                var prepare = BrAktorzy.class.getDeclaredMethod("firstPersonFrame", instanceClass, float.class);
                prepare.setAccessible(true);
                frame = (BrKlatka) prepare.invoke(null, instance, 0.05f);
                assertEquals(type.textures.getFirst(), frame.texture);
                assertEquals(2f, frame.sx);
                assertEquals(2f, frame.sy);
                assertEquals(2f, frame.sz);
                assertNotNull(frame.surowe);
            } else {
                var tick = BrAktorzy.class.getDeclaredMethod("tick", instanceClass, int.class, float.class);
                tick.setAccessible(true);
                frame = (BrKlatka) tick.invoke(null, instance, 0, 0.05f);
                frame.geo = type.geos.getFirst();
                frame.texture = type.textures.getFirst();
                frame.surowe = frame.mats.clone();
                var layers = BrAktorzy.class.getDeclaredMethod("warstwy", instanceClass, BrKlatka.class, float.class);
                layers.setAccessible(true);
                layers.invoke(null, instance, frame, 0.05f);
            }
            assertEquals(2, frame.warstwy.size());
            assertArrayEquals(frame.warstwy.get(0).mats(), frame.warstwy.get(1).mats(), 0.00001f,
                "two controllers drawing one geometry must see the same animation time and variables");
            assertEquals(-1f, frame.warstwy.getFirst().mats()[12], 0.00001f, "one pre_animation evaluation");
            var framesField = instanceClass.getDeclaredField("frames");
            framesField.setAccessible(true);
            BrKlatka secondary = ((BrKlatka[]) framesField.get(instance))[1];
            assertEquals(0.05f, secondary.local[4], 0.00001f, "one animation delta per layer geometry");
            assertEquals(1f, secondary.mats[12], 0.00001f, "raw native matrices stay in Bedrock space");
        } finally {
            for (long handle : handles) BrNatywka.free(handle);
            type.zwolnij();
        }
    }
}

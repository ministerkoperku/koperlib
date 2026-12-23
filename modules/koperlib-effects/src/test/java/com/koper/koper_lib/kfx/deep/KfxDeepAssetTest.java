package com.koper.koper_lib.kfx.deep;

import com.google.gson.JsonParser;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

class KfxDeepAssetTest {
    private static KfxDeepAsset parse(String layer) {
        return KfxDeepAsset.parse(JsonParser.parseString("{\"layers\":[" + layer + "]}").getAsJsonObject());
    }

    private static void rejects(String layer, String path) {
        var error = assertThrows(IllegalArgumentException.class, () -> parse(layer));
        assertTrue(error.getMessage().startsWith(path), error.getMessage());
    }

    @Test
    void readsBuiltInAndCustomLayers() {
        parse("{\"kind\":\"fire\",\"radius\":2,\"color\":\"#FF8800\",\"light\":{\"power\":2}}");
        parse("{\"shader\":\"mymod:kfx/frost\",\"shape\":\"ball\",\"params\":[1,2,3,4],\"from\":5,\"to\":40,\"grow\":[[0,0],[1,1]]}");
    }

    @Test
    void readsEverySpriteLayer() {
        parse("{\"kind\":\"particles\",\"rate\":20,\"life\":[0.2,1],\"size\":[[0,1,0.2],[1,0]],\"color\":[[0,\"hot\"],[1,\"#FF0000\"]]}");
        parse("{\"kind\":\"beam\",\"strands\":4,\"jitter\":0.3,\"direction\":\"ball\"}");
        parse("{\"kind\":\"trail\",\"orbit\":2,\"texture\":\"mymod:rune\"}");
        parse("{\"kind\":\"mesh\",\"form\":\"slash\",\"repeat\":5,\"life\":0.2}");
        parse("{\"kind\":\"screen\",\"to\":0.5,\"shake\":[[0,2],[1,0]]}");
        rejects("{\"kind\":\"particles\"}", "$.layers[0]");
        rejects("{\"kind\":\"screen\",\"shake\":1}", "$.layers[0]");
        rejects("{\"kind\":\"beam\",\"form\":\"ring\"}", "$.layers[0].form");
        rejects("{\"kind\":\"particles\",\"rate\":1,\"size\":[[0.5,1],[0.2,1]]}", "$.layers[0].size[1]");
        rejects("{\"kind\":\"fire\",\"from\":2,\"to\":1}", "$.layers[0]");
    }

    @Test
    void curvesHoldTheirEndsAndMixBetween() {
        KfxCurve c = new KfxCurve(new float[] {0.2f, 0.6f}, new float[] {1, 3}, new float[] {0, 1});
        assertEquals(1, c.at(0), 1e-5);
        assertEquals(2, c.at(0.4f), 1e-5);
        assertEquals(2.5, c.at(0.4f, 1), 1e-5);
        assertEquals(2, c.at(1, -1), 1e-5);
    }

    @Test
    void mistakesNameTheirPlace() {
        rejects("{\"kind\":\"fire\",\"radus\":2}", "$.layers[0].radus");
        rejects("{\"kind\":\"lava\"}", "$.layers[0].kind");
        rejects("{\"kind\":\"custom\"}", "$.layers[0].kind");
        rejects("{\"radius\":1}", "$.layers[0]");
        rejects("{\"kind\":\"fire\",\"shader\":\"a:b\"}", "$.layers[0]");
        rejects("{\"kind\":\"fire\",\"radius\":0}", "$.layers[0].radius");
        rejects("{\"kind\":\"fire\",\"color\":\"red\"}", "$.layers[0].color");
        rejects("{\"kind\":\"fire\",\"offset\":[0,1]}", "$.layers[0].offset");
        rejects("{\"kind\":\"fire\",\"light\":{\"powr\":1}}", "$.layers[0].light.powr");
        assertThrows(IllegalArgumentException.class, () -> KfxDeepAsset.parse(JsonParser.parseString("{\"layers\":[]}").getAsJsonObject()));
    }

    @Test
    void everyShippedEffectLoads() throws Exception {
        try (var files = Files.list(Path.of("../koperlib-koperstuff/src/main/resources/assets/koperstuff/kfx_effects"))) {
            var all = files.toList();
            assertFalse(all.isEmpty());
            for (Path file : all)
                assertDoesNotThrow(() -> KfxDeepAsset.parse(JsonParser.parseString(Files.readString(file)).getAsJsonObject()), file.toString());
        }
    }

    // the Java side writes the block by hand, a field added on one side only shifts every volume after the first
    @Test
    void shaderBlockHasTheSizeJavaWrites() throws Exception {
        String glsl = Files.readString(Path.of("src/main/resources/assets/koper_lib/shaders/include/kfx_deep.glsl"));
        String struct = glsl.substring(glsl.indexOf("struct KfxVolume"), glsl.indexOf("};", glsl.indexOf("struct KfxVolume")));
        assertEquals(KfxDeepRenderer.VOLUME_BYTES, struct.lines().filter(l -> l.trim().startsWith("vec4 ")).count() * 16);
    }

    @Test
    void boundsHoldTheWholeColumnAndBall() {
        float[] box = new float[6];
        KfxVolume fire = new KfxVolume(KfxVolume.Kind.FIRE);
        fire.at(0, 0, 0).axis(0, 1, 0).size(1, 4);
        fire.bounds(box);
        assertTrue(box[1] <= 0 && box[4] >= 4 && box[0] <= -1 && box[3] >= 1);
        KfxVolume ball = new KfxVolume(net.minecraft.resources.Identifier.parse("a:core/b"), KfxVolume.Shape.BALL);
        ball.at(5, 0, 0).axis(0, 1, 0).size(2, 0);
        ball.bounds(box);
        // relative to the volume's position
        assertTrue(box[0] <= -2 && box[3] >= 2 && box[1] <= -2 && box[4] >= 2);
    }
}

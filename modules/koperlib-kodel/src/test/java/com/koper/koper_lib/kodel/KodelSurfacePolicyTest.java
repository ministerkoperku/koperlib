package com.koper.koper_lib.kodel;

import com.google.gson.JsonParser;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class KodelSurfacePolicyTest {
    @Test void robotPolicyKeepsAnExplicitMetalRoughnessAndLegacyClasses() {
        var robot=KodelBlockBook.parseSurface(JsonParser.parseString("{\"surface\":\"metal_blue_glass\",\"roughness\":0.23}").getAsJsonObject());
        assertArrayEquals(new float[]{10,.23f},robot);
        assertArrayEquals(new float[]{2,.35f},KodelBlockBook.parseSurface(JsonParser.parseString("{\"surface\":\"metal\"}").getAsJsonObject()));
        assertArrayEquals(new float[]{5,.1f},KodelBlockBook.parseSurface(JsonParser.parseString("{\"surface\":\"glass\",\"roughness\":0.1}").getAsJsonObject()));
    }
}

package com.koper.koper_lib.bedrock;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.junit.jupiter.api.Test;

import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class BedrockFizykaTest {
    private static JsonObject components(String json) {
        return JsonParser.parseString(json).getAsJsonObject();
    }

    @Test
    void floatingHelperDisablesVanillaGravity() {
        assertTrue(BedrockFizyka.noGravity(components("""
            {"minecraft:physics":{"has_gravity":false,"has_collision":false}}
            """), false));
    }

    @Test
    void removingThePhysicsGroupRestoresTheOriginalGravityFlag() {
        assertTrue(BedrockFizyka.noGravity(components("""
            {"minecraft:physics":{"has_gravity":false}}
            """), false));
        assertFalse(BedrockFizyka.noGravity(new JsonObject(), false));
        assertTrue(BedrockFizyka.noGravity(new JsonObject(), true));
    }

    @Test
    void explicitPhysicsUsesItsDefaultGravityWhenTheFieldIsAbsent() {
        assertFalse(BedrockFizyka.noGravity(components("{\"minecraft:physics\":{}}"), true));
    }

    @Test
    void customProjectileGravityIsIntegratedOnlyByTheProjectileRuntime() {
        assertTrue(BedrockFizyka.noGravity(components("""
            {"minecraft:projectile":{"gravity":0.03},"minecraft:physics":{"has_gravity":true}}
            """), false));
        assertFalse(BedrockFizyka.noGravity(new JsonObject(), false));
    }

    @Test
    void managedGravityRemembersTheOriginalFlagAcrossReload() {
        JsonObject floating = components("{\"minecraft:physics\":{\"has_gravity\":false}}");
        var initial = BedrockFizyka.gravity(floating, false, Set.of());
        assertTrue(initial.noGravity());
        assertEquals("bgravity:false", initial.originalTag());
        var reloaded = BedrockFizyka.gravity(floating, true, Set.of(initial.originalTag()));
        var restored = BedrockFizyka.gravity(new JsonObject(), reloaded.noGravity(), Set.of(reloaded.originalTag()));
        assertFalse(restored.noGravity());
        assertNull(restored.originalTag());
    }

    @Test
    void managedGravityPreservesAnOriginallyFloatingEntityAcrossReload() {
        JsonObject falling = components("{\"minecraft:physics\":{\"has_gravity\":true}}");
        var initial = BedrockFizyka.gravity(falling, true, Set.of());
        assertFalse(initial.noGravity());
        assertEquals("bgravity:true", initial.originalTag());
        var restored = BedrockFizyka.gravity(new JsonObject(), false, Set.of(initial.originalTag()));
        assertTrue(restored.noGravity());
        assertNull(restored.originalTag());
    }
}

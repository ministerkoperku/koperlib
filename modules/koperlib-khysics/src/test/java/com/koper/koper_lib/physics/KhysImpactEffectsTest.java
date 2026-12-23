package com.koper.koper_lib.physics;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class KhysImpactEffectsTest {

    @Test
    void hardnessFactorScalesMonotonicallyWithSurfaceHardness() {
        float dirt = KhysImpactEffects.hardnessFactorFromDestroySpeed(0.5f);
        float planks = KhysImpactEffects.hardnessFactorFromDestroySpeed(1.0f);
        float stone = KhysImpactEffects.hardnessFactorFromDestroySpeed(1.5f);
        float iron = KhysImpactEffects.hardnessFactorFromDestroySpeed(5.0f);
        float obsidian = KhysImpactEffects.hardnessFactorFromDestroySpeed(50.0f);
        float bedrock = KhysImpactEffects.hardnessFactorFromDestroySpeed(-1.0f);

        assertTrue(dirt < planks, "planks should be harder than dirt");
        assertTrue(planks < stone, "stone should be harder than planks");
        assertTrue(stone < iron, "iron should be harder than stone");
        assertTrue(iron < obsidian, "obsidian should be harder than iron");
        assertTrue(bedrock >= obsidian, "unbreakable bedrock should be at least as hard as obsidian");
    }

    @Test
    void bodyImpactRecordDistinguishesTerrainAndPairImpacts() {
        var terrain = new KoperPhysicsEvents.BodyImpact(
            null, 42L, 0L, net.minecraft.world.phys.Vec3.ZERO, net.minecraft.world.phys.Vec3.ZERO,
            10f, 8f, null, null, null, null, null, null);
        var pair = new KoperPhysicsEvents.BodyImpact(
            null, 42L, 99L, net.minecraft.world.phys.Vec3.ZERO, net.minecraft.world.phys.Vec3.ZERO,
            10f, 8f, null, null, null, null, null, null);

        assertTrue(terrain.isTerrainImpact());
        assertFalse(pair.isTerrainImpact());
    }
}

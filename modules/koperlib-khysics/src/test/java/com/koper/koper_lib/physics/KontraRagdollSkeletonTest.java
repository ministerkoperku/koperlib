package com.koper.koper_lib.physics;

import net.minecraft.SharedConstants;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.entity.EntityTypes;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

// skeletons come from clients
class KontraRagdollSkeletonTest {
    @BeforeAll
    static void boot() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    @AfterEach
    void forget() { KontraRagdollSkeleton.clear(); }

    private static KontraRagdollSkeleton skeleton(float height, float half) {
        return new KontraRagdollSkeleton(height, List.of(new KontraRagdollSkeleton.Bone("trunk",
            new float[] {0, half, 0}, new float[] {half, half, half}, new float[] {0, half, 0})));
    }

    @Test
    void bonesFarBiggerThanTheClaimedHeightAreRefused() {
        assertTrue(KontraRagdollSkeleton.offer(EntityTypes.ZOMBIE, skeleton(1.95f, 0.9f)));
        KontraRagdollSkeleton.clear();
        // scaled to a 1.95 zombie these would be 39 blocks across
        assertFalse(KontraRagdollSkeleton.offer(EntityTypes.ZOMBIE, skeleton(0.06f, 0.6f)));
    }
}

package com.koper.koper_lib.kodel;

import com.koper.koper_lib.api.core.KenderModelScene;
import com.mojang.blaze3d.vertex.PoseStack;
import net.minecraft.core.BlockPos;
import net.minecraft.resources.Identifier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class KenderModelSceneTest {
    private static final Identifier TYPE = Identifier.parse("create:contraption");

    @AfterEach
    void clear() {
        KenderModelScene.install(null);
        KenderModelScene.clear();
    }

    @Test
    void extractedContextDoesNotFollowReusedPositionOrPoseScratch() {
        var local = new BlockPos.MutableBlockPos(1, 2, 3);
        var pose = new PoseStack();
        pose.translate(0.25, 2, 3);
        var context = new KenderModelScene.Context(KenderModelScene.owner(TYPE, UUID.randomUUID()),
            local, null, pose.last(), 0x00400020, 0xff123456);
        local.set(7, 8, 9);
        pose.translate(100, 100, 100);
        context.cornerToCamera().pose().translate(100, 100, 100);
        assertEquals(new BlockPos(1, 2, 3), context.localPos());
        assertEquals(0.25f, context.cornerToCamera().pose().m30());
        assertEquals(2f, context.cornerToCamera().pose().m31());
        assertEquals(3f, context.cornerToCamera().pose().m32());
    }

    @Test
    void disposedOwnerCannotResurrectThroughAnExtractedContext() {
        KenderModelScene.install((collector, context) -> KenderModelScene.Result.SUBMITTED_CPU);
        UUID entity = UUID.randomUUID();
        var oldOwner = KenderModelScene.owner(TYPE, entity);
        var old = context(oldOwner);
        assertEquals(KenderModelScene.Result.SUBMITTED_CPU, KenderModelScene.submit(null, old));
        KenderModelScene.dispose(oldOwner);
        var replacement = KenderModelScene.owner(TYPE, entity);
        assertNotEquals(oldOwner, replacement);
        assertEquals(KenderModelScene.Result.UNAVAILABLE, KenderModelScene.submit(null, old));
        assertEquals(KenderModelScene.Result.SUBMITTED_CPU, KenderModelScene.submit(null, context(replacement)));
    }

    @Test
    void clearingSessionRejectsAlreadyExtractedContexts() {
        KenderModelScene.install((collector, context) -> KenderModelScene.Result.SUBMITTED_CPU);
        var oldOwner = KenderModelScene.owner(TYPE, UUID.randomUUID());
        KenderModelScene.clear();
        assertEquals(KenderModelScene.Result.UNAVAILABLE, KenderModelScene.submit(null, context(oldOwner)));
        assertNotEquals(oldOwner.session(), KenderModelScene.owner(TYPE, oldOwner.identity()).session());
    }

    @Test
    void missingProviderDoesNotClaimGeometry() {
        assertEquals(KenderModelScene.Result.UNAVAILABLE,
            KenderModelScene.submit(null, context(KenderModelScene.owner(TYPE, UUID.randomUUID()))));
    }

    @Test
    void providerCallbacksRunOutsideRegistryLocks() {
        int[] calls = new int[3];
        KenderModelScene.install(new KenderModelScene.Provider() {
            @Override public KenderModelScene.Result submit(net.minecraft.client.renderer.OrderedSubmitNodeCollector collector,
                    KenderModelScene.Context context) {
                assertFalse(Thread.holdsLock(KenderModelScene.class));
                calls[0]++;
                return KenderModelScene.Result.SUBMITTED_CPU;
            }
            @Override public void dispose(KenderModelScene.Owner owner) {
                assertFalse(Thread.holdsLock(KenderModelScene.class));
                calls[1]++;
            }
            @Override public void clear() {
                assertFalse(Thread.holdsLock(KenderModelScene.class));
                calls[2]++;
            }
        });
        var owner = KenderModelScene.owner(TYPE, UUID.randomUUID());
        KenderModelScene.submit(null, context(owner));
        KenderModelScene.dispose(owner);
        KenderModelScene.clear();
        KenderModelScene.install(null);
        assertArrayEquals(new int[]{1, 1, 2}, calls);
    }

    private static KenderModelScene.Context context(KenderModelScene.Owner owner) {
        return new KenderModelScene.Context(owner, BlockPos.ZERO, null,
            new PoseStack().last(), 0x00f000f0, -1);
    }
}

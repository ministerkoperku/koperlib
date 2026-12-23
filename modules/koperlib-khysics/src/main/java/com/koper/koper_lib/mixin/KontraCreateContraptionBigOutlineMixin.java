package com.koper.koper_lib.mixin;

import com.koper.koper_lib.kender.KenderClientState;
import net.minecraft.client.Minecraft;
import net.minecraft.core.SectionPos;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.Set;

// create's big outline pick walks the look ray every frame and reads 27 blocks round every step, each
// read through the body lookup: 9 to 16 % of the render thread. with no big-outline block in the
// sections within reach and no body near, it can only find nothing, so it does not run
@Mixin(targets = "com.zurrtum.create.client.foundation.block.BigOutlines")
public abstract class KontraCreateContraptionBigOutlineMixin {

    @Shadow static BlockHitResult result;

    private static Set<Block> koperlib$big;
    private static boolean koperlib$broken;

    @Inject(method = "pick", at = @At("HEAD"), cancellable = true)
    private static void koperlib$nothingToPick(Minecraft mc, CallbackInfo ci) {
        if (mc.level == null || mc.player == null) return;
        Set<Block> big = koperlib$bigBlocks();
        if (big == null) return;
        Vec3 eye = mc.player.getEyePosition();
        double reach = mc.player.blockInteractionRange() + 2;
        if (koperlib$bodyNear(eye, reach)) return;
        int x0 = SectionPos.blockToSectionCoord(eye.x - reach), x1 = SectionPos.blockToSectionCoord(eye.x + reach);
        int y0 = SectionPos.blockToSectionCoord(eye.y - reach), y1 = SectionPos.blockToSectionCoord(eye.y + reach);
        int z0 = SectionPos.blockToSectionCoord(eye.z - reach), z1 = SectionPos.blockToSectionCoord(eye.z + reach);
        for (int cx = x0; cx <= x1; cx++) for (int cz = z0; cz <= z1; cz++) {
            var chunk = mc.level.getChunk(cx, cz);
            for (int cy = y0; cy <= y1; cy++) {
                int index = mc.level.getSectionIndexFromSectionY(cy);
                if (index < 0 || index >= chunk.getSectionsCount()) continue;
                var section = chunk.getSection(index);
                if (!section.hasOnlyAir() && section.maybeHas(state -> big.contains(state.getBlock()))) return;
            }
        }
        result = null;
        ci.cancel();
    }

    private static boolean koperlib$bodyNear(Vec3 eye, double reach) {
        long now = System.nanoTime();
        for (var k : KenderClientState.all()) {
            float[] p = KenderClientState.renderPos(k, now);
            if (p == null) continue;
            double r = Math.sqrt(k.obbHalfX * k.obbHalfX + k.obbHalfY * k.obbHalfY + k.obbHalfZ * k.obbHalfZ) + reach;
            double dx = p[0] - eye.x, dy = p[1] - eye.y, dz = p[2] - eye.z;
            if (dx * dx + dy * dy + dz * dz < r * r) return true;
        }
        return false;
    }

    // create's own registry of blocks with big outlines, read once it is filled
    @SuppressWarnings("unchecked")
    private static Set<Block> koperlib$bigBlocks() {
        if (koperlib$big != null || koperlib$broken) return koperlib$big;
        try {
            var field = Class.forName("com.zurrtum.create.client.AllExtensions").getField("BIG_OUTLINE");
            Set<Block> set = (Set<Block>) field.get(null);
            // still empty while create registers: no skipping until it is filled
            if (set == null || set.isEmpty()) return null;
            koperlib$big = set;
            return set;
        } catch (ReflectiveOperationException | ClassCastException e) {
            com.koper.koper_lib.coremod.KoperCore.LOGGER.error("[Kender] Create big outline skip does not work: no AllExtensions.BIG_OUTLINE ({})", e.toString());
            koperlib$broken = true;
            return null;
        }
    }
}

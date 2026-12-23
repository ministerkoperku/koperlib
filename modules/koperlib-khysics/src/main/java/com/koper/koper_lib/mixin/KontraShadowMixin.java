package com.koper.koper_lib.mixin;

import com.koper.koper_lib.kender.KenderClientState;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.entity.EntityRenderer;
import net.minecraft.client.renderer.entity.state.EntityRenderState;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.Level;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

// owner report 2026-10-24: a player or mob on a kontraption had two shadows, one on the deck and one
// on the ground under it. the client level never holds kontra blocks, so vanilla's blob shadow looked
// straight through the deck and landed on the terrain below. if a body cell is under the entity before
// any world block, the blob would be wrong, so there is none; the deck's own shadow stays
@Mixin(EntityRenderer.class)
public abstract class KontraShadowMixin {
    private static final int REACH = 6;   // vanilla's shadow never reaches further down than this

    @Inject(method = "extractShadow", at = @At("HEAD"), cancellable = true)
    private void koperlib$noShadowThroughDecks(EntityRenderState state, Minecraft mc, Level level, CallbackInfo ci) {
        if (KenderClientState.isEmpty()) return;
        if (!KenderClientState.anyBodyNearColumn(state.x, state.y - REACH - 1, state.y + 1, state.z, 1.5)) return;
        BlockPos.MutableBlockPos p = new BlockPos.MutableBlockPos();
        int x = net.minecraft.util.Mth.floor(state.x), z = net.minecraft.util.Mth.floor(state.z);
        int top = net.minecraft.util.Mth.floor(state.y + 0.05);
        for (int dy = 0; dy <= REACH; dy++) {
            p.set(x, top - dy, z);
            var deck = KenderClientState.currentStateAt(p);
            if (deck != null && !deck.isAir()) {
                state.shadowPieces.clear();
                ci.cancel();
                return;
            }
            if (!level.getBlockState(p).isAir()) return;   // world ground comes first: vanilla is right
        }
    }
}

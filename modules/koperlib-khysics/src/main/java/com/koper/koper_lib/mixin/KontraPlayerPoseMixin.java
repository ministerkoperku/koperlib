package com.koper.koper_lib.mixin;

import com.koper.koper_lib.physics.query.KontraBoxProbe;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Pose;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.phys.AABB;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

// a trapdoor closed over your head, a one block high gap: in the world that puts you into a crawl.
// vanilla decides it with a collision query that only knows bodies resting on the world grid, so on
// a lift or a moving deck the player stayed upright inside the block
@Mixin(Player.class)
public abstract class KontraPlayerPoseMixin {
    @Inject(method = "canPlayerFitWithinBlocksAndEntitiesWhen", at = @At("RETURN"), cancellable = true)
    private void koperlib$fitAgainstBodies(Pose pose, CallbackInfoReturnable<Boolean> cir) {
        if (!cir.getReturnValueZ()) return;
        Player self = (Player)(Object)this;
        AABB box = self.getDimensions(pose).makeBoundingBox(self.position());
        // not the feet: a player on a deck stands a few millimetres in it, and a wall he leans on touches
        // his side. the question is whether his head and chest are inside a block
        AABB probe = new AABB(box.minX + .05, box.minY + .35, box.minZ + .05, box.maxX - .05, box.maxY - 1.0E-7, box.maxZ - .05);
        if (probe.maxY <= probe.minY) return;
        boolean blocked = self.level() instanceof ServerLevel level ? KontraBoxProbe.blockedOnServer(level, probe)
            : KontraBoxProbe.CLIENT_CARRIED != null ? KontraBoxProbe.CLIENT_CARRIED.test(probe, com.koper.koper_lib.physics.KontraGlue.mind(self).deckId)
            : KontraBoxProbe.CLIENT != null && KontraBoxProbe.CLIENT.test(probe);
        if (blocked) cir.setReturnValue(false);
    }
}

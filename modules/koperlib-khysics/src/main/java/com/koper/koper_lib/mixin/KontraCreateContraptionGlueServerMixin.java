package com.koper.koper_lib.mixin;

import com.koper.koper_lib.physics.KontraGrid;
import com.koper.koper_lib.physics.KontraGridContext;
import com.koper.koper_lib.physics.KoperPhys;
import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.zurrtum.create.AllHandle;
import com.zurrtum.create.infrastructure.packet.c2s.SuperGlueSelectionPacket;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.ServerGamePacketListenerImpl;
import net.minecraft.world.phys.Vec3;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

@Mixin(value = AllHandle.class, remap = false)
public abstract class KontraCreateContraptionGlueServerMixin {
    @WrapMethod(method = "onSuperGlueSelection")
    private static void koperlib$ownedSelection(ServerGamePacketListenerImpl listener,
            SuperGlueSelectionPacket packet, Operation<Void> original) {
        var player = listener.player;
        var level = player.level();
        if (!level.getServer().isSameThread()) { original.call(listener, packet); return; }
        boolean logical = KontraGrid.inGridRegion(packet.from()) || KontraGrid.inGridRegion(packet.to());
        com.koper.koper_lib.api.core.KoperRec.log("glue", () -> "server selection " + packet.from().toShortString() + " -> "
            + packet.to().toShortString() + " logical=" + logical + " player " + player.position());
        if (!logical) { original.call(listener, packet); return; }
        var grid = KoperPhys.gridAtLogical(level, packet.from());
        var other = KoperPhys.gridAtLogical(level, packet.to());
        String refusal = grid == null ? "no body at the first block"
            : grid != other ? "the two blocks are on different bodies (" + grid.kontraId() + " and " + (other == null ? "none" : other.kontraId()) + ")"
            : !grid.hasLocalBlock(packet.from()) ? "no block at the first position"
            : !grid.hasLocalBlock(packet.to()) ? "no block at the second position"
            : player.isSpectator() || !player.mayBuild() ? "player may not build" : null;
        if (refusal != null) {
            com.koper.koper_lib.api.core.KoperRec.log("glue", () -> "server REFUSED: " + refusal);
            return;
        }
        long body = grid.kontraId();
        int before = com.koper.koper_lib.compat.create.KoperCreateContraptions.glueBoxes(KoperPhys.all().get(body).localData).size();
        KontraGridContext.run(grid, () -> original.call(listener, packet));
        com.koper.koper_lib.api.core.KoperRec.log("glue", () -> {
            var entry = KoperPhys.all().get(body);
            int now = entry == null ? -1 : com.koper.koper_lib.compat.create.KoperCreateContraptions.glueBoxes(entry.localData).size();
            return "server selection on body " + body + ": glue boxes " + before + " -> " + now
                + (now == before ? "  (NOTHING STORED: Create itself turned the selection down, or the glue went elsewhere)" : "");
        });
    }

    @WrapOperation(method = "onSuperGlueSelection", at = @At(value = "INVOKE",
        target = "Lnet/minecraft/server/level/ServerPlayer;distanceToSqr(Lnet/minecraft/world/phys/Vec3;)D"))
    private static double koperlib$physicalReach(ServerPlayer player, Vec3 point, Operation<Double> original) {
        var grid = KontraGridContext.active();
        if (grid != null && KontraGrid.inGridRegion(net.minecraft.core.BlockPos.containing(point))) {
            float[] world = KoperPhys.boundGridPointToWorld(grid, point.x, point.y, point.z);
            if (world == null) return Double.POSITIVE_INFINITY;
            point = new Vec3(world[0], world[1], world[2]);
        }
        return original.call(player, point);
    }
}

package com.koper.koper_lib.mixin;

import com.koper.koper_lib.physics.KontraGrid;
import com.koper.koper_lib.physics.KontraGridContext;
import com.koper.koper_lib.physics.scope.KhysScope;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.sugar.Local;
import net.minecraft.advancements.predicates.LocationPredicate;
import net.minecraft.core.BlockPos;
import net.minecraft.core.HolderSet;
import net.minecraft.core.SectionPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.StructureManager;
import net.minecraft.world.level.levelgen.structure.Structure;
import net.minecraft.world.level.levelgen.structure.StructureStart;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

@Mixin(LocationPredicate.class)
public abstract class KontraLocationPredicateMixin {
    @WrapOperation(method = "matches",
        at = @At(value = "INVOKE", target = "Lnet/minecraft/world/level/StructureManager;getStructureWithPieceAt(Lnet/minecraft/core/BlockPos;Lnet/minecraft/core/HolderSet;)Lnet/minecraft/world/level/levelgen/structure/StructureStart;"))
    private StructureStart koperlib$hostStructure(StructureManager manager, BlockPos pos,
                                                   HolderSet<Structure> structures, Operation<StructureStart> original,
                                                   @Local(argsOnly = true) ServerLevel level) {
        if (!KontraGrid.inGridRegion(pos)) return original.call(manager, pos, structures);
        BlockPos host = KontraGrid.hostCell(level, pos);
        if (host == null || !level.getChunkSource().hasChunk(SectionPos.blockToSectionCoord(host.getX()),
                                                             SectionPos.blockToSectionCoord(host.getZ()))) {
            return StructureStart.INVALID_START;
        }
        // The other predicates still use the grid cell for its actual block, fluid and light.
        return KontraGridContext.outside(() ->
            KhysScope.REAL_WORLD_LOOKUP.call(() -> original.call(manager, host, structures)));
    }
}

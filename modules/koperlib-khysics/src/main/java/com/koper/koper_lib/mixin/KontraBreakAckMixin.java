package com.koper.koper_lib.mixin;

import com.koper.koper_lib.physics.KoperPhys;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import net.minecraft.core.BlockPos;
import net.minecraft.network.protocol.game.ClientboundBlockUpdatePacket;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayerGameMode;
import net.minecraft.world.level.block.state.BlockState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;

// a refused or interrupted dig answers with a state the game mode read itself, through the projection of a
// body, and not through the packet constructor KontraBlockAckMixin fixes. the client kept the body's block
// as a static one
@Mixin(ServerPlayerGameMode.class)
public abstract class KontraBreakAckMixin {
    @Shadow public ServerLevel level;

    @WrapOperation(method = {"handleBlockBreakAction", "destroyAndAck"}, at = @At(value = "NEW",
        target = "(Lnet/minecraft/core/BlockPos;Lnet/minecraft/world/level/block/state/BlockState;)Lnet/minecraft/network/protocol/game/ClientboundBlockUpdatePacket;"))
    private ClientboundBlockUpdatePacket koperlib$realState(BlockPos pos, BlockState state,
                                                            Operation<ClientboundBlockUpdatePacket> original) {
        return original.call(pos, KoperPhys.realBlockState(level, pos));
    }
}

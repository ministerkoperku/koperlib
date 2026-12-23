package com.koper.koper_lib.mixin;

import com.koper.koper_lib.compat.create.KoperCreateRedstoneLinks;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.zurrtum.create.content.redstone.link.IRedstoneLinkable;
import com.zurrtum.create.content.redstone.link.RedstoneLinkNetworkHandler;
import com.zurrtum.create.content.redstone.link.ServerLinkBehaviour;
import net.minecraft.world.level.LevelAccessor;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

@Mixin(value = RedstoneLinkNetworkHandler.class, remap = false)
public abstract class KontraCreateContraptionRedstoneLinkNetworkMixin {
    @WrapOperation(method = "updateNetworkOf", at = @At(value = "INVOKE",
        target = "Lcom/zurrtum/create/content/redstone/link/RedstoneLinkNetworkHandler;withinRange(Lcom/zurrtum/create/content/redstone/link/IRedstoneLinkable;Lcom/zurrtum/create/content/redstone/link/IRedstoneLinkable;)Z"))
    private boolean koperlib$physicalRange(IRedstoneLinkable from, IRedstoneLinkable to, Operation<Boolean> original,
                                          LevelAccessor level, IRedstoneLinkable actor) {
        Boolean result = KoperCreateRedstoneLinks.withinRange(level, from, to);
        return result != null ? result : original.call(from, to);
    }

    @WrapOperation(method = "updateNetworkOf", at = @At(value = "INVOKE",
        target = "Lcom/zurrtum/create/content/redstone/link/IRedstoneLinkable;isAlive()Z"))
    private boolean koperlib$linkLifetime(IRedstoneLinkable link, Operation<Boolean> original,
                                         LevelAccessor level, IRedstoneLinkable actor) {
        return KoperCreateRedstoneLinks.belongsTo(level, link)
            && KoperCreateRedstoneLinks.inFrame(level, link, () -> original.call(link));
    }

    @WrapOperation(method = "updateNetworkOf", at = @At(value = "INVOKE",
        target = "Lcom/zurrtum/create/content/redstone/link/IRedstoneLinkable;getTransmittedStrength()I"))
    private int koperlib$transmitterFrame(IRedstoneLinkable link, Operation<Integer> original,
                                         LevelAccessor level, IRedstoneLinkable actor) {
        return KoperCreateRedstoneLinks.inFrame(level, link, () -> original.call(link));
    }

    @WrapOperation(method = "updateNetworkOf", at = @At(value = "INVOKE",
        target = "Lcom/zurrtum/create/content/redstone/link/IRedstoneLinkable;setReceivedStrength(I)V"))
    private void koperlib$receiverFrame(IRedstoneLinkable link, int power, Operation<Void> original,
                                       LevelAccessor level, IRedstoneLinkable actor) {
        KoperCreateRedstoneLinks.inFrame(level, link, () -> original.call(link, power));
    }

    @WrapOperation(method = "updateNetworkOf", at = @At(value = "INVOKE",
        target = "Lcom/zurrtum/create/content/redstone/link/ServerLinkBehaviour;setReceivedStrength(I)V"))
    private void koperlib$initiatorFrame(ServerLinkBehaviour link, int power, Operation<Void> original,
                                        LevelAccessor level, IRedstoneLinkable actor) {
        KoperCreateRedstoneLinks.inFrame(level, link, () -> original.call(link, power));
    }
}

package com.koper.koper_lib.mixin;

import com.zurrtum.create.content.trains.graph.TrackGraph;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

// a client takes nodes through this without dropping its cached checksum. Create gets away with it because
// a merge of its own always touches another node right after; joining a body's rails does not, and the
// next roll call then says the whole network is out of sync
@Mixin(value = TrackGraph.class, remap = false)
public abstract class KontraCreateContraptionTrackGraphMixin {
    @Inject(method = "addNode", at = @At("TAIL"))
    private void koperlib$checksumFollowsNodes(CallbackInfo ci) {
        ((TrackGraph) (Object) this).invalidateBounds();
    }
}

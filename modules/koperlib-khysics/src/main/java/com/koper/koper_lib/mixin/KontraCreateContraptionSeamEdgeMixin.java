package com.koper.koper_lib.mixin;

import com.koper.koper_lib.compat.create.KoperCreateTrains;
import com.zurrtum.create.content.trains.graph.TrackEdge;
import com.zurrtum.create.content.trains.graph.TrackNode;
import com.zurrtum.create.content.trains.track.BezierConnection;
import com.zurrtum.create.content.trains.track.TrackMaterial;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

// an edge from the world onto a body is 20M blocks long going by addresses. Create already has the idea
// of an edge that is zero long whatever its ends say: the portal. whether this is one follows from where
// its nodes are, so edges loaded from a save and edges rebuilt on a client get it right by themselves.
@Mixin(value = TrackEdge.class, remap = false)
public abstract class KontraCreateContraptionSeamEdgeMixin {
    @Shadow boolean interDimensional;

    @Inject(method = "<init>", at = @At("RETURN"))
    private void koperlib$seamIsZeroLong(TrackNode node1, TrackNode node2, BezierConnection turn, TrackMaterial material, CallbackInfo ci) {
        if (KoperCreateTrains.inGrid(node1.getLocation()) != KoperCreateTrains.inGrid(node2.getLocation())) interDimensional = true;
    }
}

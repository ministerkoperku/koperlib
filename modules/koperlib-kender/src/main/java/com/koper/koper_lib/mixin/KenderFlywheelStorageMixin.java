package com.koper.koper_lib.mixin;

import com.koper.koper_lib.compat.create.IndexedVisualList;
import com.zurrtum.create.client.flywheel.impl.visualization.storage.Storage;
import com.zurrtum.create.client.flywheel.lib.visual.SimpleDynamicVisual;
import com.zurrtum.create.client.flywheel.lib.visual.SimpleTickableVisual;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Mutable;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.List;

// O(1) visual removal, see IndexedVisualList. applies to every Flywheel backend, Kender's or Flywheel's own
@Mixin(value = Storage.class, remap = false)
public abstract class KenderFlywheelStorageMixin {
    @Shadow @Final @Mutable protected List<SimpleDynamicVisual> simpleDynamicVisuals;
    @Shadow @Final @Mutable protected List<SimpleTickableVisual> simpleTickableVisuals;

    @Inject(method = "<init>", at = @At("TAIL"))
    private void koperlib$indexedLists(CallbackInfo ci) {
        simpleDynamicVisuals = new IndexedVisualList<>();
        simpleTickableVisuals = new IndexedVisualList<>();
    }
}

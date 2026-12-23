package com.koper.koper_lib.mixin;

import com.koper.koper_lib.compat.create.KenderCreateModelScene;
import com.koper.koper_lib.compat.create.KoperCreateModelState;
import com.zurrtum.create.client.content.contraptions.render.ContraptionEntityRenderer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;

@Mixin(ContraptionEntityRenderer.AbstractContraptionState.class)
public abstract class KontraCreateContraptionModelStateMixin implements KoperCreateModelState {
    @Unique private KenderCreateModelScene.Snapshot koperlib$modelScene = KenderCreateModelScene.EMPTY;
    @Override public KenderCreateModelScene.Snapshot koperlib$modelScene() { return koperlib$modelScene; }
    @Override public void koperlib$modelScene(KenderCreateModelScene.Snapshot snapshot) { koperlib$modelScene = snapshot; }
}

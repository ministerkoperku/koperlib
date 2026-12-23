package com.koper.koper_lib.mixin;

import com.koper.koper_lib.compat.create.KenderCreateInteractionView;
import com.koper.koper_lib.compat.create.KoperCreateOutlineFrame;
import com.zurrtum.create.client.catnip.outliner.Outline;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;

@Mixin(value = Outline.class, remap = false)
public abstract class KontraCreateContraptionOutlineFrameMixin implements KoperCreateOutlineFrame {
    @Unique private KenderCreateInteractionView.Frame koperlib$frame;
    @Override public KenderCreateInteractionView.Frame koperlib$interactionFrame() { return koperlib$frame; }
    @Override public void koperlib$interactionFrame(KenderCreateInteractionView.Frame frame) { koperlib$frame = frame; }
}

package com.koper.koper_lib.mixin;

import com.koper.koper_lib.kender.KontraRagdollClient;
import com.koper.koper_lib.kender.KontraRagdollModels;
import com.koper.koper_lib.kender.KontraRagdollVisualState;
import com.koper.koper_lib.physics.KontraRagdoll;
import net.minecraft.client.renderer.entity.EntityRenderer;
import net.minecraft.client.renderer.entity.state.EntityRenderState;
import net.minecraft.client.renderer.entity.state.LivingEntityRenderState;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.phys.Vec3;
import org.joml.Quaternionf;
import org.joml.Vector3f;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

// createRenderState is final and wraps every renderer's extract, vanilla or modded. the drawn
// entity is moved so a standing-frame point L lands at trunk + trunkRot * (L - trunkRest); the
// renderer's own yaw is taken back out first, since it is applied inside
@Mixin(EntityRenderer.class)
public abstract class KontraRagdollExtractMixin {
    @Inject(method = "createRenderState(Lnet/minecraft/world/entity/Entity;F)Lnet/minecraft/client/renderer/entity/state/EntityRenderState;",
            at = @At("RETURN"))
    private void koperlib$extractRagdoll(Entity entity, float partial, CallbackInfoReturnable<EntityRenderState> cir) {
        EntityRenderState state = cir.getReturnValue();
        var visual = (KontraRagdollVisualState) state;
        if (!(entity instanceof LivingEntity living)) { visual.koperlib$setRagdoll(null, null, null, 0f); return; }
        KontraRagdollModels.offer(living, (EntityRenderer<?, ?>) (Object) this);
        KontraRagdollClient.Frame f = KontraRagdollClient.frame(entity, partial);
        if (f == null) {
            visual.koperlib$setRagdoll(null, null, null, 0f); return;
        }
        float bodyRot = Mth.rotLerp(partial, living.yBodyRotO, living.yBodyRot);
        Quaternionf rotation = new Quaternionf(f.rotation()).mul(KontraRagdoll.standingYaw(bodyRot).conjugate());
        Vector3f rest = f.rotation().transform(new Vector3f(f.trunkRest()));
        Vec3 translation = f.trunk().subtract(entity.getPosition(partial)).subtract(rest.x, rest.y, rest.z);
        float w = f.weight();
        visual.koperlib$setRagdoll(translation.scale(w), new Quaternionf().slerp(rotation, w), f.parts(), w);
        if (w > 0f && state instanceof LivingEntityRenderState ls) ls.deathTime = 0f;
    }
}

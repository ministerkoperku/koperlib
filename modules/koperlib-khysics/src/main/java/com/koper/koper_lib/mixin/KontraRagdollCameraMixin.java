package com.koper.koper_lib.mixin;

import com.koper.koper_lib.kender.KontraRagdollClient;
import net.minecraft.client.Camera;
import net.minecraft.client.Minecraft;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.phys.Vec3;
import org.joml.Quaternionf;
import org.joml.Vector3f;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

// a ragdolled player sees from its head bone: the first-person camera flies, tumbles and rolls
// with the head instead of hanging at standing eye height above a lying body
@Mixin(Camera.class)
public abstract class KontraRagdollCameraMixin {
    @Shadow @Final private Quaternionf rotation;
    @Shadow @Final private Vector3f forwards;
    @Shadow @Final private Vector3f up;
    @Shadow @Final private Vector3f left;
    @Shadow private Entity entity;
    @Shadow private boolean detached;
    @Shadow protected abstract void setPosition(Vec3 position);

    @Inject(method = "alignWithEntity", at = @At("TAIL"))
    private void koperlib$headCamera(float partial, CallbackInfo ci) {
        if (this.entity == null || this.entity != Minecraft.getInstance().player) return;
        if (this.detached) {
            // third person orbits the drawn body, which moves smoothly every frame
            Vec3 drawn = KontraRagdollClient.drawnPosition(this.entity, partial);
            if (drawn != null) this.setPosition(((Camera) (Object) this).position().add(drawn.subtract(this.entity.getPosition(partial))));
            return;
        }
        Vec3[] at = new Vec3[1];
        Quaternionf view = KontraRagdollClient.headView(this.entity, partial, this.rotation, at);
        if (view == null) return;
        this.setPosition(at[0]);
        this.rotation.set(view);
        this.forwards.set(0.0f, 0.0f, -1.0f).rotate(this.rotation);
        this.up.set(0.0f, 1.0f, 0.0f).rotate(this.rotation);
        this.left.set(-1.0f, 0.0f, 0.0f).rotate(this.rotation);
    }
}

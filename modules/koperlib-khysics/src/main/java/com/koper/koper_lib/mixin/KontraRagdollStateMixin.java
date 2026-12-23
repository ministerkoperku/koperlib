package com.koper.koper_lib.mixin;

import com.koper.koper_lib.kender.KontraRagdollVisualState;
import net.minecraft.client.renderer.entity.state.EntityRenderState;
import net.minecraft.world.phys.Vec3;
import org.joml.Quaternionf;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;

import java.util.Map;

@Mixin(EntityRenderState.class)
public class KontraRagdollStateMixin implements KontraRagdollVisualState {
    @Unique private Vec3 koperlib$translation;
    @Unique private Quaternionf koperlib$rotation;
    @Unique private Map<String, Quaternionf> koperlib$parts;
    @Unique private float koperlib$weight;

    @Override
    public void koperlib$setRagdoll(Vec3 translation, Quaternionf rotation, Map<String, Quaternionf> parts, float weight) {
        koperlib$translation = translation; koperlib$rotation = rotation; koperlib$parts = parts; koperlib$weight = weight;
    }

    @Override public Vec3 koperlib$ragdollTranslation() { return koperlib$translation; }
    @Override public Quaternionf koperlib$ragdollRotation() { return koperlib$rotation; }
    @Override public Map<String, Quaternionf> koperlib$ragdollParts() { return koperlib$parts; }
    @Override public float koperlib$ragdollWeight() { return koperlib$weight; }
}

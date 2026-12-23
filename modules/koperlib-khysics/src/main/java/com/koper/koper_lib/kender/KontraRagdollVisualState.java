package com.koper.koper_lib.kender;

import net.minecraft.world.phys.Vec3;
import org.joml.Quaternionf;

import java.util.Map;

/** Ragdoll pose carried on any entity render state. */
public interface KontraRagdollVisualState {
    /**
     * translation and rotation: the rigid transform applied around the entity's renderer, already
     * blended; parts: rotation per top-level model part name in model space, or null; weight: blend.
     */
    void koperlib$setRagdoll(Vec3 translation, Quaternionf rotation, Map<String, Quaternionf> parts, float weight);
    Vec3 koperlib$ragdollTranslation();
    Quaternionf koperlib$ragdollRotation();
    Map<String, Quaternionf> koperlib$ragdollParts();
    float koperlib$ragdollWeight();
}

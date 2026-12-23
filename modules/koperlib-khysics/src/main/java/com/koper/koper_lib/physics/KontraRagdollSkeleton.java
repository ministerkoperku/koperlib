package com.koper.koper_lib.physics;

import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.LivingEntity;

import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Bones of a ragdoll in the standing, unturned entity frame with the feet at the origin, in
 * blocks. Bone 0 is the trunk and every other bone hangs from it at its pivot. Skeletons come
 * from the entity's own model, measured by a client that draws it; until one arrives an entity
 * ragdolls as a single box of its hitbox. Nothing here knows any particular entity.
 */
public record KontraRagdollSkeleton(float height, List<Bone> bones) {
    public record Bone(String name, float[] center, float[] half, float[] pivot) {}

    static final int MAX_BONES = 32;
    private static final Map<EntityType<?>, KontraRagdollSkeleton> BY_TYPE = new ConcurrentHashMap<>();

    public static boolean known(EntityType<?> type) { return BY_TYPE.containsKey(type); }

    /** Stores a measured skeleton for a type; returns false when it does not fit that entity. */
    public static boolean offer(EntityType<?> type, KontraRagdollSkeleton skeleton) {
        if (!skeleton.sane(type)) return false;
        BY_TYPE.putIfAbsent(type, skeleton);
        return true;
    }

    public static void clear() { BY_TYPE.clear(); }

    static KontraRagdollSkeleton forEntity(LivingEntity e) {
        KontraRagdollSkeleton s = BY_TYPE.get(e.getType());
        if (s == null) return box(e);
        float k = e.getBbHeight() / s.height;
        return k > 0.05f && Math.abs(k - 1f) > 1.0e-3f ? s.scaled(k) : s;
    }

    static KontraRagdollSkeleton box(LivingEntity e) {
        float hw = Math.max(0.1f, e.getBbWidth() * 0.5f), hh = Math.max(0.1f, e.getBbHeight() * 0.5f);
        return new KontraRagdollSkeleton(e.getBbHeight(), List.of(
            new Bone("", new float[] {0, hh, 0}, new float[] {hw, hh, hw}, new float[] {0, hh, 0})));
    }

    private KontraRagdollSkeleton scaled(float k) {
        return new KontraRagdollSkeleton(height * k, bones.stream().map(b -> new Bone(b.name(),
            mul(b.center(), k), mul(b.half(), k), mul(b.pivot(), k))).toList());
    }

    private boolean sane(EntityType<?> type) {
        if (bones.isEmpty() || bones.size() > MAX_BONES || !(height > 0.05f && height < 64f)) return false;
        // in proportion to the claimed height: an entity's size is divided by it to scale the bones, so a
        // client that sent a tiny height with block sized bones gave every such mob bones tens of blocks long
        float tall = Math.max(0.05f, type.getDimensions().height());
        float limit = height * Math.max(1f, type.getDimensions().width() / tall) * 5f;
        for (Bone b : bones) {
            if (b.name() == null || b.name().length() > 64) return false;
            for (float[] v : List.of(b.center(), b.half(), b.pivot())) {
                if (v.length != 3) return false;
                for (float f : v) if (!Float.isFinite(f) || Math.abs(f) > limit) return false;
            }
            for (float h : b.half()) if (h < 0f) return false;
        }
        return true;
    }

    public static String key(EntityType<?> type) { return BuiltInRegistries.ENTITY_TYPE.getKey(type).toString(); }

    private static float[] mul(float[] v, float k) { return new float[] {v[0] * k, v[1] * k, v[2] * k}; }
}

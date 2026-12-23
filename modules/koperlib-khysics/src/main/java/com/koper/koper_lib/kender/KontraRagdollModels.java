package com.koper.koper_lib.kender;

import com.koper.koper_lib.network.KontraRagdollPayloads;
import com.koper.koper_lib.physics.KontraRagdollSkeleton;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking;
import net.minecraft.client.model.geom.ModelPart;
import net.minecraft.client.model.geom.PartPose;
import net.minecraft.client.renderer.entity.EntityRenderer;
import net.minecraft.client.renderer.entity.LivingEntityRenderer;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.LivingEntity;
import org.joml.Matrix4f;
import org.joml.Vector3f;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

// measures ragdoll skeletons from the models the client draws: one bone per top-level model part
// that has geometry, sized by its own cubes in rest pose, jointed at the part's pivot. children
// (hats, sleeves, robes and other overlay layers) only count for a part with no cubes of its own,
// so a hat brim does not become a pillow under the head. the trunk is
// the sizeable part nearest the middle of the whole model. works for any living entity model.
public final class KontraRagdollModels {
    private KontraRagdollModels() {}

    private static final Set<EntityType<?>> SENT = new HashSet<>();

    public static void clear() { SENT.clear(); }

    /** Sends the skeleton of {@code e}'s type once per session, if its renderer has a part model. */
    public static void offer(LivingEntity e, EntityRenderer<?, ?> renderer) {
        if (!SENT.add(e.getType()) || !(renderer instanceof LivingEntityRenderer<?, ?, ?> lr)) return;
        KontraRagdollSkeleton skeleton = measure(lr.getModel().root(), e.getScale(), e.getBbHeight());
        if (skeleton != null && ClientPlayNetworking.canSend(KontraRagdollPayloads.Skeleton.TYPE))
            ClientPlayNetworking.send(new KontraRagdollPayloads.Skeleton(KontraRagdollSkeleton.key(e.getType()), skeleton));
    }

    private record Measured(String name, Vector3f min, Vector3f max, Vector3f pivot, double volume) {}

    static KontraRagdollSkeleton measure(ModelPart root, float scale, float bbHeight) {
        List<Measured> parts = new ArrayList<>();
        for (Map.Entry<String, ModelPart> en : root.children.entrySet()) {
            Vector3f min = new Vector3f(Float.MAX_VALUE), max = new Vector3f(-Float.MAX_VALUE);
            double[] volume = {0};
            PartPose pose = en.getValue().getInitialPose();
            collect(en.getValue(), poseMatrix(new Matrix4f(), pose), min, max, volume);
            if (volume[0] <= 0) continue;
            parts.add(new Measured(en.getKey(), min, max, new Vector3f(pose.x(), pose.y(), pose.z()), volume[0]));
        }
        if (parts.isEmpty()) return null;
        Vector3f all0 = new Vector3f(Float.MAX_VALUE), all1 = new Vector3f(-Float.MAX_VALUE);
        double biggest = 0;
        for (Measured m : parts) { all0.min(m.min); all1.max(m.max); biggest = Math.max(biggest, m.volume); }
        Vector3f middle = new Vector3f(all0).add(all1).mul(0.5f);
        Measured trunk = null;
        float best = Float.MAX_VALUE;
        for (Measured m : parts) {
            if (m.volume < biggest * 0.15) continue;
            float d = new Vector3f(m.min).add(m.max).mul(0.5f).distanceSquared(middle);
            if (d < best) { best = d; trunk = m; }
        }
        parts.remove(trunk);
        parts.addFirst(trunk);
        // model pixels to the standing entity frame: x and y flipped, feet 1.501 below the origin
        float k = scale / 16f;
        float modelHeight = (all1.y - all0.y) * k;
        if (modelHeight > 0 && (bbHeight / modelHeight < 0.6f || bbHeight / modelHeight > 1.6f)) k *= bbHeight / modelHeight;
        List<KontraRagdollSkeleton.Bone> bones = new ArrayList<>(Math.min(parts.size(), 32));
        for (Measured m : parts.subList(0, Math.min(parts.size(), 32))) {
            Vector3f c = new Vector3f(m.min).add(m.max).mul(0.5f);
            Vector3f h = new Vector3f(m.max).sub(m.min).mul(0.5f * Math.abs(k));
            bones.add(new KontraRagdollSkeleton.Bone(m.name, entity(c, k, scale), new float[] {h.x, h.y, h.z}, entity(m.pivot, k, scale)));
        }
        return new KontraRagdollSkeleton(bbHeight, bones);
    }

    private static float[] entity(Vector3f model, float k, float scale) {
        return new float[] {-model.x * k, 1.501f * scale - model.y * k, model.z * k};
    }

    private static Matrix4f poseMatrix(Matrix4f parent, PartPose pose) {
        return new Matrix4f(parent).translate(pose.x(), pose.y(), pose.z())
            .rotateZYX(pose.zRot(), pose.yRot(), pose.xRot()).scale(pose.xScale(), pose.yScale(), pose.zScale());
    }

    private static void collect(ModelPart part, Matrix4f m, Vector3f min, Vector3f max, double[] volume) {
        boolean own = !part.cubes.isEmpty();
        for (ModelPart.Cube c : part.cubes) {
            volume[0] += (c.maxX - c.minX) * (c.maxY - c.minY) * (c.maxZ - c.minZ);
            for (int i = 0; i < 8; i++) {
                Vector3f p = m.transformPosition(new Vector3f((i & 1) == 0 ? c.minX : c.maxX,
                    (i & 2) == 0 ? c.minY : c.maxY, (i & 4) == 0 ? c.minZ : c.maxZ));
                min.min(p);
                max.max(p);
            }
        }
        if (own) return;
        for (ModelPart child : part.children.values()) collect(child, poseMatrix(m, child.getInitialPose()), min, max, volume);
    }
}

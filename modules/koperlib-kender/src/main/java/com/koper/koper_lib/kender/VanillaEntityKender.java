package com.koper.koper_lib.kender;

import com.koper.koper_lib.mixin.ModelPartAccessor;
import com.mojang.blaze3d.vertex.PoseStack;
import it.unimi.dsi.fastutil.floats.FloatArrayList;
import net.minecraft.client.Minecraft;
import net.minecraft.client.model.EntityModel;
import net.minecraft.client.model.Model;
import net.minecraft.client.model.geom.ModelPart;
import net.minecraft.client.renderer.OrderedSubmitNodeCollector;
import net.minecraft.client.renderer.entity.state.EntityRenderState;
import net.minecraft.client.renderer.rendertype.RenderType;
import net.minecraft.client.renderer.texture.OverlayTexture;
import net.minecraft.client.renderer.texture.UvMapping;
import net.minecraft.resources.Identifier;
import org.joml.Matrix4f;

// vanilla ModelPart trees use the same one-bone-per-vertex Vulkan skinning as Kodel models.
public final class VanillaEntityKender {
    private static final ThreadLocal<Matrix4f> MATRIX = ThreadLocal.withInitial(Matrix4f::new);

    private VanillaEntityKender() {}

    /**
     * Runs right after this path poses a model, before its bones are captured. Anything that edits
     * a vanilla pose after setupAnim (ragdolls, for one) must be here too, or the GPU-drawn body
     * keeps the plain animation while vanilla-drawn layers show the edit.
     */
    public static volatile java.util.function.BiConsumer<Model<?>, Object> AFTER_POSE = null;

    private static void afterPose(Model<?> model, Object state) {
        var hook = AFTER_POSE;
        if (hook != null) hook.accept(model, state);
    }

    @SuppressWarnings({"rawtypes", "unchecked"})
    public static boolean submit(EntityModel model, Object rawState, PoseStack poseStack,
                                 OrderedSubmitNodeCollector collector, Identifier texture,
                                 RenderType renderType, int light, int overlay, int tint,
                                 int outlineColor, Object crumblingOverlay) {
        return submitModel(model, rawState, poseStack, collector, texture, renderType,
            light, overlay, tint, outlineColor, crumblingOverlay);
    }

    @SuppressWarnings({"rawtypes", "unchecked"})
    public static boolean submitModel(Model model, Object rawState, PoseStack poseStack,
                                      OrderedSubmitNodeCollector collector, Identifier texture,
                                      RenderType renderType, int light, int overlay, int tint,
                                      int outlineColor, Object crumblingOverlay) {
        if (!(rawState instanceof EntityRenderState) || overlay != OverlayTexture.NO_OVERLAY
                || outlineColor != 0 || crumblingOverlay != null || model == null
                || !KenderEntityBatch.worldCollector(collector)) { KenderEntityBatch.reject(); return false; }

        try { model.setupAnim(rawState); }
        catch (Throwable t) { KenderEntityBatch.reject(); return false; }
        afterPose(model, rawState);

        var mc = Minecraft.getInstance();
        var camera = mc.levelRenderer == null ? null : mc.levelRenderer.levelRenderState.cameraRenderState;
        Matrix4f transform = KenderEntityBatch.originRelative(poseStack.last().pose(), camera, MATRIX.get());
        Hooks hooks = hooks(model, null);
        boolean ok = KenderEntityBatch.submit(model, hooks.name, hooks.bake, texture, renderType, transform,
            light, tint, hooks.bones, hooks.writer, 0, rawState);
        if (ok) {
            KenderEntityBatch.ensurePass(collector, poseStack, renderType, texture);
        }
        return ok;
    }

    // a block entity model (chest, bed, sign, bell...) is the same ModelPart tree, only its uvs point into a
    // sprite of the block atlas. the uvs go through the sprite once at bake, so one mesh per model + sprite.
    // the hooks are made once per model (+ sprite): a fresh name string and two capturing lambdas per submit
    // were garbage for every chest in every frame
    private record SpriteMesh(Model<?> model, UvMapping sprite) {}
    private static final class Hooks {
        final Object key;
        final String name;
        final int bones;
        final java.util.function.Supplier<float[]> bake;
        final KenderEntityBatch.BoneWriter writer;
        Hooks(Model<?> model, UvMapping sprite) {
            ModelPart root = model.root();
            this.key = sprite == null ? model : new SpriteMesh(model, sprite);
            this.name = model.getClass().getName() + (sprite == null ? "" : "@sprite");
            this.bones = boneCount(root);
            this.bake = () -> bake(root, sprite);
            this.writer = out -> appendBones(root, out);
        }
    }
    private static final java.util.Map<Model<?>, Hooks> HOOKS = new java.util.IdentityHashMap<>();
    private static final java.util.Map<Model<?>, java.util.Map<UvMapping, Hooks>> SPRITE_HOOKS = new java.util.IdentityHashMap<>();

    private static synchronized Hooks hooks(Model<?> model, UvMapping sprite) {
        if (sprite == null) return HOOKS.computeIfAbsent(model, m -> new Hooks(m, null));
        return SPRITE_HOOKS.computeIfAbsent(model, m -> new java.util.IdentityHashMap<>())
            .computeIfAbsent(sprite, sp -> new Hooks(model, sp));
    }

    @SuppressWarnings({"rawtypes", "unchecked"})
    public static boolean submitBlockEntity(Model model, Object rawState, PoseStack poseStack,
                                            OrderedSubmitNodeCollector collector, Identifier texture,
                                            RenderType renderType, int light, int tint, UvMapping sprite) {
        if (rawState instanceof EntityRenderState || sprite == null || model == null
                || !KenderEntityBatch.worldCollector(collector)) { KenderEntityBatch.reject(); return false; }
        try { model.setupAnim(rawState); }
        catch (Throwable t) { KenderEntityBatch.reject(); return false; }

        var mc = Minecraft.getInstance();
        var camera = mc.levelRenderer == null ? null : mc.levelRenderer.levelRenderState.cameraRenderState;
        Matrix4f transform = KenderEntityBatch.originRelative(poseStack.last().pose(), camera, MATRIX.get());
        Hooks hooks = hooks(model, sprite);
        boolean ok = KenderEntityBatch.submit(hooks.key, hooks.name, hooks.bake, texture, renderType, transform,
            light, tint, hooks.bones, hooks.writer, 0, null);
        if (ok) KenderEntityBatch.ensurePass(collector, poseStack, renderType, texture);
        return ok;
    }

    @SuppressWarnings({"rawtypes", "unchecked"})
    public static boolean submitLayer(Model model, Object rawState, PoseStack poseStack,
                                      OrderedSubmitNodeCollector collector, Identifier texture,
                                      RenderType renderType, int light, int tint, int order,
                                      float uOffset, float vOffset) {
        if (!(rawState instanceof EntityRenderState) || model == null
                || !KenderEntityBatch.hasGpuState(rawState)
                || !KenderEntityBatch.worldCollector(collector)) { KenderEntityBatch.reject(); return false; }

        var mc = Minecraft.getInstance();
        var camera = mc.levelRenderer == null ? null : mc.levelRenderer.levelRenderState.cameraRenderState;
        Matrix4f transform = KenderEntityBatch.originRelative(poseStack.last().pose(), camera, MATRIX.get());
        boolean shared = KenderEntityBatch.submitSharedLayer(rawState, model,
            model.getClass().getName() + "#layer" + order, () -> bake(model.root()), texture,
            renderType, transform, light, tint, order, uOffset, vOffset);
        if (shared) {
            KenderEntityBatch.ensurePass(collector, poseStack, renderType, texture);
            return true;
        }

        try { model.setupAnim(rawState); }
        catch (Throwable t) { KenderEntityBatch.reject(); return false; }
        afterPose(model, rawState);
        Hooks hooks = hooks(model, null);
        boolean ok = KenderEntityBatch.submit(model, hooks.name + "#layer" + order, hooks.bake, texture, renderType,
            transform, light, tint, hooks.bones, hooks.writer, order, null, uOffset, vOffset);
        if (ok) KenderEntityBatch.ensurePass(collector, poseStack, renderType, texture);
        return ok;
    }

    private static float[] bake(ModelPart root) {
        return bake(root, null);
    }

    private static float[] bake(ModelPart root, UvMapping sprite) {
        FloatArrayList out = new FloatArrayList();
        bakePart(root, out, new int[]{0}, sprite);
        return out.toFloatArray();
    }

    private static void bakePart(ModelPart part, FloatArrayList out, int[] ordinal, UvMapping sprite) {
        int bone = ordinal[0]++;
        ModelPartAccessor access = (ModelPartAccessor)(Object)part;
        for (ModelPart.Cube cube : access.koperlib$cubes()) {
            for (ModelPart.Polygon polygon : cube.polygons) {
                float nx = polygon.normal().x(), ny = polygon.normal().y(), nz = polygon.normal().z();
                for (ModelPart.Vertex vertex : polygon.vertices()) {
                    out.add(vertex.worldX()); out.add(vertex.worldY()); out.add(vertex.worldZ());
                    if (sprite == null) { out.add(vertex.u()); out.add(vertex.v()); }
                    else { out.add(sprite.getU(vertex.u())); out.add(sprite.getV(vertex.v())); }
                    out.add(nx); out.add(ny); out.add(nz); out.add(bone);
                }
            }
        }
        for (ModelPart child : access.koperlib$children().values()) bakePart(child, out, ordinal, sprite);
    }

    // bones go up every frame for every instance, so this path must not allocate: ModelPart.translateAndRotate
    // makes a Quaternionf per rotated part and PoseStack a Pose per push. at ~100k chests that was gigabytes a
    // minute and the GC pauses were the owner's stutter while moving (2026-12-17). the part tree is flattened
    // once per model, in the same pre-order bakePart walks, and the matrices are reused
    private record Skeleton(ModelPart[] parts, int[] parent) {}
    private static final java.util.Map<ModelPart, Skeleton> SKELETONS = new java.util.IdentityHashMap<>();
    private static Matrix4f[] boneStack = new Matrix4f[0];
    private static boolean[] hiddenStack = new boolean[0];
    private static final org.joml.Quaternionf ROT = new org.joml.Quaternionf();

    private static synchronized Skeleton skeleton(ModelPart root) {
        Skeleton known = SKELETONS.get(root);
        if (known != null) return known;
        java.util.List<ModelPart> parts = new java.util.ArrayList<>();
        it.unimi.dsi.fastutil.ints.IntArrayList parent = new it.unimi.dsi.fastutil.ints.IntArrayList();
        flatten(root, -1, parts, parent);
        Skeleton made = new Skeleton(parts.toArray(new ModelPart[0]), parent.toIntArray());
        SKELETONS.put(root, made);
        return made;
    }

    private static void flatten(ModelPart part, int parentIndex, java.util.List<ModelPart> parts,
                                it.unimi.dsi.fastutil.ints.IntArrayList parent) {
        int index = parts.size();
        parts.add(part);
        parent.add(parentIndex);
        for (ModelPart child : ((ModelPartAccessor)(Object)part).koperlib$children().values())
            flatten(child, index, parts, parent);
    }

    static int boneCount(ModelPart root) { return skeleton(root).parts.length; }

    private static synchronized void appendBones(ModelPart root, FloatArrayList out) {
        Skeleton skeleton = skeleton(root);
        ModelPart[] parts = skeleton.parts;
        int n = parts.length;
        if (boneStack.length < n) {
            Matrix4f[] grown = java.util.Arrays.copyOf(boneStack, n);
            for (int i = boneStack.length; i < n; i++) grown[i] = new Matrix4f();
            boneStack = grown;
            hiddenStack = new boolean[n];
        }
        int base = out.size();
        int need = base + n * 16;
        // size() alone grows to the exact length: a fresh copy of the whole frame's bones per chest
        if (out.elements().length < need) out.ensureCapacity(Math.max(need, out.elements().length * 2));
        out.size(need);
        float[] dst = out.elements();
        for (int i = 0; i < n; i++) {
            ModelPart part = parts[i];
            int up = skeleton.parent[i];
            Matrix4f m = boneStack[i];
            if (up < 0) m.identity(); else m.set(boneStack[up]);
            // ModelPart.translateAndRotate, step for step
            m.translate(part.x / 16f, part.y / 16f, part.z / 16f);
            if (part.xRot != 0f || part.yRot != 0f || part.zRot != 0f)
                m.rotate(ROT.rotationZYX(part.zRot, part.yRot, part.xRot));
            if (part.xScale != 1f || part.yScale != 1f || part.zScale != 1f)
                m.scale(part.xScale, part.yScale, part.zScale);
            boolean hidden = (up >= 0 && hiddenStack[up]) || !part.visible;
            hiddenStack[i] = hidden;
            int at = base + i * 16;
            if (hidden || part.skipDraw) java.util.Arrays.fill(dst, at, at + 16, 0f);
            else m.get(dst, at);
        }
    }
}

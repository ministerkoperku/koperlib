package com.koper.koper_lib.kfx.deep;

import com.koper.koper_lib.coremod.KoperCore;
import com.koper.koper_lib.kfx.render.KfxQuality;
import com.mojang.blaze3d.buffers.Std140Builder;
import com.mojang.blaze3d.pipeline.RenderTarget;
import com.mojang.blaze3d.pipeline.TextureTarget;
import com.mojang.blaze3d.platform.NativeImage;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.systems.TimerQuery;
import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.commands.RenderPass;
import com.mojang.renderpearl.api.commands.RenderPassDescriptor;
import com.mojang.renderpearl.api.pipeline.BindGroupLayout;
import com.mojang.renderpearl.api.pipeline.BlendFunction;
import com.mojang.renderpearl.api.pipeline.ColorTargetState;
import com.mojang.renderpearl.api.pipeline.CompiledRenderPipeline;
import com.mojang.renderpearl.api.pipeline.PrimitiveTopology;
import com.mojang.renderpearl.api.pipeline.RenderPipeline;
import com.mojang.renderpearl.api.pipeline.UniformType;
import com.mojang.renderpearl.api.textures.FilterMode;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.renderer.BindGroupLayouts;
import net.minecraft.client.renderer.MappableRingBuffer;
import net.minecraft.client.renderer.state.level.LevelRenderState;
import net.minecraft.client.renderer.texture.DynamicTexture;
import net.minecraft.core.BlockPos;
import net.minecraft.resources.Identifier;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.phys.Vec3;
import org.joml.Matrix4f;
import org.joml.Vector4f;
import org.joml.Vector4fc;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.SplittableRandom;

// Draws every KfxVolume and KfxStage quad of the frame after the level's own passes.
// Volumes are marched at reduced resolution against the scene depth into an HDR target, the bright
// part is blurred into a glow, and one full resolution pass puts it over the scene together with the
// bending of the background and the light on nearby blocks. Textured quads go into the same HDR picture at
// full resolution, and what effects do to the screen comes last. A frame without any of it does no GPU work.
public final class KfxDeepRenderer {
    // Volumes drawn at once; the farthest ones for their size go first when there are more.
    public static final int MAX_VOLUMES = 80;
    static final int VOLUME_BYTES = 11 * 16;
    private static final int UBO_BYTES = 64 + 5 * 16 + MAX_VOLUMES * VOLUME_BYTES;
    private static final Identifier NOISE = Identifier.fromNamespaceAndPath("koper_lib", "kfx/deep_noise");
    private static final int NOISE_SIZE = 256;

    private static final class Entry {
        KfxVolume v;
        double ox, oy, oz;
        float cx, cy, cz, distance, weight;
        final float[] box = new float[6];
    }

    private static final List<Entry> FRAME = new ArrayList<>();
    // one pipeline per volume shader, the built-in one under BUILT_IN. a null value is one that failed to compile
    private static final Map<Identifier, RenderPipeline> SHADERS = new HashMap<>();
    private static final Identifier BUILT_IN = id("core/kfx_deep_volume");
    private static RenderPipeline shrinkPipeline, blurXPipeline, blurYPipeline, compositePipeline;
    private static RenderPipeline spritePipeline, screenPipeline;
    private static RenderTarget sceneCopy, volumes, bend, bloomA, bloomB, sprites;
    private static final KfxStage STAGE = new KfxStage();
    private static MappableRingBuffer quads;
    private static float shake;
    private static MappableRingBuffer ubo;
    private static boolean broken, noiseReady;
    // -Dkoperlib.kfx.timer=true, off otherwise: a query pool is not free
    private static final boolean TIMED = Boolean.getBoolean("koperlib.kfx.timer");
    private static TimerQuery timer;

    // GPU milliseconds of the volume passes, averaged over the last timed frames; 0 when not timed.
    public static double gpuMillis() {
        return timer == null ? 0 : timer.get() / 1.0e6;
    }

    private KfxDeepRenderer() {}
    public static void begin(LevelRenderState state) {
        FRAME.clear();
        STAGE.begin(state.cameraRenderState.viewRotationMatrix);
        shake = 0;
    }

    // How far effects shake the view now, in degrees, after the player's own setting for such effects.
    public static float shake() {
        return shake;
    }

    // The place for the quads and screen effects of an effect whose space starts at a world position.
    public static KfxStage stage(LevelRenderState state, double ox, double oy, double oz) {
        Vec3 cam = state.cameraRenderState.pos;
        STAGE.origin(ox - cam.x, oy - cam.y, oz - cam.z);
        ClientLevel level = Minecraft.getInstance().level;
        if (level != null) {
            BlockPos at = BlockPos.containing(ox, oy + 0.5, oz);
            float block = level.getBrightness(LightLayer.BLOCK, at) / 15.0f, day = Math.clamp(1 - level.getSkyDarken() / 11.0f, 0, 1);
            float sky = level.getBrightness(LightLayer.SKY, at) / 15.0f * (0.2f + 0.8f * day);
            STAGE.worldR = Math.clamp(sky * (0.7f + 0.3f * day) + block, 0.05f, 1);
            STAGE.worldG = Math.clamp(sky * (0.8f + 0.2f * day) + block * 0.85f, 0.05f, 1);
            STAGE.worldB = Math.clamp(sky + block * 0.65f, 0.06f, 1);
        }
        return STAGE;
    }

    // Adds one volume whose coordinates are relative to a world position.
    public static void add(KfxVolume v, double ox, double oy, double oz) {
        if (!v.drawable()) return;
        Entry e = new Entry();
        e.v = v;
        e.ox = ox; e.oy = oy; e.oz = oz;
        FRAME.add(e);
    }

    // Draws what was added since #begin. Must run on the render thread with no render pass open.
    public static void render(LevelRenderState state) {
        Minecraft mc = Minecraft.getInstance();
        if (mc.level == null || broken) return;
        shake = STAGE.shake * mc.options.screenEffectScale().get().floatValue();
        if (mc.options.hideLightningFlash().get()) STAGE.flash = STAGE.impact = 0;
        if (FRAME.isEmpty() && !STAGE.hasQuads() && !STAGE.hasScreen()) return;
        try {
            RenderTarget main = mc.gameRenderer.mainRenderTarget();
            if (main.getDepthTextureView() == null) return;
            List<Entry> visible = select(state);
            if (visible.isEmpty() && !STAGE.hasQuads() && !STAGE.hasScreen()) return;
            KfxQuality quality = KfxQuality.configured();
            int scale = quality == KfxQuality.LOW ? 3 : 2;
            prepare(mc, main, scale);
            upload(mc.level, state, visible, scale, quality);
            if (TIMED && timer == null) timer = new TimerQuery();
            boolean time = TIMED && timer.getStatus() == TimerQuery.Status.NOT_RECORDING;
            if (time) timer.beginProfile();
            draw(mc, main, visible);
            if (time) timer.endProfile();
        } catch (RuntimeException error) {
            broken = true;
            KoperCore.LOGGER.error("[KFX] deep effects do not work: the volume pass failed and is off until restart", error);
        } finally {
            FRAME.clear();
        }
    }

    private static List<Entry> select(LevelRenderState state) {
        Vec3 cam = state.cameraRenderState.pos;
        List<Entry> out = new ArrayList<>();
        for (Entry e : FRAME) {
            e.cx = (float)(e.ox + e.v.x - cam.x);
            e.cy = (float)(e.oy + e.v.y - cam.y);
            e.cz = (float)(e.oz + e.v.z - cam.z);
            e.v.bounds(e.box);
            float mx = e.cx + (e.box[0] + e.box[3]) * 0.5f, my = e.cy + (e.box[1] + e.box[4]) * 0.5f,
                mz = e.cz + (e.box[2] + e.box[5]) * 0.5f;
            e.distance = (float)Math.sqrt(mx * mx + my * my + mz * mz);
            float reach = Math.max(Math.max(e.box[3] - e.box[0], e.box[4] - e.box[1]), e.box[5] - e.box[2]);
            // under a couple of pixels there is nothing to see
            if (e.distance > reach * 400) continue;
            // the light can reach the screen while the fire itself is behind the camera
            float glow = e.v.lightPower > 0 ? e.v.lightReach : 0;
            var box = new net.minecraft.world.phys.AABB(e.box[0] - glow, e.box[1] - glow, e.box[2] - glow,
                e.box[3] + glow, e.box[4] + glow, e.box[5] + glow).move(e.ox + e.v.x, e.oy + e.v.y, e.oz + e.v.z);
            if (!state.cameraRenderState.cullFrustum.isVisible(box)) continue;
            e.weight = reach / (e.distance + 1);
            out.add(e);
        }
        if (out.size() > MAX_VOLUMES) {
            out.sort((a, b) -> Float.compare(b.weight, a.weight));
            out.subList(MAX_VOLUMES, out.size()).clear();
        }
        // far ones first, each is blended over the last
        out.sort((a, b) -> Float.compare(b.distance, a.distance));
        return out;
    }

    private static void prepare(Minecraft mc, RenderTarget main, int scale) {
        if (compositePipeline == null) buildPipelines();
        if (ubo == null) ubo = new MappableRingBuffer(() -> "KFX deep volumes",
            GpuBuffer.USAGE_UNIFORM | GpuBuffer.USAGE_MAP_WRITE, UBO_BYTES);
        if (!noiseReady) {
            mc.getTextureManager().register(NOISE, new DynamicTexture(() -> "kfx/deep_noise", noise()));
            noiseReady = true;
        }
        int w = Math.max(1, (main.width + scale - 1) / scale), h = Math.max(1, (main.height + scale - 1) / scale);
        sprites = fit(sprites, "KFX sprites", main.width, main.height, GpuFormat.RGBA16_FLOAT);
        sceneCopy = fit(sceneCopy, "KFX scene copy", main.width, main.height, GpuFormat.RGBA8_UNORM);
        volumes = fit(volumes, "KFX volumes", w, h, GpuFormat.RGBA16_FLOAT);
        bend = fit(bend, "KFX refraction", w, h, GpuFormat.RGBA16_FLOAT);
        int bw = Math.max(1, w / 4), bh = Math.max(1, h / 4);
        bloomA = fit(bloomA, "KFX glow A", bw, bh, GpuFormat.RGBA16_FLOAT);
        bloomB = fit(bloomB, "KFX glow B", bw, bh, GpuFormat.RGBA16_FLOAT);
    }

    private static RenderTarget fit(RenderTarget target, String label, int w, int h, GpuFormat format) {
        if (target == null) return new TextureTarget(label, w, h, format, null);
        if (target.width != w || target.height != h) target.resize(w, h);
        return target;
    }

    // red is value noise, green the same noise one z slice up; see noise() in the shader
    private static NativeImage noise() {
        int n = NOISE_SIZE;
        byte[] value = new byte[n * n];
        SplittableRandom random = new SplittableRandom(0x4B4658);
        for (int i = 0; i < value.length; i++) value[i] = (byte)random.nextInt(256);
        NativeImage image = new NativeImage(n, n, false);
        for (int y = 0; y < n; y++) for (int x = 0; x < n; x++) {
            int here = value[y * n + x] & 255;
            int above = value[((y + 239) & (n - 1)) * n + ((x + 37) & (n - 1))] & 255;
            image.setPixel(x, y, 0xFF000000 | here << 16 | above << 8);
        }
        return image;
    }

    private static void upload(ClientLevel level, LevelRenderState state, List<Entry> list, int scale, KfxQuality quality) {
        float sun = state.skyRenderState.sunAngle, dark = level.getSkyDarken();
        float sx = -(float)Math.sin(sun), sy = (float)Math.cos(sun);
        // the moon stands opposite the sun and is what lights smoke at night
        if (sy < 0) { sx = -sx; sy = -sy; }
        // both graze the horizon at the switch; never let light come from under the ground
        float sz = 0.25f, sl = (float)Math.sqrt(sx * sx + (sy + 0.15f) * (sy + 0.15f) + sz * sz);
        float steps = switch (quality) { case LOW -> 24; case MEDIUM -> 38; case HIGH -> 56; };
        float day = Math.clamp(1 - dark / 11.0f, 0.0f, 1.0f);

        try (var view = ubo.currentBuffer().map(false, true)) {
            Std140Builder b = Std140Builder.intoBuffer(view.data());
            b.putMat4f(new Matrix4f(state.cameraRenderState.viewRotationMatrix));
            b.putVec4(sx / sl, (sy + 0.15f) / sl, sz / sl, steps);
            b.putVec4(list.size(), scale, quality == KfxQuality.LOW ? 0.25f : 0.40f, 0);
            screen(b, state);
            BlockPos.MutableBlockPos at = new BlockPos.MutableBlockPos();
            for (Entry e : list) {
                KfxVolume v = e.v;
                at.set(e.ox + v.x + v.ax * v.length * 0.5, e.oy + v.y + v.ay * v.length * 0.5 + 0.5, e.oz + v.z + v.az * v.length * 0.5);
                float sky = level.getBrightness(LightLayer.SKY, at) / 15.0f, block = level.getBrightness(LightLayer.BLOCK, at) / 15.0f;
                block *= block;
                float sunlight = sky * (0.10f + 0.60f * day), air = sky * (0.10f + 0.30f * day) + 0.02f;
                b.putVec4(e.cx, e.cy, e.cz, v.kind == KfxVolume.Kind.CUSTOM ? -1 : v.kind.ordinal());
                b.putVec4(v.ax, v.ay, v.az, v.length);
                b.putVec4(v.radius, v.time, Math.clamp(v.life, 0.0f, 1.0f), v.seed);
                rgb(b, v.color, 1, Math.clamp(v.fade, 0.0f, 1.0f));
                rgb(b, v.hot, 1, v.emission);
                b.putVec4(v.turbulence, v.density, v.speed, v.refraction);
                // the night sky is blue, day light only slightly
                b.putVec4(air * (0.55f + 0.37f * day) + block * 0.55f, air * (0.62f + 0.38f * day) + block * 0.42f,
                    air * 1.12f + block * 0.27f, sunlight * (0.35f + 0.65f * day));
                rgb(b, v.lightColor, v.lightPower * v.fade, v.lightPower > 0 ? v.lightReach : 0);
                b.putVec4(e.cx + e.box[0], e.cy + e.box[1], e.cz + e.box[2], v.variant);
                b.putVec4(e.cx + e.box[3], e.cy + e.box[4], e.cz + e.box[5], v.shape == KfxVolume.Shape.BALL ? 1 : 0);
                b.putVec4(v.params[0], v.params[1], v.params[2], v.params[3]);
            }
        }
    }

    private static void screen(Std140Builder b, LevelRenderState state) {
        b.putVec4(STAGE.flashR, STAGE.flashG, STAGE.flashB, STAGE.flash);
        b.putVec4(STAGE.impact, STAGE.aberration, STAGE.blur, 0);
        Vector4f at = new Vector4f(STAGE.blurX, STAGE.blurY, STAGE.blurZ, 1).mul(state.cameraRenderState.viewRotationMatrix)
            .mul(state.cameraRenderState.projectionMatrix);
        // the source may be behind the viewer, the picture then pulls from its middle
        if (at.w > 0.05f) b.putVec4(Math.clamp(at.x / at.w * 0.5f + 0.5f, -0.2f, 1.2f), Math.clamp(at.y / at.w * 0.5f + 0.5f, -0.2f, 1.2f), 0, 0);
        else b.putVec4(0.5f, 0.5f, 0, 0);
    }

    private static void rgb(Std140Builder b, int argb, float mul, float w) {
        b.putVec4(((argb >> 16) & 255) / 255.0f * mul, ((argb >> 8) & 255) / 255.0f * mul, (argb & 255) / 255.0f * mul, w);
    }

    private static void draw(Minecraft mc, RenderTarget main, List<Entry> list) {
        var encoder = RenderSystem.getDevice().createCommandEncoder();
        var nearest = RenderSystem.getSamplerCache().getClampToEdge(FilterMode.NEAREST);
        var linear = RenderSystem.getSamplerCache().getClampToEdge(FilterMode.LINEAR);
        var tiled = RenderSystem.getSamplerCache().getRepeat(FilterMode.LINEAR);
        GpuTextureView depth = main.getDepthTextureView();
        Optional<Vector4fc> clear = Optional.of(new Vector4f(0, 0, 0, 0));

        try (RenderPass pass = encoder.createRenderPass(RenderPassDescriptor.builder(() -> "KFX volumes")
                .withColorAttachment(volumes.getColorTextureView(), clear)
                .withColorAttachment(bend.getColorTextureView(), clear).build())) {
            RenderSystem.bindDefaultUniforms(pass);
            pass.setUniform("KfxDeep", ubo.currentBuffer());
            pass.setUniform("SceneDepth", depth, nearest);
            pass.setUniform("NoiseTex", mc.getTextureManager().getTexture(NOISE).getTextureView(), tiled);
            // neighbours with the same shader go in one draw, the order stays far to near
            for (int from = 0, to; from < list.size(); from = to) {
                Identifier shader = shaderOf(list.get(from));
                for (to = from + 1; to < list.size() && shader.equals(shaderOf(list.get(to))); ) to++;
                CompiledRenderPipeline pipeline = volumePipeline(shader);
                if (pipeline == null) continue;
                pass.setPipeline(pipeline);
                pass.draw((to - from) * 6, 1, from * 6, 0);
            }
        }
        drawSprites(mc, encoder, depth, clear, nearest, tiled);
        try (RenderPass pass = encoder.createRenderPass(() -> "KFX glow shrink", bloomA.getColorTextureView(), Optional.empty())) {
            pass.setPipeline(RenderSystem.getCompiledPipeline(shrinkPipeline));
            pass.setUniform("InSampler", volumes.getColorTextureView(), linear);
            pass.setUniform("Sprites", sprites.getColorTextureView(), linear);
            pass.draw(3, 1, 0, 0);
        }
        blit(blurXPipeline, "KFX glow blur x", bloomA, bloomB);
        blit(blurYPipeline, "KFX glow blur y", bloomB, bloomA);

        sceneCopy.copyColorFrom(main);
        try (RenderPass pass = encoder.createRenderPass(() -> "KFX composite", main.getColorTextureView(), Optional.empty())) {
            pass.setPipeline(RenderSystem.getCompiledPipeline(compositePipeline));
            RenderSystem.bindDefaultUniforms(pass);
            pass.setUniform("KfxDeep", ubo.currentBuffer());
            pass.setUniform("SceneColor", sceneCopy.getColorTextureView(), linear);
            pass.setUniform("SceneDepth", depth, nearest);
            pass.setUniform("VolumeColor", volumes.getColorTextureView(), nearest);
            pass.setUniform("VolumeBend", bend.getColorTextureView(), nearest);
            pass.setUniform("Sprites", sprites.getColorTextureView(), nearest);
            pass.setUniform("VolumeBloom", bloomA.getColorTextureView(), linear);
            pass.draw(3, 1, 0, 0);
        }
        if (STAGE.hasScreen()) {
            sceneCopy.copyColorFrom(main);
            try (RenderPass pass = encoder.createRenderPass(() -> "KFX screen", main.getColorTextureView(), Optional.empty())) {
                pass.setPipeline(RenderSystem.getCompiledPipeline(screenPipeline));
                pass.setUniform("KfxDeep", ubo.currentBuffer());
                pass.setUniform("SceneColor", sceneCopy.getColorTextureView(), linear);
                pass.draw(3, 1, 0, 0);
            }
        }
        ubo.rotate();
    }

    private static void drawSprites(Minecraft mc, com.mojang.renderpearl.api.commands.CommandEncoder encoder, GpuTextureView depth,
                                    Optional<Vector4fc> clear, com.mojang.renderpearl.api.textures.GpuSampler nearest,
                                    com.mojang.renderpearl.api.textures.GpuSampler tiled) {
        var data = STAGE.finish();
        if (STAGE.hasQuads()) {
            if (quads == null) quads = new MappableRingBuffer(() -> "KFX quads", GpuBuffer.USAGE_VERTEX | GpuBuffer.USAGE_MAP_WRITE,
                KfxStage.MAX_QUADS * KfxStage.QUAD_BYTES);
            try (var view = quads.currentBuffer().map(false, true)) {
                view.data().put(data);
            }
        }
        // the first use of a texture uploads it, and that can not happen inside a pass
        List<GpuTextureView> textures = new ArrayList<>();
        for (KfxStage.Run run : STAGE.runs) textures.add(mc.getTextureManager().getTexture(run.texture()).getTextureView());
        try (RenderPass pass = encoder.createRenderPass(() -> "KFX sprites", sprites.getColorTextureView(), clear)) {
            if (!STAGE.hasQuads()) return;
            pass.setPipeline(RenderSystem.getCompiledPipeline(spritePipeline));
            RenderSystem.bindDefaultUniforms(pass);
            pass.setUniform("KfxDeep", ubo.currentBuffer());
            pass.setUniform("SceneDepth", depth, nearest);
            pass.setUniform("NoiseTex", mc.getTextureManager().getTexture(NOISE).getTextureView(), tiled);
            pass.setVertexBuffer(0, quads.currentBuffer().slice());
            for (int i = 0; i < textures.size(); i++) {
                KfxStage.Run run = STAGE.runs.get(i);
                pass.setUniform("Sprite", textures.get(i), tiled);
                pass.draw(run.count() * 6, 1, run.first() * 6, 0);
            }
        }
        if (STAGE.hasQuads()) quads.rotate();
    }

    private static Identifier shaderOf(Entry e) {
        return e.v.shader == null ? BUILT_IN : e.v.shader;
    }

    // a shader that does not compile costs its own effect and one log line, never the frame
    private static CompiledRenderPipeline volumePipeline(Identifier shader) {
        if (SHADERS.containsKey(shader) && SHADERS.get(shader) == null) return null;
        RenderPipeline pipeline = SHADERS.computeIfAbsent(shader, KfxDeepRenderer::buildVolumePipeline);
        CompiledRenderPipeline compiled = null;
        RuntimeException cause = null;
        try {
            compiled = RenderSystem.getCompiledPipelineNullable(pipeline);
        } catch (RuntimeException error) {
            cause = error;
        }
        if (compiled == null) {
            SHADERS.put(shader, null);
            KoperCore.LOGGER.error("[KFX] volume shader {} does not compile, its effects do not draw. file: assets/{}/shaders/{}.fsh",
                shader, shader.getNamespace(), shader.getPath(), cause);
        }
        return compiled;
    }

    // Forgets compiled volume shaders, so edited ones are read again and broken ones get another try.
    public static void reload() {
        SHADERS.clear();
        broken = false;
    }

    private static void blit(RenderPipeline pipeline, String label, RenderTarget from, RenderTarget to) {
        try (RenderPass pass = RenderSystem.getDevice().createCommandEncoder()
                .createRenderPass(() -> label, to.getColorTextureView(), Optional.empty())) {
            pass.setPipeline(RenderSystem.getCompiledPipeline(pipeline));
            pass.setUniform("InSampler", from.getColorTextureView(), RenderSystem.getSamplerCache().getClampToEdge(FilterMode.LINEAR));
            pass.draw(3, 1, 0, 0);
        }
    }

    private static Identifier id(String path) {
        return Identifier.fromNamespaceAndPath("koper_lib", path);
    }

    private static BindGroupLayout inputs(String... samplers) {
        var b = BindGroupLayout.builder().withUniform("KfxDeep", UniformType.UNIFORM_BUFFER);
        for (String s : samplers) b.withUniform(s, UniformType.COMBINED_IMAGE_SAMPLER);
        return b.build();
    }

    private static RenderPipeline buildVolumePipeline(Identifier shader) {
        return RenderPipeline.builder()
            .withLocation(id("pipeline/kfx_volume/" + shader.getNamespace() + "/" + shader.getPath()))
            .withVertexShader(id("core/kfx_deep_volume")).withFragmentShader(shader)
            .withBindGroupLayout(BindGroupLayouts.PROJECTION).withBindGroupLayout(inputs("SceneDepth", "NoiseTex"))
            .withPrimitiveTopology(PrimitiveTopology.TRIANGLES).withCull(false)
            // both targets have to share one blend; the refraction one writes alpha 0, which turns it into a plain sum
            .withColorTargetStates(0, 1, () -> new ColorTargetState(Optional.of(BlendFunction.TRANSLUCENT_PREMULTIPLIED_ALPHA),
                GpuFormat.RGBA16_FLOAT, ColorTargetState.WRITE_ALL))
            .build();
    }

    private static void buildPipelines() {
        ColorTargetState hdr = new ColorTargetState(Optional.empty(), GpuFormat.RGBA16_FLOAT, ColorTargetState.WRITE_ALL);
        shrinkPipeline = RenderPipeline.builder().withLocation(id("pipeline/kfx_deep_shrink"))
            .withVertexShader("core/screenquad").withFragmentShader(id("core/kfx_deep_blur")).withShaderDefine("SHRINK")
            .withBindGroupLayout(BindGroupLayout.builder().withUniform("InSampler", UniformType.COMBINED_IMAGE_SAMPLER)
                .withUniform("Sprites", UniformType.COMBINED_IMAGE_SAMPLER).build())
            .withPrimitiveTopology(PrimitiveTopology.TRIANGLES).withCull(false).withColorTargetState(hdr).build();
        spritePipeline = RenderPipeline.builder().withLocation(id("pipeline/kfx_sprite"))
            .withVertexShader(id("core/kfx_sprite")).withFragmentShader(id("core/kfx_sprite"))
            .withBindGroupLayout(BindGroupLayouts.PROJECTION).withBindGroupLayout(inputs("SceneDepth", "NoiseTex", "Sprite"))
            .withVertexBinding(0, com.mojang.blaze3d.vertex.DefaultVertexFormat.PARTICLE)
            .withPrimitiveTopology(PrimitiveTopology.TRIANGLES).withCull(false)
            .withColorTargetState(new ColorTargetState(Optional.of(BlendFunction.TRANSLUCENT_PREMULTIPLIED_ALPHA),
                GpuFormat.RGBA16_FLOAT, ColorTargetState.WRITE_ALL)).build();
        screenPipeline = RenderPipeline.builder().withLocation(id("pipeline/kfx_screen"))
            .withVertexShader("core/screenquad").withFragmentShader(id("core/kfx_screen"))
            .withBindGroupLayout(inputs("SceneColor")).withPrimitiveTopology(PrimitiveTopology.TRIANGLES).withCull(false)
            .withColorTargetState(new ColorTargetState(Optional.empty(), GpuFormat.RGBA8_UNORM, ColorTargetState.WRITE_COLOR)).build();
        blurXPipeline = blur("blur_x", hdr).withShaderDefine("BLUR_X", 1.0f).withShaderDefine("BLUR_Y", 0.0f).build();
        blurYPipeline = blur("blur_y", hdr).withShaderDefine("BLUR_X", 0.0f).withShaderDefine("BLUR_Y", 1.0f).build();
        compositePipeline = RenderPipeline.builder().withLocation(id("pipeline/kfx_deep_composite"))
            .withVertexShader(id("core/kfx_deep_composite")).withFragmentShader(id("core/kfx_deep_composite"))
            .withBindGroupLayout(BindGroupLayouts.PROJECTION)
            .withBindGroupLayout(inputs("SceneColor", "SceneDepth", "VolumeColor", "VolumeBend", "VolumeBloom", "Sprites"))
            .withPrimitiveTopology(PrimitiveTopology.TRIANGLES).withCull(false)
            .withColorTargetState(new ColorTargetState(Optional.empty(), GpuFormat.RGBA8_UNORM, ColorTargetState.WRITE_COLOR))
            .build();
    }

    private static RenderPipeline.Builder blur(String name, ColorTargetState target) {
        return RenderPipeline.builder().withLocation(id("pipeline/kfx_deep_" + name))
            .withVertexShader("core/screenquad").withFragmentShader(id("core/kfx_deep_blur"))
            .withBindGroupLayout(BindGroupLayouts.IN_SAMPLER)
            .withPrimitiveTopology(PrimitiveTopology.TRIANGLES).withCull(false).withColorTargetState(target);
    }
}

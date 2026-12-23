package com.koper.koper_lib.compat.greenmarine;

import com.koper.greenmarine.api.external.ExternalRenderers;
import com.koper.greenmarine.api.render.BlockMaterials;
import com.koper.koper_lib.kender.KenderClientState;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.chunk.ChunkSectionLayer;
import net.minecraft.client.resources.model.geometry.BakedQuad;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.block.state.BlockState;
import org.joml.Matrix3f;
import org.joml.Quaternionf;
import org.joml.Vector3f;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Khysics side of the GreenMarine bridge: every kontraption is one ray mesh in its own local space,
 * placed each frame at the pose Kender draws it at. It then casts RT sun shadows, shows up in RT
 * reflections and contributes GI exactly like terrain. Loaded only when GreenMarine is installed.
 */
public final class KhysicsGreenMarine {
    private record Built(ExternalRenderers.RayMesh mesh, int signature) {}

    private static final Map<Long, Built> MESHES = new HashMap<>();
    private static final Matrix3f BASIS = new Matrix3f();
    private static final Quaternionf ROT = new Quaternionf();
    private static final java.util.Set<Long> SEEN = new java.util.HashSet<>();
    private static long frames;

    private KhysicsGreenMarine() {}

    public static void install() {
        if (ExternalRenderers.API_VERSION != 1) return;
        ExternalRenderers.registerRayGeometry("koper_lib:kontraptions", KhysicsGreenMarine::instances);
        com.koper.koper_lib.coremod.KoperCore.LOGGER.info("[Khysics/GreenMarine] kontraption ray geometry bridge installed");
    }

    private static void instances(ExternalRenderers.RayFrame frame, ExternalRenderers.RayInstances out) {
        if (!ExternalRenderers.rayGeometryAvailable()) return;
        long now = System.nanoTime();
        boolean checkShapes = frames++ % 10 == 0;
        int rebuiltThisFrame = 0;
        SEEN.clear();
        for (KenderClientState.KontraRenderData k : KenderClientState.all()) {
            SEEN.add(k.id);
            float[] p = KenderClientState.renderPos(k, now);
            float[] r = KenderClientState.renderRot(k, now);
            if (p == null || r == null) continue;
            Built built = MESHES.get(k.id);
            if (built == null || checkShapes) {
                int signature = signature(k);
                // one rebuild per frame: a fleet changing at once spreads over a few frames instead of a hitch
                if ((built == null || built.signature != signature) && rebuiltThisFrame++ == 0) {
                    ExternalRenderers.RayMesh mesh = build(k,p,r);
                    if (built != null && built.mesh()!=null) built.mesh().close();
                    built = new Built(mesh, signature);
                    MESHES.put(k.id, built);
                }
            }
            if (built == null || built.mesh() == null) continue;
            BASIS.set(ROT.set(r[0], r[1], r[2], r[3]));
            if (!out.add(built.mesh(), p[0], p[1], p[2], BASIS)) break;
        }
        if (MESHES.size() > SEEN.size()) {
            MESHES.entrySet().removeIf(e -> {
                if (SEEN.contains(e.getKey())) return false;
                if (e.getValue().mesh() != null) e.getValue().mesh().close();
                return true;
            });
        }
    }

    // Local attachments own micro geometry even when the container state never changes.
    private static int signature(KenderClientState.KontraRenderData k) {
        int h = k.states.length;
        for (int i = 0; i < k.states.length; i++) {
            h = h * 31 + System.identityHashCode(k.states[i]);
            h = h * 31 + k.renderMasks[i];
        }
        h=h*31+java.util.Arrays.hashCode(k.offsets);
        h=h*31+java.util.Arrays.hashCode(k.locals);
        h=h*31+k.localData.hashCode();
        return h;
    }

    private static ExternalRenderers.RayMesh build(KenderClientState.KontraRenderData k,float[] position,float[] rotation) {
        var mc = Minecraft.getInstance();
        List<float[]> triangles = new ArrayList<>();
        RandomSource rng = RandomSource.create(42);
        List<net.minecraft.client.renderer.block.dispatch.BlockStateModelPart> parts = new ArrayList<>();
        var orientation=new Quaternionf(rotation[0],rotation[1],rotation[2],rotation[3]);var worldOffset=new Vector3f();
        for (int i = 0; i < k.states.length && triangles.size() < ExternalRenderers.MAX_MESH_TRIANGLES / 2; i++) {
            BlockState state = k.states[i];
            if (state == null || state.isAir()) continue;
            float ox = k.offsets[i * 3] - .5f, oy = k.offsets[i * 3 + 1] - .5f, oz = k.offsets[i * 3 + 2] - .5f;
            var local=new BlockPos(k.locals[i*3],k.locals[i*3+1],k.locals[i*3+2]);
            orientation.transform(worldOffset.set(k.offsets[i*3],k.offsets[i*3+1],k.offsets[i*3+2]));
            var worldPosition=BlockPos.containing(position[0]+worldOffset.x,position[1]+worldOffset.y,position[2]+worldOffset.z);
            var custom=KhysicsBlockRayModels.parts(mc.level,k,i);
            if(custom==null) {
                capture(triangles,parts,rng,state,worldPosition,ox,oy,oz,1,KhysicsRayGeometry.faceMask(63,k.renderMasks[i],0,0,0,1),false);
            } else for(var piece:custom) {
                int mask=KhysicsRayGeometry.faceMask(piece.faceMask(),k.renderMasks[i],piece.x(),piece.y(),piece.z(),piece.scale());
                var offset=piece.material().getOffset(k.toGrid(local));
                capture(triangles,parts,rng,piece.material(),worldPosition,ox+piece.x()+(float)offset.x*piece.scale(),
                    oy+piece.y()+(float)offset.y*piece.scale(),oz+piece.z()+(float)offset.z*piece.scale(),piece.scale(),mask,true);
            }
        }
        if (triangles.isEmpty()) return null;
        ByteBuffer buf = ByteBuffer.allocateDirect(triangles.size() * ExternalRenderers.TRIANGLE_BYTES).order(ByteOrder.nativeOrder());
        for (float[] t : triangles) for (float f : t) buf.putFloat(f);
        buf.flip();
        return ExternalRenderers.createMesh(buf);
    }

    private static void capture(List<float[]> triangles,List<net.minecraft.client.renderer.block.dispatch.BlockStateModelPart> parts,
                                RandomSource rng,BlockState state,BlockPos tintPosition,float ox,float oy,float oz,float scale,int mask,boolean filterUnculled) {
        if(state.isAir() || filterUnculled && mask==0)return;
        var surface=BlockMaterials.forBlock(BuiltInRegistries.BLOCK.getKey(state.getBlock()).toString());
        parts.clear();rng.setSeed(42);
        try {Minecraft.getInstance().getModelManager().getBlockStateModelSet().get(state).collectParts(rng,parts);}
        catch(RuntimeException|LinkageError unsupported) {return;}
        for(var part:parts) {
            emit(triangles,part.getQuads(null),state,tintPosition,ox,oy,oz,scale,state.getLightEmission(),surface.sunlightTransmission(),filterUnculled?mask:63);
            for(var direction:Direction.values())if((mask&1<<direction.ordinal())!=0)
                emit(triangles,part.getQuads(direction),state,tintPosition,ox,oy,oz,scale,state.getLightEmission(),surface.sunlightTransmission(),mask);
        }
    }

    private static void emit(List<float[]> out, List<BakedQuad> quads, BlockState state,
                             BlockPos tintPosition,float ox, float oy, float oz,float scale, float emission, float transmission,int faceMask) {
        for (BakedQuad quad : quads) {
            if((faceMask&1<<quad.direction().ordinal())==0)continue;
            if(out.size()+2>ExternalRenderers.MAX_MESH_TRIANGLES)break;
            var info = quad.materialInfo();
            float mode = info.layer() == ChunkSectionLayer.SOLID ? ExternalRenderers.SURFACE_OPAQUE : ExternalRenderers.SURFACE_CUTOUT;
            int colour=0xffffff;
            if (info.tintIndex() >= 0) {
                try {
                    var tint = Minecraft.getInstance().getBlockColors().getTintSource(state, info.tintIndex());
                    if (tint != null && Minecraft.getInstance().level != null) {
                        colour=tint.colorInWorld(state, Minecraft.getInstance().level, tintPosition);
                    }
                } catch (Throwable ignored) {}
            }
            float light=Math.max(emission,info.lightEmission());
            out.add(KhysicsRayGeometry.triangle(quad,0,1,2,ox,oy,oz,scale,mode,light,colour,transmission));
            out.add(KhysicsRayGeometry.triangle(quad,0,2,3,ox,oy,oz,scale,mode,light,colour,transmission));
        }
    }
}

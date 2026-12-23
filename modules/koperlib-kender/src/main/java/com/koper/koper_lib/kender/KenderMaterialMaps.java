package com.koper.koper_lib.kender;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.api.textures.GpuTexture;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import com.mojang.renderpearl.backend.vulkan.VulkanGpuTextureView;
import net.minecraft.resources.Identifier;
import java.nio.ByteBuffer;
import java.util.HashMap;
import java.util.Map;
import java.util.HashSet;
import java.util.Set;

/** Optional material data provider; the base renderer never links GreenMarine types. Render thread only. */
public final class KenderMaterialMaps {
    public interface Provider {
        long revision();
        /** RGBA8 roughness, reflection, emission, class byte (zero class leaves the mesh material). */
        ByteBuffer resolve(Identifier texture,int width,int height);
    }
    private record Albedo(Identifier id,GpuTextureView view) {}
    private record Material(GpuTexture texture,GpuTextureView view) {
        void close() {if(view!=null)view.close();if(texture!=null)texture.close();}
    }
    private static final Map<Long,Albedo> ALBEDOS=new HashMap<>();
    private static final Map<Long,Material> MAPS=new HashMap<>();
    private static final Set<Long> DIRTY=new HashSet<>();
    private static final long MAX_MAP_BYTES=32L*1024*1024;
    private static long mapBytes;
    private static Provider provider;
    private static long revision=Long.MIN_VALUE;
    private static boolean reportedFailure;
    private KenderMaterialMaps() {}

    public static void provider(Provider value) {if(provider!=value)retire();provider=value;revision=Long.MIN_VALUE;}
    static void track(long handle,Identifier id,GpuTextureView view) {
        if(provider==null || handle==0 || id==null)return;
        var previous=ALBEDOS.put(handle,new Albedo(id,view));
        if(previous!=null && (!previous.id().equals(id) || previous.view().isClosed() || previous.view().texture().isClosed())) {
            // A reused Vulkan handle must not carry the old texture's material into a draw.
            KenderBridge.geoSetTextureMaterial(handle,0);DIRTY.add(handle);
        }
    }
    /** Invoked before GreenMarine opens its capture pass; texture uploads are illegal inside it. */
    public static void prepare() {
        if(provider==null)return;
        long next=provider.revision();
        if(next!=revision) {retire();revision=next;reportedFailure=false;}
        for(long handle:DIRTY)detach(handle);DIRTY.clear();
        for(var iterator=ALBEDOS.entrySet().iterator();iterator.hasNext();) {
            var entry=iterator.next();var view=entry.getValue().view();
            if(view.isClosed() || view.texture().isClosed()) {detach(entry.getKey());iterator.remove();}
        }
        for(var entry:ALBEDOS.entrySet()) {
            long handle=entry.getKey();if(MAPS.containsKey(handle))continue;
            var albedo=entry.getValue();GpuTexture texture=null;GpuTextureView view=null;
            try {
                int w=albedo.view().getWidth(0),h=albedo.view().getHeight(0);
                var pixels=provider.resolve(albedo.id(),w,h);
                if(pixels!=null) {
                    if(pixels.remaining()!=Math.multiplyExact(Math.multiplyExact(w,h),4))throw new IllegalArgumentException("Material map dimensions mismatch");
                    long bytes=(long)w*h*4;
                    if(mapBytes+bytes>MAX_MAP_BYTES)throw new IllegalArgumentException("Kender material GPU budget exceeded (32 MiB)");
                    var device=RenderSystem.getDevice();
                    texture=device.createTexture("Kender material "+albedo.id(),GpuTexture.USAGE_TEXTURE_BINDING|GpuTexture.USAGE_COPY_DST,GpuFormat.RGBA8_UNORM,w,h,1,1);
                    view=device.createTextureView(texture);
                    device.createCommandEncoder().writeToTexture(texture,pixels.duplicate(),0,0,0,0,w,h);
                    if(!(view instanceof VulkanGpuTextureView nativeView) || KenderBridge.geoSetTextureMaterial(handle,nativeView.vkImageView())!=0)
                        throw new IllegalStateException("Kender native rejected addon material view");
                    mapBytes+=bytes;
                }
                MAPS.put(handle,new Material(texture,view));
            } catch(RuntimeException|LinkageError failure) {
                var partial=new Material(texture,view);RenderSystem.queueFencedTask(partial::close);
                MAPS.put(handle,new Material(null,null));
                if(!reportedFailure) {
                    reportedFailure=true;
                    com.koper.koper_lib.coremod.KoperCore.LOGGER.warn("[Kender] material addon upload failed; keeping mesh defaults: {}",failure.toString());
                }
            }
        }
    }
    private static void detach(long handle) {
        KenderBridge.geoSetTextureMaterial(handle,0);
        var material=MAPS.remove(handle);
        if(material!=null && material.texture()!=null) {
            mapBytes-=(long)material.texture().getWidth(0)*material.texture().getHeight(0)*4;
            RenderSystem.queueFencedTask(material::close);
        }
    }
    private static void retire() {
        KenderBridge.geoSetTextureMaterial(0,0);
        for(var material:MAPS.values())if(material.texture()!=null)RenderSystem.queueFencedTask(material::close);
        MAPS.clear();mapBytes=0;DIRTY.clear();
    }
    static void reset() {retire();ALBEDOS.clear();revision=Long.MIN_VALUE;}
}

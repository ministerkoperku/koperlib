package com.koper.koper_lib.kender;

import com.mojang.renderpearl.api.textures.GpuTexture;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import net.minecraft.resources.Identifier;
import org.junit.jupiter.api.*;
import java.lang.reflect.Proxy;
import java.nio.ByteBuffer;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;
import static org.junit.jupiter.api.Assertions.*;

class KenderMaterialMapsTest {
    @AfterEach void reset() {KenderMaterialMaps.reset();KenderMaterialMaps.provider(null);}
    private List<String> queries() {
        var names=new ArrayList<String>();
        KenderMaterialMaps.provider(new KenderMaterialMaps.Provider() {
            public long revision() {return 1;}
            public ByteBuffer resolve(Identifier texture,int width,int height) {names.add(texture.toString());return null;}
        });
        return names;
    }
    @Test void reusedHandleForDifferentTextureMustResolveTheNewMaterials() {
        var names=queries();
        KenderMaterialMaps.track(7,Identifier.parse("test:first"),view(new AtomicBoolean()));
        KenderMaterialMaps.prepare();
        KenderMaterialMaps.track(7,Identifier.parse("test:second"),view(new AtomicBoolean()));
        KenderMaterialMaps.prepare();
        assertEquals(List.of("test:first","test:second"),names);
    }
    @Test void destroyedViewCannotLeaveNegativeCacheOnAReusedHandle() {
        var names=queries();var closed=new AtomicBoolean();
        KenderMaterialMaps.track(7,Identifier.parse("test:screen"),view(closed));
        KenderMaterialMaps.prepare();closed.set(true);KenderMaterialMaps.prepare();
        KenderMaterialMaps.track(7,Identifier.parse("test:screen"),view(new AtomicBoolean()));
        KenderMaterialMaps.prepare();
        assertEquals(List.of("test:screen","test:screen"),names);
    }
    private GpuTextureView view(AtomicBoolean closed) {
        var texture=(GpuTexture)Proxy.newProxyInstance(getClass().getClassLoader(),new Class<?>[]{GpuTexture.class},
            (proxy,method,args)-> {if(method.getName().equals("isClosed"))return closed.get();throw new UnsupportedOperationException(method.getName());});
        return new GpuTextureView() {
            public boolean isClosed(){return closed.get();}public GpuTexture texture(){return texture;}
            public int baseMipLevel(){return 0;}public int mipLevels(){return 1;}
            public int getWidth(int mip){return 16;}public int getHeight(int mip){return 16;}
            public void close(){closed.set(true);}
        };
    }
}

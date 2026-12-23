package com.koper.koper_lib.compat.greenmarine;

import com.koper.koper_lib.kender.KenderClientState;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.client.resources.model.geometry.BakedQuad;
import org.joml.Vector3f;
import org.junit.jupiter.api.*;
import static org.junit.jupiter.api.Assertions.*;

class KhysicsGreenMarineGeometryTest {
    @BeforeAll static void bootstrap() {net.minecraft.SharedConstants.tryDetectVersion();net.minecraft.server.Bootstrap.bootStrap();}

    private static KenderClientState.KontraRenderData body() throws Exception {
        var ctor=KenderClientState.KontraRenderData.class.getDeclaredConstructor(long.class,float[].class,float[].class,float[].class,int[].class,int[].class,CompoundTag[].class);
        ctor.setAccessible(true);
        return ctor.newInstance(23L,new float[]{0,0,0},new float[]{0,0,0,1},new float[]{.125f,.5f,-.25f},
            new int[]{Block.getId(Blocks.STONE.defaultBlockState())},new int[]{12000,-8,45000},new CompoundTag[0]);
    }

    @Test void localAttachmentEditRebuildsMeshWithoutAStateOrMaskChange() throws Exception {
        var body=body();
        var signature=KhysicsGreenMarine.class.getDeclaredMethod("signature",KenderClientState.KontraRenderData.class);signature.setAccessible(true);
        var data=new CompoundTag();data.putInt("piece_material",1);body.localData.put(new BlockPos(12000,-8,45000),data);
        int before=(int)signature.invoke(null,body);
        data.putInt("piece_material",2);
        assertNotEquals(before,(int)signature.invoke(null,body),"local data edits must retire the old container mesh");
        int edited=(int)signature.invoke(null,body);body.offsets[0]+=.25f;
        assertNotEquals(edited,(int)signature.invoke(null,body),"floating-origin rebases must update local vertices");
    }

    @Test void quarterAndHalfPartsKeepActualLocalBoundsAndMaterialPayload() throws Exception {
        var type=Class.forName("com.koper.koper_lib.compat.greenmarine.KhysicsRayGeometry");
        var triangle=type.getDeclaredMethod("triangle",BakedQuad.class,int.class,int.class,int.class,float.class,float.class,float.class,float.class,float.class,float.class,int.class,float.class);
        triangle.setAccessible(true);
        var quad=new BakedQuad(new Vector3f(0,0,0),new Vector3f(1,0,0),new Vector3f(1,1,0),new Vector3f(0,1,0),0,0,0,0,Direction.NORTH,null);
        float[] quarter=(float[])triangle.invoke(null,quad,0,1,2,-.375f,.25f,-.5f,.25f,1f,14f,0x4080ff,.5f);
        assertEquals(-.375f,quarter[0]);assertEquals(-.125f,quarter[4]);assertEquals(.5f,quarter[9]);
        assertEquals(-.5f,quarter[10]);assertEquals(24,quarter.length);
        assertEquals(1,quarter[18]);assertEquals(14,quarter[19]);assertEquals(64/255f,quarter[20]);assertEquals(128/255f,quarter[21]);assertEquals(1,quarter[22]);assertEquals(.5f,quarter[23]);
        float[] half=(float[])triangle.invoke(null,quad,0,1,2,0f,-.5f,.125f,.5f,0f,0f,0xffffff,0f);
        assertEquals(.5f,half[4]);assertEquals(0f,half[9]);assertEquals(.125f,half[10]);
    }

    @Test void neighbourMasksAffectOnlyFacesOnTheParentCellBoundary() throws Exception {
        var type=Class.forName("com.koper.koper_lib.compat.greenmarine.KhysicsRayGeometry");
        var mask=type.getDeclaredMethod("faceMask",int.class,byte.class,float.class,float.class,float.class,float.class);mask.setAccessible(true);
        assertEquals(63,mask.invoke(null,63,(byte)0,.25f,.25f,.25f,.25f));
        assertEquals(63 & ~(1<<Direction.WEST.ordinal()),mask.invoke(null,63,(byte)0,0f,.25f,.25f,.25f));
        assertEquals(1<<Direction.EAST.ordinal(),mask.invoke(null,63,(byte)1,0f,0f,0f,1f));
        assertEquals(1<<Direction.UP.ordinal(),mask.invoke(null,1<<Direction.UP.ordinal(),(byte)63,.25f,.25f,.25f,.25f));
    }

    @Test void reflectedProviderPreservesLocalPayloadMaterialAndDeliberateEmptyGeometry() throws Exception {
        // GreenMarine only has this API since 0.9; the bridge skips it on an older jar, and so does this
        Class<?> api=null;
        try {api=Class.forName("com.koper.greenmarine.api.render.BlockRayModels");} catch(ClassNotFoundException old) {}
        Assumptions.assumeTrue(api!=null,"the GreenMarine jar on the test classpath has no BlockRayModels");
        var provider=Class.forName(api.getName()+"$Provider");var part=Class.forName(api.getName()+"$Part");
        var body=body();var local=new BlockPos(12000,-8,45000);var logical=body.toGrid(local);
        var data=new CompoundTag();data.putInt("revision",7);body.localData.put(local,data);
        var material=Blocks.GLOWSTONE.defaultBlockState();var container=Blocks.BARRIER.defaultBlockState();
        body.states[0]=container;
        var piece=part.getDeclaredConstructor(net.minecraft.world.level.block.state.BlockState.class,float.class,float.class,float.class,float.class,int.class)
            .newInstance(material,.75f,.25f,0f,.25f,1<<Direction.UP.ordinal());
        var result=new java.util.concurrent.atomic.AtomicReference<java.util.List<?>>(java.util.List.of(piece));
        var implementation=java.lang.reflect.Proxy.newProxyInstance(provider.getClassLoader(),new Class<?>[]{provider},(proxy,method,args)->{
            var context=args[0];
            assertSame(data,context.getClass().getMethod("localData").invoke(context));
            assertEquals(logical,context.getClass().getMethod("position").invoke(context));
            return result.get();
        });
        var registration=(AutoCloseable)api.getMethod("register",String.class,java.util.function.Predicate.class,provider)
            .invoke(null,"test:khysics_micro",(java.util.function.Predicate<net.minecraft.world.level.block.state.BlockState>)s->s==container,implementation);
        try {
            var fromBody=KhysicsBlockRayModels.class.getDeclaredMethod("parts",net.minecraft.client.multiplayer.ClientLevel.class,KenderClientState.KontraRenderData.class,int.class);
            fromBody.setAccessible(true);
            @SuppressWarnings("unchecked") var decoded=(java.util.List<KhysicsBlockRayModels.Part>)fromBody.invoke(null,null,body,0);
            assertEquals(1,decoded.size());assertSame(material,decoded.getFirst().material());
            assertEquals(.75f,decoded.getFirst().x());assertEquals(.25f,decoded.getFirst().scale());assertEquals(1<<Direction.UP.ordinal(),decoded.getFirst().faceMask());
            result.set(java.util.List.of());assertTrue(((java.util.List<?>)fromBody.invoke(null,null,body,0)).isEmpty());
            assertNull(KhysicsBlockRayModels.parts(null,logical,Blocks.STONE.defaultBlockState(),data));
        } finally {registration.close();}
    }

    @Test void olderGreenMarineWithoutCustomPartsKeepsOrdinaryGeometry() throws Exception {
        String helper=KhysicsBlockRayModels.class.getName();
        var loader=new ClassLoader(getClass().getClassLoader()) {
            @Override protected Class<?> loadClass(String name,boolean resolve) throws ClassNotFoundException {
                if(name.equals("com.koper.greenmarine.api.render.BlockRayModels"))throw new ClassNotFoundException(name);
                if(!name.startsWith(helper))return super.loadClass(name,resolve);
                var loaded=findLoadedClass(name);
                if(loaded==null)try(var input=getParent().getResourceAsStream(name.replace('.','/')+".class")) {
                    if(input==null)throw new ClassNotFoundException(name);byte[] bytes=input.readAllBytes();loaded=defineClass(name,bytes,0,bytes.length);
                }catch(java.io.IOException error){throw new ClassNotFoundException(name,error);}
                if(resolve)resolveClass(loaded);return loaded;
            }
        };
        var type=Class.forName(helper,true,loader);
        var parts=type.getDeclaredMethod("parts",net.minecraft.client.multiplayer.ClientLevel.class,BlockPos.class,net.minecraft.world.level.block.state.BlockState.class,CompoundTag.class);
        parts.setAccessible(true);assertNull(parts.invoke(null,null,BlockPos.ZERO,Blocks.STONE.defaultBlockState(),null));
    }

    @Test void actualEmitterKeepsQuadEmissionAndFiltersUnculledFaces() throws Exception {
        var info=new BakedQuad.MaterialInfo(null,net.minecraft.client.renderer.chunk.ChunkSectionLayer.SOLID,null,null,null,-1,null,12);
        var quad=new BakedQuad(new Vector3f(0,0,0),new Vector3f(1,0,0),new Vector3f(1,1,0),new Vector3f(0,1,0),0,0,0,0,Direction.NORTH,info);
        var emit=KhysicsGreenMarine.class.getDeclaredMethod("emit",java.util.List.class,java.util.List.class,net.minecraft.world.level.block.state.BlockState.class,
            BlockPos.class,float.class,float.class,float.class,float.class,float.class,float.class,int.class);emit.setAccessible(true);
        var triangles=new java.util.ArrayList<float[]>();
        emit.invoke(null,triangles,java.util.List.of(quad),Blocks.STONE.defaultBlockState(),BlockPos.ZERO,-.5f,0f,0f,.25f,7f,.6f,1<<Direction.NORTH.ordinal());
        assertEquals(2,triangles.size());assertEquals(12f,triangles.getFirst()[19]);assertEquals(.6f,triangles.getFirst()[23]);
        assertEquals(-.25f,triangles.getFirst()[4]);
        emit.invoke(null,triangles,java.util.List.of(quad),Blocks.STONE.defaultBlockState(),BlockPos.ZERO,-.5f,0f,0f,.25f,7f,.6f,1<<Direction.SOUTH.ordinal());
        assertEquals(2,triangles.size(),"untyped quad lists must still respect custom part face masks");
    }
}

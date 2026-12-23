package com.koper.koper_lib.compat.greenmarine;

import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.world.level.block.state.BlockState;
import com.koper.koper_lib.kender.KenderClientState;
import java.lang.reflect.*;
import java.util.*;

/** The optional extension is reflected so older GreenMarine installations retain ordinary meshes. */
final class KhysicsBlockRayModels {
    record Part(BlockState material,float x,float y,float z,float scale,int faceMask) {}
    private static final Method PARTS=findParts();
    private record Accessors(Method material,Method x,Method y,Method z,Method scale,Method faceMask) {}
    private static final ClassValue<Accessors> ACCESSORS=new ClassValue<>() {
        @Override protected Accessors computeValue(Class<?> type) {
            try {return new Accessors(type.getMethod("material"),type.getMethod("x"),type.getMethod("y"),type.getMethod("z"),type.getMethod("scale"),type.getMethod("faceMask"));}
            catch(NoSuchMethodException error){throw new IllegalStateException("Unsupported GreenMarine ray part",error);}
        }
    };
    private KhysicsBlockRayModels() {}
    private static Method findParts() {
        try {
            return Class.forName("com.koper.greenmarine.api.render.BlockRayModels",false,KhysicsBlockRayModels.class.getClassLoader())
                .getMethod("parts",ClientLevel.class,BlockPos.class,BlockState.class,CompoundTag.class);
        } catch(ClassNotFoundException|NoSuchMethodException absent) {return null;}
    }
    static List<Part> parts(ClientLevel level,KenderClientState.KontraRenderData body,int index) {
        var local=new BlockPos(body.locals[index*3],body.locals[index*3+1],body.locals[index*3+2]);
        return parts(level,body.toGrid(local),body.states[index],body.localData.get(local));
    }
    static List<Part> parts(ClientLevel level,BlockPos position,BlockState state,CompoundTag data) {
        if(PARTS==null)return null;
        try {
            var supplied=(List<?>)PARTS.invoke(null,level,position,state,data);
            if(supplied==null)return null;
            var result=new ArrayList<Part>(supplied.size());
            for(var value:supplied) {
                var a=ACCESSORS.get(value.getClass());
                result.add(new Part((BlockState)a.material.invoke(value),((Number)a.x.invoke(value)).floatValue(),((Number)a.y.invoke(value)).floatValue(),
                    ((Number)a.z.invoke(value)).floatValue(),((Number)a.scale.invoke(value)).floatValue(),((Number)a.faceMask.invoke(value)).intValue()));
            }
            return result;
        } catch(ReflectiveOperationException error) {throw new IllegalStateException("Cannot read GreenMarine custom ray geometry",error);}
    }
}

package com.koper.koper_lib.compat.greenmarine;

import net.minecraft.client.resources.model.geometry.BakedQuad;
import net.minecraft.client.model.geom.builders.UVPair;
import net.minecraft.core.Direction;

final class KhysicsRayGeometry {
    private KhysicsRayGeometry() {}

    static int faceMask(int pieceMask,byte bodyMask,float x,float y,float z,float scale) {
        int result=pieceMask;
        for(var direction:Direction.values()) {
            boolean boundary=switch(direction) {
                case WEST->Math.abs(x)<1e-5f;case EAST->Math.abs(x+scale-1)<1e-5f;
                case DOWN->Math.abs(y)<1e-5f;case UP->Math.abs(y+scale-1)<1e-5f;
                case NORTH->Math.abs(z)<1e-5f;case SOUTH->Math.abs(z+scale-1)<1e-5f;
            };
            int bit=switch(direction) {case EAST->0;case WEST->1;case UP->2;case DOWN->3;case SOUTH->4;case NORTH->5;};
            if(boundary && (bodyMask&1<<bit)==0)result&=~(1<<direction.ordinal());
        }
        return result;
    }

    static float[] triangle(BakedQuad quad,int a,int b,int c,float ox,float oy,float oz,float scale,
                            float mode,float emission,int tint,float transmission) {
        float[] t=new float[24];int at=0;
        for(int vertex:new int[]{a,b,c}) {
            var p=quad.position(vertex);t[at++]=p.x()*scale+ox;t[at++]=p.y()*scale+oy;t[at++]=p.z()*scale+oz;t[at++]=0;
        }
        long uva=quad.packedUV(a),uvb=quad.packedUV(b),uvc=quad.packedUV(c);
        t[12]=UVPair.unpackU(uva);t[13]=UVPair.unpackV(uva);t[14]=UVPair.unpackU(uvb);t[15]=UVPair.unpackV(uvb);t[16]=UVPair.unpackU(uvc);t[17]=UVPair.unpackV(uvc);
        t[18]=mode;t[19]=emission;t[20]=(tint>>16&255)/255f;t[21]=(tint>>8&255)/255f;t[22]=(tint&255)/255f;t[23]=transmission;
        return t;
    }
}

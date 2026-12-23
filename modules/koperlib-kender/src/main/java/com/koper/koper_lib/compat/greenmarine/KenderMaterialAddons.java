package com.koper.koper_lib.compat.greenmarine;

import com.koper.greenmarine.api.material.MaterialAddons;
import com.koper.koper_lib.kender.KenderMaterialMaps;
import net.minecraft.resources.Identifier;
import java.nio.ByteBuffer;

/** Loaded separately so GreenMarine releases predating the material API keep the old bridge. */
final class KenderMaterialAddons {
    static void install() throws ClassNotFoundException {
        KenderMaterialAddons.class.getClassLoader().loadClass("com.koper.greenmarine.api.material.MaterialAddons");
        if(MaterialAddons.API_VERSION!=1)return;
        KenderMaterialMaps.provider(new KenderMaterialMaps.Provider() {
            public long revision() {return MaterialAddons.generation();}
            public ByteBuffer resolve(Identifier texture,int width,int height) {
                return MaterialAddons.resolve(texture.toString(),MaterialAddons.activePackId(),width,height)
                    .map(MaterialAddons.Compiled::pixels).orElse(null);
            }
        });
    }
}

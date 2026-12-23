package com.koper.koper_lib.kender;

import net.fabricmc.loader.api.FabricLoader;

// the Create/Flywheel backend mixins target Create Fly classes; without Create they must not apply at all
public class KenderMixinPlugin extends com.koper.koper_lib.coremod.KoperMixinKrzykacz {
    private boolean createLoaded;

    @Override
    public void onLoad(String mixinPackage) {
        super.onLoad(mixinPackage);
        createLoaded = FabricLoader.getInstance().isModLoaded("create");
    }

    @Override
    public boolean shouldApplyMixin(String targetClassName, String mixinClassName) {
        if (mixinClassName.endsWith("CreateFlyKenderMixin")) return createLoaded;
        if (mixinClassName.contains("Flywheel")) return createLoaded;
        return true;
    }
}

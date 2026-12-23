package com.koper.koper_lib.kfx;

import com.google.gson.JsonParser;
import com.koper.koper_lib.kfx.deep.KfxDeepAsset;
import com.koper.koper_lib.kfx.deep.KfxDeepRenderer;
import com.koper.koper_lib.kfx.fx.KfxFx;
import com.koper.koper_lib.kfx.fx.KfxFxBook;
import net.fabricmc.fabric.api.resource.ResourceManagerHelper;
import net.fabricmc.fabric.api.resource.SimpleSynchronousResourceReloadListener;
import net.minecraft.resources.Identifier;
import net.minecraft.server.packs.PackType;
import net.minecraft.server.packs.resources.ResourceManager;

import java.util.HashMap;
import java.util.Map;

// reads kfx_effects/*.json from every resource pack. F3+T while an effect plays shows the edited version
final class KfxDeepReload implements SimpleSynchronousResourceReloadListener {
    private static final String FOLDER = "kfx_effects";

    static void init() {
        ResourceManagerHelper.get(PackType.CLIENT_RESOURCES).registerReloadListener(new KfxDeepReload());
    }

    @Override
    public Identifier getFabricId() {
        return Identifier.fromNamespaceAndPath("koper_lib", "kfx_effects");
    }

    @Override
    public void onResourceManagerReload(ResourceManager manager) {
        Map<String, KfxFx.Factory> effects = new HashMap<>();
        manager.listResources(FOLDER, id -> id.getPath().endsWith(".json")).forEach((file, resource) -> {
            String path = file.getPath().substring(FOLDER.length() + 1, file.getPath().length() - ".json".length());
            try (var reader = resource.openAsReader()) {
                effects.put(file.getNamespace() + ":" + path, KfxDeepAsset.parse(JsonParser.parseReader(reader).getAsJsonObject()));
            } catch (java.io.IOException | RuntimeException error) {
                com.koper.koper_lib.coremod.KoperCore.LOGGER.error("[KFX] effect file {} from {} is not loaded: {}",
                    file, resource.sourcePackId(), error.getMessage());
            }
        });
        KfxFxBook.assets(effects);
        KfxDeepRenderer.reload();
        KfxFxHost.reload();
    }
}

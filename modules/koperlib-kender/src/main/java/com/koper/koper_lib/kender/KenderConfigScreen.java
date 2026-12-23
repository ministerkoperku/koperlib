package com.koper.koper_lib.kender;

import com.koper.koper_lib.api.config.KoperConfigOptions;
import com.koper.koper_lib.api.config.client.KoperConfigScreen;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.gui.screens.Screen;

import java.util.List;

// Kender's own settings: what draws, and what draws Create. Works without Khysics installed.
public final class KenderConfigScreen {
    private static KoperConfigOptions<KenderConfig> options;

    private KenderConfigScreen() {}

    static void register() {
        KoperConfigScreen.offer("Kender...", false, "kenderconfig", KenderConfigScreen::open);
    }

    public static Screen open(Screen parent) {
        return new KoperConfigScreen(parent, "Kender settings", null, options());
    }

    static KoperConfigOptions<KenderConfig> options() {
        if (options != null) return options;
        var o = new KoperConfigOptions<>(KenderConfig.class, KenderConfig::get, KenderConfig::new, KenderConfig::save);
        o.group("Drawing");
        o.choice("rendering", "Renderer", List.of("koperlib", "vanilla"),
            "koperlib draws models, bodies and Create parts on Kender's Vulkan path. vanilla uses Minecraft's own. Switches at once, so you can compare the two in the same spot.")
            .after(() -> { if (FabricLoader.getInstance().isModLoaded("create")) com.koper.koper_lib.compat.create.KenderFlywheelCompat.rendererChanged(); });
        o.toggle("kenderEntityRender", "Kender draws entities", "Off: entities with Kodel models go back to the vanilla path.");
        o.toggle("kenderBlockEntities", "Kender draws block entities (experimental)", "Chests, beds, bells and signs in GPU batches. Turn off to compare, or if block entities look wrong.");
        o.toggle("kenderShadowCast", "Cast shadows", "Kender's geometry casts into shader pack shadows.");
        o.toggle("kenderShaderCompat", "Shader pack compatibility", "On: with a shader pack, hand blocks back to Minecraft's own path.")
            .when(KoperConfigOptions.RESTART);
        o.number("kenderBlockCullDistance", "Model block draw distance", 0, 100_000, "Blocks with Kodel models are drawn up to this many blocks away. 0 = no limit.");

        o.group("Create");
        boolean create = FabricLoader.getInstance().isModLoaded("create");
        o.choice("createRender", "What draws Create parts", List.of("auto", "kender", "flywheel", "off"),
            "auto picks Kender on a Vulkan device it shares, flywheel keeps Create's own renderer, off draws them the vanilla way. Same as /cr.")
            .lockedBy(() -> create ? null : "Create is not installed.")
            .after(() -> { if (create) com.koper.koper_lib.compat.create.KenderFlywheelCompat.choose(KenderConfig.get().createRender); });
        options = o;
        return o;
    }
}

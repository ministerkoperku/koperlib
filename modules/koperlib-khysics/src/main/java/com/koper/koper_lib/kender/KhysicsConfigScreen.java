package com.koper.koper_lib.kender;

import com.koper.koper_lib.api.config.KoperConfigOptions;
import com.koper.koper_lib.api.config.client.KoperConfigScreen;
import com.koper.koper_lib.physics.AeroMode;
import com.koper.koper_lib.physics.KhysicsConfig;
import com.koper.koper_lib.physics.KhysicsConfigOptions;
import com.koper.koper_lib.physics.KoperPhys;
import com.koper.koper_lib.physics.dim.KhysDimensions;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.server.MinecraftServer;

import java.util.function.Consumer;

// every Khysics option. the quick sliders are KhysicsSettingsScreen
public final class KhysicsConfigScreen {
    private static KoperConfigOptions<KhysicsConfig> options;

    private KhysicsConfigScreen() {}

    static void register() {
        KoperConfigScreen.offer("Khysics...", false, "khysicsconfig", KhysicsConfigScreen::open);
    }

    public static Screen open(Screen parent) {
        return new KoperConfigScreen(parent, "Khysics settings", new KoperConfigScreen.Page("Quick setup...", KhysicsSettingsScreen::new), options());
    }

    private static KoperConfigOptions<KhysicsConfig> options() {
        if (options != null) return options;
        options = KhysicsConfigOptions.table();
        options.option("kontraCameraMode").after(() -> KontraRideClient.cameraMode(KhysicsConfig.get().kontraCameraMode));
        options.option("defaultAeroMode").after(() -> onServer(server -> {
            AeroMode mode = AeroMode.parse(KhysicsConfig.get().defaultAeroMode);
            if (mode != null) KoperPhys.setDefaultAeroMode(mode);
        }));
        options.option("propellerReaction").after(() -> onServer(KhysDimensions::applyAll));
        return options;
    }

    private static void onServer(Consumer<MinecraftServer> change) {
        MinecraftServer server = Minecraft.getInstance().getSingleplayerServer();
        if (server != null) server.execute(() -> change.accept(server));
    }
}

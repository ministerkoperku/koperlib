package com.koper.koper_lib.kender;

import com.koper.koper_lib.physics.KhysicsConfig;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.AbstractSliderButton;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.screens.options.VideoSettingsScreen;
import net.minecraft.network.chat.CommonComponents;
import net.minecraft.network.chat.Component;

/**
 * Video Settings → Khysics. Render values apply on the next frame. On a multiplayer client the
 * simulation values only change what this machine would do when it hosts a world.
 */
public final class KhysicsSettingsScreen extends Screen {
    private record Preset(String name, float lodStart, float renderDistance) {}
    private static final Preset[] PRESETS = {
        new Preset("Potato", 24f, 256f),
        new Preset("Low", 64f, 512f),
        new Preset("Medium", 192f, 1024f),
        new Preset("High", 384f, 2048f),
        new Preset("Ultra", 768f, 0f),
    };

    private final Screen parent;

    public KhysicsSettingsScreen(Screen parent) {
        super(Component.literal("Khysics"));
        this.parent = parent;
    }

    public static void register() {
        net.fabricmc.fabric.api.client.screen.v1.ScreenEvents.AFTER_INIT.register((client, screen, width, height) -> {
            if (!(screen instanceof VideoSettingsScreen)) return;
            net.fabricmc.fabric.api.client.screen.v1.Screens.getWidgets(screen).add(Button.builder(
                    Component.literal("Khysics..."), button -> client.gui.setScreen(new KhysicsSettingsScreen(screen)))
                .bounds(width - 86, 6, 80, 20).build());
        });
    }

    // maps the 0..1 of the widget to a value in steps, first stop can mean "off"
    private final class Slider extends AbstractSliderButton {
        private final String label;
        private final float[] stops;
        private final float zeroMeans;
        private final java.util.function.Consumer<Float> write;
        private java.util.function.Function<Float, String> shown;

        Slider(int x, int y, int w, String label, float current, float[] stops, java.util.function.Function<Float, String> shown,
                java.util.function.Consumer<Float> write) {
            this(x, y, w, label, current, stops, write);
            this.shown = shown;
            updateMessage();
        }

        Slider(int x, int y, int w, String label, float current, float[] stops, java.util.function.Consumer<Float> write) {
            super(x, y, w, 20, Component.empty(), 0.0);
            this.label = label;
            this.stops = stops;
            this.zeroMeans = 0f;
            this.write = write;
            int nearest = 0;
            for (int i = 0; i < stops.length; i++)
                if (Math.abs(stops[i] - current) < Math.abs(stops[nearest] - current)) nearest = i;
            this.value = nearest / (double)(stops.length - 1);
            updateMessage();
        }

        private float selected() { return stops[(int)Math.round(value * (stops.length - 1))]; }

        @Override protected void updateMessage() {
            float selected = selected();
            if (shown != null) {
                setMessage(Component.literal(label + ": " + shown.apply(selected)));
                return;
            }
            setMessage(Component.literal(label + ": " + (selected == zeroMeans ? "No limit" : Math.round(selected) + " blocks")));
        }

        @Override protected void applyValue() {
            write.accept(selected());
            KhysicsConfig.save();
        }
    }

    @Override
    protected void init() {
        var cfg = KhysicsConfig.get();
        int width = 310, left = (this.width - width) / 2, y = 32;
        int presetWidth = (width - 4 * PRESETS.length) / PRESETS.length;
        for (int i = 0; i < PRESETS.length; i++) {
            Preset preset = PRESETS[i];
            addRenderableWidget(Button.builder(Component.literal(preset.name), button -> {
                cfg.kontraLodStart = preset.lodStart;
                cfg.kontraRenderDistance = preset.renderDistance;
                KhysicsConfig.save();
                rebuildWidgets();
            }).bounds(left + i * (presetWidth + 5), y, presetWidth, 20).build());
        }
        y += 28;
        addRenderableWidget(new Slider(left, y, width, "Full detail up to", cfg.kontraLodStart,
            new float[] {16, 24, 32, 48, 64, 96, 128, 192, 256, 384, 512, 768}, value -> cfg.kontraLodStart = value));
        y += 24;
        addRenderableWidget(new Slider(left, y, width, "Giant draw distance", cfg.kontraRenderDistance,
            new float[] {0, 128, 192, 256, 384, 512, 768, 1024, 1536, 2048, 3072, 4096}, value -> cfg.kontraRenderDistance = value));
        y += 24;
        addRenderableWidget(new Slider(left, y, width, "Block detail on small builds", cfg.kenderBlockCullDistance,
            new float[] {32, 48, 64, 96, 128, 192, 256, 384, 512}, value -> cfg.kenderBlockCullDistance = value));
        y += 36;
        addRenderableWidget(new Slider(left, y, width, "Simulation distance", cfg.kontraSimulationDistance,
            new float[] {0, 64, 128, 192, 256, 384, 512, 768, 1024, 2048, 4096}, value -> cfg.kontraSimulationDistance = value));
        y += 24;
        addRenderableWidget(new Slider(left, y, width, "Merge colliders from", cfg.kontraHullMinBlocks,
            new float[] {32, 64, 128, 256, 512, 1024, 2048, 4096}, value -> cfg.kontraHullMinBlocks = Math.round(value)));
        y += 36;
        // physical Create trains: 0 on the first slider switches derailing off
        addRenderableWidget(new Slider(left, y, width, "Train derailing", cfg.trainDerailing ? cfg.trainDerailSensitivity : 0f,
            new float[] {0, 0.25f, 0.5f, 0.75f, 1, 1.5f, 2, 3}, value -> value == 0 ? "Off" : "x" + value,
            value -> {
                cfg.trainDerailing = value > 0;
                if (value > 0) cfg.trainDerailSensitivity = value;
            }));
        y += 24;
        addRenderableWidget(new Slider(left, y, width, "Train wreck speed kept", cfg.trainDerailForce,
            new float[] {0, 0.25f, 0.5f, 0.75f, 1, 1.5f, 2}, value -> Math.round(value * 100) + "%", value -> cfg.trainDerailForce = value));
        boolean fromFull = parent instanceof com.koper.koper_lib.api.config.client.KoperConfigScreen;
        if (!fromFull) addRenderableWidget(Button.builder(Component.literal("All settings..."), button -> minecraft.gui.setScreen(KhysicsConfigScreen.open(this)))
            .bounds(this.width / 2 - 102, this.height - 27, 100, 20).build());
        addRenderableWidget(Button.builder(CommonComponents.GUI_DONE, button -> onClose())
            .bounds(fromFull ? this.width / 2 - 100 : this.width / 2 + 2, this.height - 27, fromFull ? 200 : 100, 20).build());
    }

    @Override
    public void onClose() {
        KhysicsConfig.save();
        minecraft.gui.setScreen(parent);
    }

    @Override
    public void extractRenderState(GuiGraphicsExtractor graphics, int mouseX, int mouseY, float a) {
        super.extractRenderState(graphics, mouseX, mouseY, a);
        graphics.centeredText(font, title, this.width / 2, 12, 0xFFFFFFFF);
        graphics.centeredText(font, Component.literal(KontraHull.statsLine()), this.width / 2, this.height - 42, 0xFFA0A0A0);
    }
}

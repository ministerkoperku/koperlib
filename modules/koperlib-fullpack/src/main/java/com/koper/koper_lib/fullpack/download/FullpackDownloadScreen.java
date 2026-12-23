package com.koper.koper_lib.fullpack.download;

import com.koper.koper_lib.network.FullPackSyncPayload.PackEntry;
import net.fabricmc.api.EnvType;
import net.fabricmc.api.Environment;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

// the question before a server's Fullpacks are fetched, and then the progress of the fetch
@Environment(EnvType.CLIENT)
public final class FullpackDownloadScreen extends Screen {
    private final List<PackEntry> packs;
    private final Runnable accept, decline;
    private final boolean asking;
    private final Map<String, int[]> received = new LinkedHashMap<>();

    FullpackDownloadScreen(List<PackEntry> packs, Runnable accept, Runnable decline) {
        this(packs, accept, decline, true);
    }

    private FullpackDownloadScreen(List<PackEntry> packs, Runnable accept, Runnable decline, boolean asking) {
        super(Component.literal(asking ? "This server uses Fullpacks you don't have" : "Downloading Fullpacks"));
        this.packs = packs;
        this.accept = accept;
        this.decline = decline;
        this.asking = asking;
    }

    static FullpackDownloadScreen progress(List<PackEntry> packs) {
        return new FullpackDownloadScreen(packs, () -> {}, () -> {}, false);
    }

    void received(String id, int done, int total) {
        received.put(id, new int[] {done, total});
    }

    @Override
    protected void init() {
        if (!asking) return;
        int y = Math.min(this.height - 32, listTop() + packs.size() * 12 + 110);
        addRenderableWidget(Button.builder(Component.literal("Download and join"), button -> accept.run())
            .bounds(this.width / 2 - 154, y, 150, 20).build());
        addRenderableWidget(Button.builder(Component.literal("Cancel"), button -> decline.run())
            .bounds(this.width / 2 + 4, y, 150, 20).build());
    }

    private int listTop() {
        return Math.max(40, this.height / 2 - 70 - packs.size() * 6);
    }

    @Override
    public boolean shouldCloseOnEsc() {
        return false;
    }

    @Override
    public void extractRenderState(GuiGraphicsExtractor graphics, int mouseX, int mouseY, float a) {
        super.extractRenderState(graphics, mouseX, mouseY, a);
        int center = this.width / 2, y = listTop() - 20;
        graphics.centeredText(font, title, center, y, 0xFFFFFFFF);
        y += 20;
        long bytes = 0;
        for (PackEntry pack : packs) {
            bytes += pack.bytes();
            String line = pack.name() + (pack.version().isBlank() ? "" : " " + pack.version()) + "  ·  " + size(pack.bytes());
            int[] got = received.get(pack.id());
            if (!asking) line += got == null ? "  ·  waiting" : got[0] >= got[1] ? "  ·  done" : "  ·  " + (100 * got[0] / got[1]) + "%";
            graphics.centeredText(font, Component.literal(line), center, y, 0xFFE0E0E0);
            y += 12;
        }
        if (!asking) return;
        y += 10;
        List<Component> notice = List.of(
            Component.literal("Downloading Fullpacks from the internet can be risky.").withColor(0xFFC040),
            Component.literal("Their Lua scripts run in your game, inside KoperLib's sandbox: no files, no system access. "
                + "Only take packs from servers you trust. Packs with Java code are never downloaded."),
            Component.literal("They load now without a restart, unload when you leave and are kept in koperlib/server-packs."),
            Component.literal("Total: " + size(bytes)));
        int wrap = Math.min(360, this.width - 40);
        for (Component line : notice) {
            for (var part : font.split(line, wrap)) {
                graphics.centeredText(font, part, center, y, 0xFFA0A0A0);
                y += 10;
            }
            y += 3;
        }
    }

    private static String size(long bytes) {
        return bytes >= 1024 * 1024 ? String.format(java.util.Locale.ROOT, "%.1f MB", bytes / 1048576.0)
            : Math.max(1, bytes / 1024) + " kB";
    }
}

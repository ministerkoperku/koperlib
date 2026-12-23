package com.koper.koper_lib.core;

import com.koper.koper_lib.coremod.KoperCore;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.minecraft.client.Minecraft;
import net.minecraft.client.Screenshot;

// dev only, KOPER_KFX_PODGLAD=1 in the env. joins the quick play world, spawns the KFX gallery,
// screenshots it by day and by night from two distances, then quits. lets somebody without the game
// in front of them (an agent, a ci box) see what the particle renderer draws
public final class KfxPodglad {

    private static int t = -1;
    private static float pitch, yaw;
    private static boolean fx, deep, anime, potwierdzone;

    private KfxPodglad() {}

    public static void wlacz() {
        if (System.getenv("KOPER_KFX_PODGLAD") == null) return;
        fx = "fx".equals(System.getenv("KOPER_KFX_PODGLAD"));
        deep = "deep".equals(System.getenv("KOPER_KFX_PODGLAD"));
        anime = "anime".equals(System.getenv("KOPER_KFX_PODGLAD"));
        KoperCore.LOGGER.info("[KfxPodglad] armed ({}), waiting for a world", anime ? "anime" : deep ? "deep" : fx ? "java fx" : "gallery");
        ClientTickEvents.END_CLIENT_TICK.register(KfxPodglad::tik);
    }

    private static void komenda(Minecraft mc, String cmd) {
        var server = mc.getSingleplayerServer();
        if (server == null) return;
        server.execute(() -> server.getCommands().performPrefixedCommand(
            server.createCommandSourceStack().withSuppressedOutput()
                .withPermission(net.minecraft.server.permissions.PermissionSet.ALL_PERMISSIONS), cmd));
    }

    private static void galeria(Minecraft mc) {
        var server = mc.getSingleplayerServer();
        if (server == null) return;
        var uuid = mc.player.getUUID();
        server.execute(() -> {
            var p = server.getPlayerList().getPlayer(uuid);
            if (p == null) { KoperCore.LOGGER.error("[KfxPodglad] no server player, gallery not spawned"); return; }
            try {
                int n = KfxGallery.spawn((net.minecraft.server.level.ServerLevel) p.level(), p.getEyePosition(), p.getLookAngle(), 7.0);
                KoperCore.LOGGER.info("[KfxPodglad] gallery spawned {} effects", n);
            } catch (RuntimeException e) {
                KoperCore.LOGGER.error("[KfxPodglad] gallery failed", e);
            }
        });
    }

    private static void fxGaleria(Minecraft mc, boolean novas) {
        var server = mc.getSingleplayerServer();
        if (server == null) return;
        var uuid = mc.player.getUUID();
        server.execute(() -> {
            var p = server.getPlayerList().getPlayer(uuid);
            if (p == null) { KoperCore.LOGGER.error("[KfxPodglad] no server player, fx gallery not spawned"); return; }
            var level = (net.minecraft.server.level.ServerLevel) p.level();
            var eye = new net.minecraft.world.phys.Vec3(0, -50 + p.getEyeHeight(), 0);
            var south = new net.minecraft.world.phys.Vec3(0, 0, 1);
            try {
                if (novas) KfxGallery.spawnNovas(level, eye, south, 7.0);
                else KoperCore.LOGGER.info("[KfxPodglad] fx gallery spawned {} effects", KfxGallery.spawnFx(level, eye, south, 7.0));
            } catch (RuntimeException e) {
                KoperCore.LOGGER.error("[KfxPodglad] fx gallery failed", e);
            }
        });
    }

    // the java fx tour: lasers ahead, relics and novas behind, by night and by day
    private static void tikFx(Minecraft mc, String who) {
        switch (t) {
            case 20 -> {
                for (String c : new String[] {"gamerule send_command_feedback false", "gamerule sendCommandFeedback false",
                    "time set midnight", "weather clear", "gamerule advance_time false", "gamerule doDaylightCycle false",
                    "gamemode spectator " + who, "tp " + who + " 0 -50 0 0 0", "koperlib kfx clear"})
                    komenda(mc, c);
                mc.options.chatVisibility().set(net.minecraft.world.entity.player.ChatVisiblity.HIDDEN);
            }
            case 40 -> fxGaleria(mc, false);
            case 100 -> fotka(mc, "fx lasers night");
            case 102 -> komenda(mc, "tp " + who + " 0 -50 3.2 0 0");
            case 115 -> fotka(mc, "fx lasers close");
            case 117 -> komenda(mc, "tp " + who + " -2.2 -50 4.6 0 0");
            case 130 -> fotka(mc, "fx lasers closer");
            case 132 -> { yaw = 180f; komenda(mc, "tp " + who + " 0 -50 0 180 0"); }
            case 140 -> fxGaleria(mc, true);
            case 147 -> fotka(mc, "fx objects night");
            case 150 -> komenda(mc, "tp " + who + " 0 -50 -4.2 180 0");
            case 165 -> fotka(mc, "fx relics close");
            case 168 -> { komenda(mc, "time set noon"); komenda(mc, "tp " + who + " 0 -50 0 180 0"); }
            case 175 -> fxGaleria(mc, true);
            case 182 -> fotka(mc, "fx objects day");
            case 185 -> { yaw = 0f; komenda(mc, "tp " + who + " 0 -50 0 0 0"); }
            case 200 -> fotka(mc, "fx lasers day");
            case 210 -> {
                mc.options.chatVisibility().set(net.minecraft.world.entity.player.ChatVisiblity.FULL);
                KoperCore.LOGGER.info("[KfxPodglad] done");
                mc.stop();
            }
            default -> {}
        }
        if (t > 40) { mc.player.setYRot(yaw); mc.player.setXRot(0f); }
    }

    private static final java.util.List<com.koper.koper_lib.kfx.runtime.KfxHandle> stage = new java.util.ArrayList<>();

    private static void sprzatnij(Minecraft mc) {
        var server = mc.getSingleplayerServer();
        if (server != null) server.execute(() -> { stage.forEach(com.koper.koper_lib.kfx.runtime.KfxHandle::stop); stage.clear(); });
    }

    private static void deepFx(Minecraft mc, String name, double x, double y, double z, double ax, double ay, double az) {
        var server = mc.getSingleplayerServer();
        if (server == null) return;
        server.execute(() -> {
            try {
                stage.add(KfxGallery.spawnDeep(server.overworld(), name, new net.minecraft.world.phys.Vec3(x, y, z),
                    new net.minecraft.world.phys.Vec3(ax, ay, az)));
            } catch (RuntimeException e) {
                KoperCore.LOGGER.error("[KfxPodglad] deep effect {} failed", name, e);
            }
        });
    }

    // raymarched volumes on a stone stage with a wall and pillars, so light, depth and bending have something to hit
    private static void tikDeep(Minecraft mc, String who) {
        switch (t) {
            case 20 -> {
                for (String c : new String[] {"gamerule send_command_feedback false", "time set midnight", "weather clear",
                    "gamerule advance_time false", "gamemode spectator " + who, "tp " + who + " 0 -49 0 0 0", "koperlib kfx clear",
                    "fill -14 -51 -2 14 -51 22 stone_bricks", "fill -14 -50 16 14 -40 16 bricks",
                    "fill -4 -50 11 -4 -47 11 oak_log", "fill 4 -50 11 4 -47 11 quartz_block", "fill 0 -50 7 0 -50 7 stone"})
                    komenda(mc, c);
                mc.options.chatVisibility().set(net.minecraft.world.entity.player.ChatVisiblity.HIDDEN);
            }
            case 60 -> { deepFx(mc, "bonfire", -3, -50, 9, 0, 1, 0); deepFx(mc, "campfire", 0, -49, 7.5, 0, 1, 0);
                deepFx(mc, "smoke", 3.4, -50, 8.5, 0, 1, 0); }
            case 120 -> fotka(mc, "fire night");
            case 124 -> fotka(mc, "fire night later");
            case 126 -> komenda(mc, "tp " + who + " 0 -49.6 5 0 0");
            case 140 -> fotka(mc, "fire close");
            case 142 -> { komenda(mc, "time set noon"); komenda(mc, "tp " + who + " 0 -49 0 0 0"); }
            case 165 -> fotka(mc, "fire day");
            case 168 -> { komenda(mc, "time set midnight"); sprzatnij(mc); }
            case 175 -> { deepFx(mc, "jet", -6, -48, 8, 1, 0, 0); deepFx(mc, "afterburner", 1, -46.5, 8, 1, 0, 0);
                deepFx(mc, "plasma", 3, -48.8, 7, 0, 1, 0); }
            case 200 -> fotka(mc, "jets night");
            case 201 -> deepFx(mc, "frostfire", -1, -50, 6, 0, 1, 0);
            case 218 -> fotka(mc, "frostfire night");
            case 220 -> { sprzatnij(mc); }
            case 222 -> deepFx(mc, "singularity", 0, -47, 8, 0, 1, 0);
            case 236 -> fotka(mc, "singularity night");
            case 238 -> komenda(mc, "time set noon");
            case 250 -> fotka(mc, "singularity day");
            case 252 -> { sprzatnij(mc); komenda(mc, "tp " + who + " 0 -48 -4 0 0"); }
            case 260 -> deepFx(mc, "explosion", 0, -49, 9, 0, 1, 0);
            case 265 -> fotka(mc, "explosion day a");
            case 272 -> fotka(mc, "explosion day b");
            case 285 -> fotka(mc, "explosion day c");
            case 300 -> fotka(mc, "explosion day d");
            case 302 -> sprzatnij(mc);
            case 325 -> komenda(mc, "time set midnight");
            case 345 -> deepFx(mc, "explosion", 0, -49, 9, 0, 1, 0);
            case 349 -> fotka(mc, "explosion night a");
            case 357 -> fotka(mc, "explosion night b");
            case 372 -> fotka(mc, "explosion night c");
            case 400 -> {
                mc.options.chatVisibility().set(net.minecraft.world.entity.player.ChatVisiblity.FULL);
                KoperCore.LOGGER.info("[KfxPodglad] done");
                mc.stop();
            }
            default -> {}
        }
        if (t > 40) { mc.player.setYRot(0f); mc.player.setXRot(0f); }
    }

    private record Pokaz(String fx, double x, double y, double z, double ax, double ay, float size, int life, int... shots) {}
    // offsets in ticks after the start; a file plays in seconds
    private static final Pokaz[] POKAZY = {
        new Pokaz("black_flash", 0, -47.5, 9, 0, 0, 1, 60, 2, 4, 9, 16),
        new Pokaz("thousand_cuts", 0, -46.6, 9, 0, 0, 1, 50, 8, 17, 25, 29),
        new Pokaz("hyper_beam", -7, -46.4, 10, 1, 0, 1, 70, 15, 21, 40, 55),
        new Pokaz("power_up", 0, -48.97, 7, 0, 1, 1, 90, 6, 30, 50, 70),
        new Pokaz("meteor_impact", 0, -48.97, 12, 0, 1, 1, 110, 3, 8, 18, 45),
        new Pokaz("void_domain", 0, -48.97, 11, 0, 1, 1, 90, 5, 30, 55, 80)};
    private static int pokaz, pokazOd = 70;

    // the showpieces one after another, each caught at a few moments of its run
    private static void tikAnime(Minecraft mc, String who) {
        if (t == 20) {
            for (String c : new String[] {"gamerule send_command_feedback false", "time set " + System.getProperty("koperlib.kfx.time", "18500"), "weather clear",
                "gamerule advance_time false", "gamemode spectator " + who, "tp " + who + " 0 -48.6 -1 0 0", "koperlib kfx clear",
                "fill -24 -51 -8 24 -51 30 stone_bricks", "fill -24 -50 24 24 -36 24 deepslate_bricks",
                "fill -6 -50 15 -6 -46 15 oak_log", "fill 6 -50 15 6 -46 15 quartz_block"}) komenda(mc, c);
            mc.options.chatVisibility().set(net.minecraft.world.entity.player.ChatVisiblity.HIDDEN);
        }
        if (t > 40) { mc.player.setYRot(0f); mc.player.setXRot(-4f); }
        if (t < pokazOd) return;
        if (pokaz == POKAZY.length) {
            mc.options.chatVisibility().set(net.minecraft.world.entity.player.ChatVisiblity.FULL);
            KoperCore.LOGGER.info("[KfxPodglad] done");
            mc.stop();
            return;
        }
        Pokaz p = POKAZY[pokaz];
        int at = t - pokazOd;
        if (at == 0) {
            var server = mc.getSingleplayerServer();
            var start = new net.minecraft.world.phys.Vec3(p.x, p.y, p.z);
            double reach = p.ax > 0 ? 17 : p.ay;
            server.execute(() -> stage.add(com.koper.koper_lib.kfx.KfxApi.playFx(server.overworld(), "koperstuff:" + p.fx, start,
                start.add(p.ax * reach, p.ay * reach, 0), p.size, 400)));
        }
        for (int shot : p.shots) if (at == shot) fotka(mc, p.fx + " " + shot);
        if (at == p.life) { sprzatnij(mc); pokaz++; pokazOd = t + 12; }
    }

    private static void fotka(Minecraft mc, String co) {
        String plik = String.format("kfx_%03d_%s.png", t, co.replace(' ', '_'));
        KoperCore.LOGGER.info("[KfxPodglad] shot {} -> {}, deep passes {} ms gpu at {}x{}", co, plik,
            String.format(java.util.Locale.ROOT, "%.3f", com.koper.koper_lib.kfx.deep.KfxDeepRenderer.gpuMillis()),
            mc.gameRenderer.mainRenderTarget().width, mc.gameRenderer.mainRenderTarget().height);
        Screenshot.grab(mc.gameDirectory, plik, mc.gameRenderer.mainRenderTarget(), 1, msg -> {});
    }

    // a borrowed world remembers mods this client does not have and asks about them. nobody is here to click
    private static void potwierdz(Minecraft mc) {
        if (potwierdzone || mc.gui.screen() == null) return;
        for (var child : java.util.List.copyOf(mc.gui.screen().children())) {
            if (child instanceof net.minecraft.client.gui.components.Button button
                && button.getMessage().getString().startsWith("I Know What")) {
                potwierdzone = true; // a second press opens the same world twice
                button.onPress(new net.minecraft.client.input.KeyEvent(257, 0, 0));
                return;
            }
        }
    }

    private static void tik(Minecraft mc) {
        if (mc.player == null || mc.level == null) { potwierdz(mc); return; }
        t++;
        String who = mc.player.getName().getString();
        if (anime) { tikAnime(mc, who); return; }
        if (deep) { tikDeep(mc, who); return; }
        if (fx) { tikFx(mc, who); return; }
        switch (t) {
            case 20 -> {
                for (String c : new String[] {"gamerule send_command_feedback false", "gamerule sendCommandFeedback false",
                    "time set noon", "weather clear", "gamerule advance_time false", "gamerule doDaylightCycle false",
                    "gamemode spectator " + who, "tp " + who + " 0 -50 0 0 0", "koperlib kfx clear"})
                    komenda(mc, c);
                mc.options.chatVisibility().set(net.minecraft.world.entity.player.ChatVisiblity.HIDDEN);
            }
            case 40 -> { mc.player.setYRot(0f); mc.player.setXRot(0f); galeria(mc); }
            case 100 -> fotka(mc, "day");
            case 105 -> komenda(mc, "tp " + who + " 0 -50 4 0 0");
            case 125 -> fotka(mc, "day close");
            case 130 -> { komenda(mc, "time set midnight"); komenda(mc, "tp " + who + " 0 -50 0 0 0"); }
            case 160 -> fotka(mc, "night");
            case 165 -> komenda(mc, "tp " + who + " 0 -50 4 0 0");
            case 185 -> fotka(mc, "night close");
            case 190 -> { pitch = 30f; komenda(mc, "tp " + who + " 0 -47 1.5 0 30"); }
            case 205 -> fotka(mc, "night beams");
            case 210 -> komenda(mc, "time set noon");
            case 225 -> fotka(mc, "day beams");
            case 235 -> {
                mc.options.chatVisibility().set(net.minecraft.world.entity.player.ChatVisiblity.FULL);
                KoperCore.LOGGER.info("[KfxPodglad] done");
                mc.stop();
            }
            default -> {}
        }
        // the gallery was placed for a viewer looking south; keep looking there
        if (t > 40) { mc.player.setYRot(0f); mc.player.setXRot(pitch); }
    }
}

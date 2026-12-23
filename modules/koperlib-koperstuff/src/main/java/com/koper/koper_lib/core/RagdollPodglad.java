package com.koper.koper_lib.core;

import com.koper.koper_lib.coremod.KoperCore;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.minecraft.client.CameraType;
import net.minecraft.client.Minecraft;
import net.minecraft.client.Screenshot;

// KOPER_RAGDOLL_PODGLAD=1: once a world is open, throws a villager in front of the player and
// then the player itself, screenshots both while they fly and lie, then quits. lets somebody
// without the game see what ragdolls look like
public final class RagdollPodglad {
    private static int t = -1;

    private RagdollPodglad() {}

    public static void wlacz() {
        if (System.getenv("KOPER_RAGDOLL_PODGLAD") == null) return;
        KoperCore.LOGGER.info("[RagdollPodglad] armed, waiting for a world");
        ClientTickEvents.END_CLIENT_TICK.register(RagdollPodglad::tik);
    }

    private static void komenda(Minecraft mc, String cmd) {
        var server = mc.getSingleplayerServer();
        if (server == null) return;
        server.execute(() -> server.getCommands().performPrefixedCommand(
            server.createCommandSourceStack().withSuppressedOutput()
                .withPermission(net.minecraft.server.permissions.PermissionSet.ALL_PERMISSIONS), cmd));
    }

    private static void fotka(Minecraft mc, String co) {
        String plik = String.format("ragdoll_%03d_%s.png", t, co);
        KoperCore.LOGGER.info("[RagdollPodglad] shot {} -> {}", co, plik);
        Screenshot.grab(mc.gameDirectory, plik, mc.gameRenderer.mainRenderTarget(), 1, msg -> {});
    }

    // villager straight from java: a command typo would fail silently with output suppressed
    private static void villager(Minecraft mc, boolean ragdoll) {
        var server = mc.getSingleplayerServer();
        var uuid = mc.player.getUUID();
        server.execute(() -> {
            var sp = server.getPlayerList().getPlayer(uuid);
            if (sp == null) return;
            var level = (net.minecraft.server.level.ServerLevel) sp.level();
            if (!ragdoll) {
                var v = net.minecraft.world.entity.EntityTypes.VILLAGER.create(level, net.minecraft.world.entity.EntitySpawnReason.COMMAND);
                var at = sp.position().add(sp.getLookAngle().multiply(1, 0, 1).normalize().scale(5));
                v.setNoAi(true);
                v.setPos(at.x, at.y, at.z);
                v.setYRot(sp.getYRot() + 90f);
                v.yBodyRot = v.getYRot();
                level.addFreshEntity(v);
                return;
            }
            for (var v : level.getEntitiesOfClass(net.minecraft.world.entity.npc.villager.Villager.class, sp.getBoundingBox().inflate(12))) {
                // thrown away from the camera so it stays in the shots
                var away = sp.getLookAngle().multiply(1, 0, 1).normalize();
                com.koper.koper_lib.physics.KontraRagdoll.start(v, 80, away.scale(0.3).add(0, 0.45, 0), new net.minecraft.world.phys.Vec3(0, 1, 0).cross(away).scale(0.4));
            }
        });
    }

    private static void zombie(Minecraft mc, boolean ragdoll) {
        var server = mc.getSingleplayerServer();
        var uuid = mc.player.getUUID();
        server.execute(() -> {
            var sp = server.getPlayerList().getPlayer(uuid);
            if (sp == null) return;
            var level = (net.minecraft.server.level.ServerLevel) sp.level();
            var away = sp.getLookAngle().multiply(1, 0, 1).normalize();
            if (!ragdoll) {
                var z = net.minecraft.world.entity.EntityTypes.ZOMBIE.create(level, net.minecraft.world.entity.EntitySpawnReason.COMMAND);
                var at = sp.position().add(away.scale(4));
                z.setNoAi(true);
                z.setPos(at.x, at.y, at.z);
                z.setYRot(sp.getYRot() + 180f);
                z.yBodyRot = z.getYRot();
                level.addFreshEntity(z);
                return;
            }
            for (var z : level.getEntitiesOfClass(net.minecraft.world.entity.monster.zombie.Zombie.class, sp.getBoundingBox().inflate(12))) {
                com.koper.koper_lib.physics.KontraRagdoll.start(z, 200, away.scale(0.1).add(0, 0.35, 0), new net.minecraft.world.phys.Vec3(0, 1, 0).cross(away).scale(0.3));
            }
        });
    }

    private static void hurtZombies(Minecraft mc) {
        var server = mc.getSingleplayerServer();
        var uuid = mc.player.getUUID();
        server.execute(() -> {
            var sp = server.getPlayerList().getPlayer(uuid);
            if (sp == null) return;
            var level = (net.minecraft.server.level.ServerLevel) sp.level();
            for (var z : level.getEntitiesOfClass(net.minecraft.world.entity.monster.zombie.Zombie.class, sp.getBoundingBox().inflate(24)))
                z.hurtServer(level, level.damageSources().generic(), 0.5f);
        });
    }

    private static void hurt(Minecraft mc) {
        var server = mc.getSingleplayerServer();
        var uuid = mc.player.getUUID();
        server.execute(() -> {
            var sp = server.getPlayerList().getPlayer(uuid);
            if (sp == null) return;
            var level = (net.minecraft.server.level.ServerLevel) sp.level();
            for (var v : level.getEntitiesOfClass(net.minecraft.world.entity.npc.villager.Villager.class, sp.getBoundingBox().inflate(24)))
                v.hurtServer(level, level.damageSources().onFire(), 0.5f);
        });
    }

    // /koperlib only takes commands typed by a player, so it runs as the player
    private static void ragdollSelf(Minecraft mc) {
        var server = mc.getSingleplayerServer();
        var uuid = mc.player.getUUID();
        server.execute(() -> {
            var sp = server.getPlayerList().getPlayer(uuid);
            if (sp != null) server.getCommands().performPrefixedCommand(sp.createCommandSourceStack(), "koperlib physics ragdoll @s 25");
        });
    }

    private static void tik(Minecraft mc) {
        if (mc.player == null || mc.level == null) return;
        mc.options.pauseOnLostFocus = false;
        if (mc.gui.screen() instanceof net.minecraft.client.gui.screens.PauseScreen) mc.gui.setScreen(null);
        t++;
        String who = mc.player.getName().getString();
        String as = "execute as " + who + " at @s run ";
        switch (t) {
            case 30 -> {
                for (String c : new String[] {"gamerule send_command_feedback false", "time set noon", "weather clear",
                    "gamemode creative " + who, "tp @s ~300 ~ ~ 90 15"}) komenda(mc, as + c);
                mc.options.chatVisibility().set(net.minecraft.world.entity.player.ChatVisiblity.HIDDEN);
            }
            case 90 -> villager(mc, false);
            case 110 -> fotka(mc, "villager_standing");
            case 111 -> villager(mc, true);
            case 113, 116, 119, 123, 128, 135, 145, 160 -> fotka(mc, "villager");
            // hurting a lying ragdoll must not pull its limbs back to the standing pose
            case 170, 180, 190 -> hurt(mc);
            case 171, 172, 174, 181, 182, 184, 191, 192 -> fotka(mc, "villager_hurt");
            case 230 -> fotka(mc, "villager");
            // a burning zombie: fire damages it once a second while it lies there
            case 240 -> { komenda(mc, "kill @e[type=minecraft:villager]"); zombie(mc, false); }
            case 260 -> zombie(mc, true);
            case 275, 285, 295 -> hurtZombies(mc);
            case 274, 276, 277, 279, 284, 286, 287, 289, 294, 296, 297 -> fotka(mc, "zombie_hurt");
            case 300 -> { komenda(mc, "kill @e[type=minecraft:zombie,distance=..20]"); }
            case 310 -> komenda(mc, "execute as " + who + " run gamemode survival @s");
            case 320 -> fotka(mc, "fp_standing");
            case 321, 471 -> ragdollSelf(mc);
            case 323, 326, 330, 335, 342, 350, 365, 385, 420 -> fotka(mc, "fp");
            case 455 -> { mc.options.setCameraType(CameraType.THIRD_PERSON_FRONT); }
            case 470 -> fotka(mc, "player_standing");
            case 473, 476, 480, 485, 492, 500, 515, 535, 570 -> fotka(mc, "player");
            case 640 -> { fotka(mc, "player_up"); komenda(mc, "execute as " + who + " run gamemode creative @s"); }
            case 650 -> {
                mc.options.setCameraType(CameraType.FIRST_PERSON);
                mc.options.chatVisibility().set(net.minecraft.world.entity.player.ChatVisiblity.FULL);
                KoperCore.LOGGER.info("[RagdollPodglad] done");
                mc.stop();
            }
            default -> {}
        }
    }
}

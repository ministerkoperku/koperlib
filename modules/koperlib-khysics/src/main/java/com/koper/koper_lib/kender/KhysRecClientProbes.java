package com.koper.koper_lib.kender;

import com.koper.koper_lib.api.core.KoperRec;
import com.koper.koper_lib.physics.KhysRecProbes;
import net.minecraft.client.Minecraft;
import net.minecraft.client.Screenshot;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;

import java.nio.file.Path;
import java.util.Locale;

/** Client half of a KoperRec recording: what the player holds and what they aim at, on every change. */
public final class KhysRecClientProbes {
    private static final int FRAME_INTERVAL = 40;
    private static final int FRAME_SLOTS = 15;
    private static Path frameDirectory;
    private static int nextFrameTick;
    private static int frameIndex;
    private static int tick;
    private static String lastHeld = "", lastAim = "";

    private KhysRecClientProbes() {}

    public static void tick(Minecraft mc) {
        if (!KoperRec.on() || mc.player == null || mc.level == null) {
            lastHeld = "";
            lastAim = "";
            tick = 0;
            frameDirectory = null;
            return;
        }
        String held = BuiltInRegistries.ITEM.getKey(mc.player.getMainHandItem().getItem()) + " slot " + mc.player.getInventory().getSelectedSlot();
        if (!held.equals(lastHeld)) { lastHeld = held; KoperRec.log("held", () -> held); }
        String aim = aim(mc);
        if (!aim.equals(lastAim)) { lastAim = aim; KoperRec.log("aim", () -> aim); }
        if (++tick % 4 == 0) KoperRec.log("client-state", () -> {
            var camera = mc.gameRenderer.mainCamera();
            var at = camera.position();
            return KhysRecProbes.playerState(mc.player) + " camera=" + at
                + " cameraLook=" + camera.yRot() + "," + camera.xRot() + " fog=" + camera.getFluidInCamera()
                + " mask=" + KhysDryHullClient.maskOn + " hull=" + KhysDryHullClient.describe(at.x, at.y, at.z);
        });
        if (mc.getSingleplayerServer() != null) captureFrame(mc);
    }

    private static void captureFrame(Minecraft mc) {
        Path dir = KoperRec.reproFrames();
        if (dir == null) return;
        if (!dir.equals(frameDirectory)) {
            frameDirectory = dir;
            frameIndex = 0;
            nextFrameTick = tick + FRAME_INTERVAL;
        }
        if (tick < nextFrameTick || mc.gui.screen() != null) return;
        nextFrameTick = tick + FRAME_INTERVAL;
        int index = frameIndex++;
        String filename = String.format(Locale.ROOT, "frame-%02d.png", index % FRAME_SLOTS);
        var target = mc.gameRenderer.mainRenderTarget();
        try {
            int scale = target.width % 2 == 0 && target.height % 2 == 0 ? 2 : 1;
            Screenshot.grab(dir.toFile(), filename, target, scale, message -> {});
            KoperRec.log("frame", () -> "tick=" + mc.level.getGameTime() + " capture=" + index + " file=screenshots/" + filename);
        } catch (RuntimeException unavailable) {
            KoperRec.log("frame-error", () -> unavailable.toString());
        }
    }

    /** "body 12 local (1,0,2) oak_planks" or "world (10,64,3) dirt" or "nothing". */
    public static String aim(Minecraft mc) {
        var cell = KenderTargeting.targetedCell();
        if (KenderTargeting.getHit() != null && cell != null)
            return "body " + cell.body() + " local " + cell.local().toShortString() + " " + BuiltInRegistries.BLOCK.getKey(cell.state().getBlock()).getPath();
        if (mc.hitResult instanceof BlockHitResult hit && hit.getType() == HitResult.Type.BLOCK)
            return "world " + hit.getBlockPos().toShortString() + " "
                + BuiltInRegistries.BLOCK.getKey(mc.level.getBlockState(hit.getBlockPos()).getBlock()).getPath();
        return "nothing";
    }

    public static void click(Minecraft mc, String button) {
        KoperRec.log("click", () -> {
            if (mc.player == null || mc.level == null) return button + " outside level";
            var hit = KenderTargeting.getHit();
            String body = hit == null ? "none" : hit.networkRef() + " rayDistance=" + hit.dist();
            String selected = mc.hitResult instanceof BlockHitResult block && block.getType() == HitResult.Type.BLOCK
                ? block.getBlockPos().toShortString() + " face=" + block.getDirection() + " at=" + block.getLocation()
                : String.valueOf(mc.hitResult == null ? null : mc.hitResult.getType());
            return button + " on " + aim(mc) + " eye=" + mc.player.getEyePosition() + " view=" + mc.player.getLookAngle()
                + " held=" + mc.player.getMainHandItem() + " bodyHit=" + body + " selectedHit=" + selected;
        });
    }
}

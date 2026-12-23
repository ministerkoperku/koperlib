package com.koper.koper_lib.kender;

import com.koper.koper_lib.network.KhysGrabPayload;
import com.mojang.blaze3d.platform.InputConstants;
import net.fabricmc.api.EnvType;
import net.fabricmc.api.Environment;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.network.chat.Component;

// hold the grab key on a physics build to carry or drag it; while holding, left click throws it and
// right click pockets it. the clicks are taken before vanilla sees them, so nothing is mined or placed
@Environment(EnvType.CLIENT)
public final class KhysGrabClient {
    private static final KeyMapping KEY = new KeyMapping(
            "key.koper_lib.khys_grab",
            InputConstants.Type.KEYBOARD,
            InputConstants.KEY_H,
            KontraRideClient.KOPER_KEYS);
    private static boolean holding;

    private KhysGrabClient() {}

    public static KeyMapping key() {
        return KEY;
    }

    public static void register() {
        ClientTickEvents.START_CLIENT_TICK.register(KhysGrabClient::tick);
    }

    private static void tick(Minecraft mc) {
        if (mc.player == null || mc.gui.screen() != null) {
            if (holding) letGo();
            return;
        }
        boolean down = KEY.isDown();
        if (down && !holding) {
            while (KEY.consumeClick()) {}
            var hit = KenderTargeting.getHit();
            if (hit == null) {
                mc.gui.hud.setOverlayMessage(Component.literal("Look at a physics build to grab it"), false);
                holding = true; // until the key comes up, so the message is not repeated every tick
                return;
            }
            send(KhysGrabPayload.GRAB, hit.networkRef());
            holding = true;
        } else if (!down && holding) {
            letGo();
        }
        if (!holding) return;
        boolean thrown = false;
        while (mc.options.keyAttack.consumeClick()) thrown = true;
        if (thrown) {
            send(KhysGrabPayload.THROW, null);
        }
        boolean pocket = false;
        while (mc.options.keyUse.consumeClick()) pocket = true;
        if (pocket) send(KhysGrabPayload.POCKET, null);
        mc.options.keyAttack.setDown(false);
        mc.options.keyUse.setDown(false);
    }

    private static void letGo() {
        holding = false;
        send(KhysGrabPayload.LET_GO, null);
    }

    private static void send(int action, com.koper.koper_lib.network.KenderHitRef hit) {
        if (ClientPlayNetworking.canSend(KhysGrabPayload.TYPE)) ClientPlayNetworking.send(new KhysGrabPayload(action, hit));
    }
}

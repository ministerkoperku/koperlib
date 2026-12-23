package com.koper.koper_lib.physics.grab;

import com.koper.koper_lib.network.KhysGrabPayload;
import com.koper.koper_lib.physics.KoperPhys;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerPlayer;

// what the grab key asks for, checked on the server
public final class KhysGrabNet {
    private KhysGrabNet() {}

    public static void handle(ServerPlayer player, KhysGrabPayload payload) {
        switch (payload.action()) {
            case KhysGrabPayload.GRAB -> {
                var hit = KoperPhys.resolveGridHit(player, payload.hit());
                String why = hit == null ? "Nothing to grab" : KhysGrab.start(player, hit.kontraId(), hit.worldPoint());
                if (why != null) player.sendOverlayMessage(Component.literal(why));
            }
            case KhysGrabPayload.LET_GO -> KhysGrab.stop(player);
            case KhysGrabPayload.THROW -> KhysGrab.throwHeld(player);
            case KhysGrabPayload.POCKET -> {
                String why = KhysGrab.pocket(player);
                if (why != null) player.sendOverlayMessage(Component.literal(why));
            }
            default -> { }
        }
    }
}

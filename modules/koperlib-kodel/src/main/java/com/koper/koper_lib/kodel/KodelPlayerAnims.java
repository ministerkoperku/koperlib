package com.koper.koper_lib.kodel;

import net.fabricmc.fabric.api.networking.v1.PlayerLookup;
import net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking;
import net.minecraft.server.level.ServerPlayer;

/**
 * Server side of player animations: play a clip from a player animation .kodel on a player, seen by
 * that player and everyone tracking them. Clips bound to held items ({@code player_animation} in the
 * item json) need no call, every client picks those up from what the player holds.
 */
public final class KodelPlayerAnims {
    private KodelPlayerAnims() {}

    public static final int ONCE = 0, LOOP = 1, HOLD = 2;

    public static void play(ServerPlayer player, String model, String clip, int mode) {
        send(player, new KodelPlayerAnimPayload(player.getId(), model, clip, mode));
    }

    /**
     * The same for everyone tracking the player but not the player: a client that started the clip
     * itself (a swing it predicted) is not sent it again, which would restart it a moment late.
     */
    public static void playForOthers(ServerPlayer player, String model, String clip, int mode) {
        var payload = new KodelPlayerAnimPayload(player.getId(), model, clip, mode);
        for (ServerPlayer other : PlayerLookup.tracking(player))
            if (other != player && ServerPlayNetworking.canSend(other, KodelPlayerAnimPayload.TYPE))
                ServerPlayNetworking.send(other, payload);
    }

    public static void stop(ServerPlayer player) {
        send(player, new KodelPlayerAnimPayload(player.getId(), "", "", ONCE));
    }

    private static void send(ServerPlayer player, KodelPlayerAnimPayload payload) {
        if (ServerPlayNetworking.canSend(player, KodelPlayerAnimPayload.TYPE))
            ServerPlayNetworking.send(player, payload);
        for (ServerPlayer other : PlayerLookup.tracking(player))
            if (other != player && ServerPlayNetworking.canSend(other, KodelPlayerAnimPayload.TYPE))
                ServerPlayNetworking.send(other, payload);
    }
}

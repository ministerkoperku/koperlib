package com.koper.koper_lib.kodel;

import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.Identifier;

/**
 * S2C: play a clip of a player animation .kodel on a player, or stop it (blank model). Mode 0 plays
 * once, 1 loops, 2 plays once and holds the last frame until stopped.
 */
public record KodelPlayerAnimPayload(int entityId, String model, String clip, int mode) implements CustomPacketPayload {

    public static final Type<KodelPlayerAnimPayload> TYPE =
        new Type<>(Identifier.fromNamespaceAndPath("koper_lib", "kodel_player_anim"));

    public static final StreamCodec<RegistryFriendlyByteBuf, KodelPlayerAnimPayload> CODEC = StreamCodec.of(
        (buf, p) -> {
            buf.writeVarInt(p.entityId());
            buf.writeUtf(p.model(), 128);
            buf.writeUtf(p.clip(), 128);
            buf.writeVarInt(p.mode());
        },
        buf -> new KodelPlayerAnimPayload(buf.readVarInt(), buf.readUtf(128), buf.readUtf(128), buf.readVarInt())
    );

    @Override public Type<? extends CustomPacketPayload> type() { return TYPE; }
}

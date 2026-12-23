package com.koper.koper_lib.network;

import net.minecraft.core.UUIDUtil;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.Identifier;

import java.util.UUID;

/** A wrench hit a train wreck: the client now picks the track it goes back on. */
public record KontraWreckWrenchPayload(UUID train) implements CustomPacketPayload {
    public static final Type<KontraWreckWrenchPayload> TYPE =
        new Type<>(Identifier.fromNamespaceAndPath("koper_lib", "wreck_wrench"));
    public static final StreamCodec<RegistryFriendlyByteBuf, KontraWreckWrenchPayload> CODEC = StreamCodec.of(
        (buf, p) -> UUIDUtil.STREAM_CODEC.encode(buf, p.train),
        buf -> new KontraWreckWrenchPayload(UUIDUtil.STREAM_CODEC.decode(buf))
    );

    @Override public Type<? extends CustomPacketPayload> type() { return TYPE; }
}

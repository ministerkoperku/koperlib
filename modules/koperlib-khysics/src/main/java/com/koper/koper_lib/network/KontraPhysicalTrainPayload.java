package com.koper.koper_lib.network;

import net.minecraft.core.BlockPos;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.Identifier;

/** The physical train switch on a station's assembly screen. */
public record KontraPhysicalTrainPayload(BlockPos station, boolean physical) implements CustomPacketPayload {
    public static final Type<KontraPhysicalTrainPayload> TYPE =
        new Type<>(Identifier.fromNamespaceAndPath("koper_lib", "physical_train"));
    public static final StreamCodec<RegistryFriendlyByteBuf, KontraPhysicalTrainPayload> CODEC = StreamCodec.of(
        (buf, p) -> { buf.writeBlockPos(p.station); buf.writeBoolean(p.physical); },
        buf -> new KontraPhysicalTrainPayload(buf.readBlockPos(), buf.readBoolean())
    );

    @Override public Type<? extends CustomPacketPayload> type() { return TYPE; }
}

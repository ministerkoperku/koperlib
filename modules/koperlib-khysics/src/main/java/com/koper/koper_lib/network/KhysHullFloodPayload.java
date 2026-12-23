package com.koper.koper_lib.network;

import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.Identifier;

// how far each listed body's open hull air has flooded, 0..1 (KhysDryHull)
public record KhysHullFloodPayload(long[] bodies, float[] floods) implements CustomPacketPayload {
    public KhysHullFloodPayload {
        if (bodies == null || floods == null || bodies.length != floods.length)
            throw new IllegalArgumentException("hull flood ids and values differ in length");
    }

    public static final Type<KhysHullFloodPayload> TYPE =
        new Type<>(Identifier.fromNamespaceAndPath("koper_lib", "hull_flood"));
    public static final StreamCodec<RegistryFriendlyByteBuf, KhysHullFloodPayload> CODEC = StreamCodec.of(
        (b, p) -> {
            b.writeVarInt(p.bodies.length);
            for (int i = 0; i < p.bodies.length; i++) {
                b.writeLong(p.bodies[i]);
                b.writeByte(Math.round(Math.clamp(p.floods[i], 0f, 1f) * 255f));
            }
        },
        b -> {
            int n = b.readVarInt();
            if (n < 0 || n > 65536) throw new IllegalArgumentException("hull flood count " + n);
            long[] ids = new long[n];
            float[] floods = new float[n];
            for (int i = 0; i < n; i++) {
                ids[i] = b.readLong();
                floods[i] = (b.readByte() & 0xFF) / 255f;
            }
            return new KhysHullFloodPayload(ids, floods);
        });

    @Override public Type<? extends CustomPacketPayload> type() { return TYPE; }
}

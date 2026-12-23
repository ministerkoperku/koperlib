package com.koper.koper_lib.network;

import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.Identifier;

import java.util.ArrayList;
import java.util.List;

// the ropes of the player's dimension. only what the rope is tied to and how long it is: the client
// works out where its ends are from the bodies it already draws, and how it hangs, by itself
public record KhysTethersPayload(List<Rope> ropes) implements CustomPacketPayload {

    /** other == 0: (ax, ay, az) is a world point, else a point of that body */
    public record Rope(String id, long body, float lx, float ly, float lz,
                       long other, float ax, float ay, float az, float length) {}

    public static final Type<KhysTethersPayload> TYPE =
        new Type<>(Identifier.fromNamespaceAndPath("koper_lib", "tethers"));

    public static final StreamCodec<RegistryFriendlyByteBuf, KhysTethersPayload> CODEC = StreamCodec.of(
        (b, p) -> {
            b.writeVarInt(p.ropes.size());
            for (Rope r : p.ropes) {
                b.writeUtf(r.id, 256);
                b.writeLong(r.body);
                b.writeFloat(r.lx); b.writeFloat(r.ly); b.writeFloat(r.lz);
                b.writeLong(r.other);
                b.writeFloat(r.ax); b.writeFloat(r.ay); b.writeFloat(r.az);
                b.writeFloat(r.length);
            }
        },
        b -> {
            int n = b.readVarInt();
            if (n < 0 || n > 4096) throw new IllegalArgumentException("tether count " + n);
            List<Rope> ropes = new ArrayList<>(n);
            for (int i = 0; i < n; i++) {
                Rope r = new Rope(b.readUtf(256), b.readLong(), b.readFloat(), b.readFloat(), b.readFloat(),
                    b.readLong(), b.readFloat(), b.readFloat(), b.readFloat(), b.readFloat());
                if (!Float.isFinite(r.lx) || !Float.isFinite(r.ly) || !Float.isFinite(r.lz) || !Float.isFinite(r.ax)
                        || !Float.isFinite(r.ay) || !Float.isFinite(r.az) || !Float.isFinite(r.length))
                    throw new IllegalArgumentException("non-finite tether");
                ropes.add(r);
            }
            return new KhysTethersPayload(List.copyOf(ropes));
        });

    @Override
    public Type<? extends CustomPacketPayload> type() { return TYPE; }
}

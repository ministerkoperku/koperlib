package com.koper.koper_lib.network;

import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.Identifier;

// client → server: grab the body under the crosshair, let go, throw it, or pocket it
public record KhysGrabPayload(int action, KenderHitRef hit) implements CustomPacketPayload {
    public static final int GRAB = 0, LET_GO = 1, THROW = 2, POCKET = 3;
    public static final Type<KhysGrabPayload> TYPE =
        new Type<>(Identifier.fromNamespaceAndPath("koper_lib", "khys_grab"));
    public static final StreamCodec<RegistryFriendlyByteBuf, KhysGrabPayload> CODEC = StreamCodec.of(
        (buf, p) -> {
            buf.writeVarInt(p.action);
            if (p.action == GRAB) p.hit.write(buf);
        },
        buf -> {
            int action = buf.readVarInt();
            return new KhysGrabPayload(action, action == GRAB ? KenderHitRef.read(buf) : null);
        }
    );

    @Override public Type<? extends CustomPacketPayload> type() { return TYPE; }
}

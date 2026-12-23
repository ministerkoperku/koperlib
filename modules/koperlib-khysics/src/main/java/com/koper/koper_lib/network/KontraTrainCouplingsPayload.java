package com.koper.koper_lib.network;

import net.minecraft.core.UUIDUtil;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.Identifier;
import net.minecraft.world.phys.Vec3;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

public record KontraTrainCouplingsPayload(UUID train, String level, List<Link> links) implements CustomPacketPayload {
    public record Link(long first, Vec3 anchorFirst, long second, Vec3 anchorSecond, float length) {}

    public static final Type<KontraTrainCouplingsPayload> TYPE =
        new Type<>(Identifier.fromNamespaceAndPath("koper_lib", "train_couplings"));
    public static final StreamCodec<RegistryFriendlyByteBuf, KontraTrainCouplingsPayload> CODEC = StreamCodec.of(
        (buf, payload) -> {
            UUIDUtil.STREAM_CODEC.encode(buf, payload.train);
            buf.writeUtf(payload.level);
            buf.writeVarInt(payload.links.size());
            for (Link link : payload.links) {
                buf.writeVarLong(link.first);
                writeAnchor(buf, link.anchorFirst);
                buf.writeVarLong(link.second);
                writeAnchor(buf, link.anchorSecond);
                buf.writeFloat(link.length);
            }
        },
        buf -> {
            UUID train = UUIDUtil.STREAM_CODEC.decode(buf);
            String level = buf.readUtf();
            int count = buf.readVarInt();
            if (count < 0 || count > 4096) throw new io.netty.handler.codec.DecoderException("Invalid train coupling count");
            var links = new ArrayList<Link>(count);
            for (int i = 0; i < count; i++)
                links.add(new Link(buf.readVarLong(), readAnchor(buf), buf.readVarLong(), readAnchor(buf), buf.readFloat()));
            return new KontraTrainCouplingsPayload(train, level, List.copyOf(links));
        }
    );

    private static void writeAnchor(RegistryFriendlyByteBuf buf, Vec3 anchor) {
        buf.writeDouble(anchor.x);
        buf.writeDouble(anchor.y);
        buf.writeDouble(anchor.z);
    }

    private static Vec3 readAnchor(RegistryFriendlyByteBuf buf) {
        return new Vec3(buf.readDouble(), buf.readDouble(), buf.readDouble());
    }

    @Override public Type<? extends CustomPacketPayload> type() { return TYPE; }
}

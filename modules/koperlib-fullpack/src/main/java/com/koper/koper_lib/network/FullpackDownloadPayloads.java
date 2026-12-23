package com.koper.koper_lib.network;

import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.Identifier;

import java.util.List;

// the configuration-phase talk that lets a client fetch the server's Fullpacks before registry sync:
// offer (server: every pack and which it shares), want (client: ids to send, none = all set),
// chunk (server: a piece of one pack's zip), ready (client: the downloads are loaded)
public final class FullpackDownloadPayloads {
    private FullpackDownloadPayloads() {}

    public static final int CHUNK_BYTES = 512 * 1024;

    public record Offer(List<FullPackSyncPayload.PackEntry> packs, List<String> shared) implements CustomPacketPayload {
        public static final Type<Offer> TYPE = new Type<>(Identifier.fromNamespaceAndPath("koper_lib", "pack_offer"));
        public static final StreamCodec<FriendlyByteBuf, Offer> CODEC = StreamCodec.of(
            (buf, offer) -> {
                FullPackSyncPayload.writeEntries(buf, offer.packs());
                FullPackSyncPayload.writeList(buf, offer.shared(), 128);
            },
            buf -> new Offer(FullPackSyncPayload.readEntries(buf), FullPackSyncPayload.readList(buf, 1024, 128)));
        @Override public Type<? extends CustomPacketPayload> type() { return TYPE; }
    }

    public record Want(List<String> ids) implements CustomPacketPayload {
        public static final Type<Want> TYPE = new Type<>(Identifier.fromNamespaceAndPath("koper_lib", "pack_want"));
        public static final StreamCodec<FriendlyByteBuf, Want> CODEC = StreamCodec.of(
            (buf, want) -> FullPackSyncPayload.writeList(buf, want.ids(), 128),
            buf -> new Want(FullPackSyncPayload.readList(buf, 1024, 128)));
        @Override public Type<? extends CustomPacketPayload> type() { return TYPE; }
    }

    public record Chunk(String id, int index, int total, byte[] data) implements CustomPacketPayload {
        public static final Type<Chunk> TYPE = new Type<>(Identifier.fromNamespaceAndPath("koper_lib", "pack_chunk"));
        public static final StreamCodec<FriendlyByteBuf, Chunk> CODEC = StreamCodec.of(
            (buf, chunk) -> {
                buf.writeUtf(chunk.id(), 128);
                buf.writeVarInt(chunk.index());
                buf.writeVarInt(chunk.total());
                buf.writeByteArray(chunk.data());
            },
            buf -> new Chunk(buf.readUtf(128), buf.readVarInt(), buf.readVarInt(), buf.readByteArray(CHUNK_BYTES)));
        @Override public Type<? extends CustomPacketPayload> type() { return TYPE; }
    }

    public record Ready() implements CustomPacketPayload {
        public static final Type<Ready> TYPE = new Type<>(Identifier.fromNamespaceAndPath("koper_lib", "pack_ready"));
        public static final StreamCodec<FriendlyByteBuf, Ready> CODEC = StreamCodec.unit(new Ready());
        @Override public Type<? extends CustomPacketPayload> type() { return TYPE; }
    }
}

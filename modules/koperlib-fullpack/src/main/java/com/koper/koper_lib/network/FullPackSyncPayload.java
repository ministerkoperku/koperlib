package com.koper.koper_lib.network;

import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.Identifier;

import java.util.ArrayList;
import java.util.List;

// the server's packs, checked again once the client is in. its links are only ever shown as text
public record FullPackSyncPayload(List<PackEntry> packs) implements CustomPacketPayload {
    public record PackEntry(String id, String name, String version, String sha256, long bytes,
                            List<String> requiredMods, List<String> requiredPacks,
                            List<String> links, boolean executableContent, boolean outsideSandbox) {
        public PackEntry {
            requiredMods = List.copyOf(requiredMods);
            requiredPacks = List.copyOf(requiredPacks);
            links = List.copyOf(links);
        }
    }

    public FullPackSyncPayload { packs = List.copyOf(packs); }

    public static final Type<FullPackSyncPayload> TYPE =
        new Type<>(Identifier.fromNamespaceAndPath("koper_lib", "sync_packs"));
    public static final StreamCodec<RegistryFriendlyByteBuf, FullPackSyncPayload> CODEC = StreamCodec.of(
        (buf, payload) -> writeEntries(buf, payload.packs()),
        buf -> new FullPackSyncPayload(readEntries(buf))
    );

    // the same list goes out during configuration too, for the download offer (FullpackDownloads)
    public static void writeEntries(FriendlyByteBuf buf, List<PackEntry> packs) {
        buf.writeVarInt(packs.size());
        for (PackEntry entry : packs) {
            buf.writeUtf(entry.id(), 128);
            buf.writeUtf(entry.name(), 256);
            buf.writeUtf(entry.version(), 64);
            buf.writeUtf(entry.sha256(), 64);
            buf.writeVarLong(entry.bytes());
            writeList(buf, entry.requiredMods(), 128);
            writeList(buf, entry.requiredPacks(), 128);
            writeList(buf, entry.links(), 512);
            buf.writeBoolean(entry.executableContent());
            buf.writeBoolean(entry.outsideSandbox());
        }
    }

    public static List<PackEntry> readEntries(FriendlyByteBuf buf) {
        int size = bounded(buf.readVarInt(), 0, 1024, "pack count");
        List<PackEntry> packs = new ArrayList<>(size);
        for (int i = 0; i < size; i++) packs.add(new PackEntry(
            buf.readUtf(128), buf.readUtf(256), buf.readUtf(64), buf.readUtf(64), buf.readVarLong(),
            readList(buf, 128, 128), readList(buf, 128, 128), readList(buf, 8, 512), buf.readBoolean(),
            buf.readBoolean()));
        return packs;
    }

    public static void writeList(FriendlyByteBuf buf, List<String> values, int maxChars) {
        buf.writeVarInt(values.size());
        for (String value : values) buf.writeUtf(value, maxChars);
    }

    public static List<String> readList(FriendlyByteBuf buf, int maxItems, int maxChars) {
        int size = bounded(buf.readVarInt(), 0, maxItems, "manifest list");
        List<String> values = new ArrayList<>(size);
        for (int i = 0; i < size; i++) values.add(buf.readUtf(maxChars));
        return List.copyOf(values);
    }

    private static int bounded(int value, int min, int max, String label) {
        if (value < min || value > max) throw new IllegalArgumentException(label + " outside " + min + ".." + max);
        return value;
    }

    @Override public Type<? extends CustomPacketPayload> type() { return TYPE; }
}

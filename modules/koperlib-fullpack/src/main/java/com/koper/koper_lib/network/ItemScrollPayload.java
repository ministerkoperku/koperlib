package com.koper.koper_lib.network;

import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.Identifier;

// C2S — the wheel turned with Ctrl or Alt held while the main hand holds a pack item with "scroll": true.
// delta is +1 (away) or -1 (toward); the server hands it to the item's Lua as the "item:scroll" event
public record ItemScrollPayload(int delta, boolean ctrl, boolean shift, boolean alt) implements CustomPacketPayload {
    public static final Type<ItemScrollPayload> TYPE =
        new Type<>(Identifier.fromNamespaceAndPath("koper_lib", "item_scroll"));

    public static final StreamCodec<RegistryFriendlyByteBuf, ItemScrollPayload> CODEC = StreamCodec.of(
        (buf, p) -> {
            buf.writeByte(p.delta);
            buf.writeByte((p.ctrl ? 1 : 0) | (p.shift ? 2 : 0) | (p.alt ? 4 : 0));
        },
        buf -> {
            int delta = Integer.signum(buf.readByte());
            int mods = buf.readByte();
            return new ItemScrollPayload(delta, (mods & 1) != 0, (mods & 2) != 0, (mods & 4) != 0);
        }
    );

    @Override public Type<? extends CustomPacketPayload> type() { return TYPE; }
}

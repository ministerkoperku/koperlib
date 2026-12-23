package com.koper.koper_lib.network;

import io.netty.buffer.Unpooled;
import net.minecraft.core.RegistryAccess;
import net.minecraft.network.RegistryFriendlyByteBuf;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class KontraStandersPayloadTest {
    @Test void finiteDeckLocalsRoundTrip() {
        var original = new KontraStandersPayload(7, new int[]{42, 43}, new float[]{1, 2, 3, -4, 0, .5f});
        var buffer = buffer();
        try {
            KontraStandersPayload.CODEC.encode(buffer, original);
            var decoded = KontraStandersPayload.CODEC.decode(buffer);
            assertEquals(7, decoded.body());
            assertArrayEquals(original.entities(), decoded.entities());
            assertArrayEquals(original.locals(), decoded.locals());
            assertEquals(0, buffer.readableBytes());
        } finally { buffer.release(); }
    }

    @Test void incompleteLocalTriplesAreRejectedBeforeSending() {
        assertThrows(IllegalArgumentException.class,
            () -> new KontraStandersPayload(7, new int[]{42}, new float[]{1, 2}));
    }

    @Test void nonFiniteWireLocalsCannotPoisonWalkingInterpolation() {
        for (float bad : new float[]{Float.NaN, Float.POSITIVE_INFINITY, Float.NEGATIVE_INFINITY}) {
            for (int axis = 0; axis < 3; axis++) {
                var buffer = buffer();
                try {
                    buffer.writeLong(7);
                    buffer.writeVarInt(1);
                    buffer.writeVarInt(42);
                    for (int i = 0; i < 3; i++) buffer.writeFloat(i == axis ? bad : 0);
                    assertThrows(IllegalArgumentException.class, () -> KontraStandersPayload.CODEC.decode(buffer));
                } finally { buffer.release(); }
            }
        }
    }

    private static RegistryFriendlyByteBuf buffer() {
        return new RegistryFriendlyByteBuf(Unpooled.buffer(), RegistryAccess.EMPTY);
    }
}

package com.koper.koper_lib.kender;

import com.koper.koper_lib.network.KontraStandersPayload;
import net.minecraft.world.phys.Vec3;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class KenderStandersTest {
    private static final long START = 1_000_000_000L;

    @Test void walkingSmoothingDoesNotDependOnRenderFrequency() {
        var slow = moving();
        var fast = moving();
        for (int i = 1; i <= 12; i++) fast.sample(42, START + 50_000_000L + i * 4_000_000L);
        var expected = slow.sample(42, START + 98_000_000L);
        assertEquals(expected.local().x, fast.sample(42, START + 98_000_000L).local().x, 1e-12);
    }

    @Test void multipleRenderPassesAtOneTimeDoNotMoveTheEntity() {
        var state = moving();
        var first = state.sample(42, START + 75_000_000L);
        assertEquals(first, state.sample(42, START + 75_000_000L));
        assertTrue(first.local().x > 0 && first.local().x < 1);
    }

    @Test void expiredSampleCannotPullAReappearingEntityFromItsOldPosition() {
        var state = moving();
        state.accept(packet(7, 8), START + 1_000_000_000L, id -> {});
        assertEquals(new Vec3(8, 0, 0), state.sample(42, START + 1_000_000_000L).local());
    }

    @Test void bodyIdentityKeepsAllLongBits() {
        var state = new KenderStanders();
        long body = (1L << 53) + 1;
        state.accept(packet(body, 3), START, id -> {});
        assertEquals(body, state.sample(42, START).body());
    }

    @Test void removingOneBodyPreservesOtherBodiesAndClearForgetsTheSession() {
        var state = new KenderStanders();
        state.accept(packet(7, 0), START, id -> {});
        state.accept(new KontraStandersPayload(8, new int[]{43}, new float[]{1, 0, 0}), START, id -> {});
        state.removeBody(7, id -> {});
        assertNull(state.sample(42, START));
        assertNotNull(state.sample(43, START));
        state.clear();
        assertNull(state.sample(43, START));
    }

    @Test void staleEntriesExpireWithoutBeingRendered() {
        var state = new KenderStanders();
        state.accept(packet(7, 0), START, id -> {});
        state.accept(new KontraStandersPayload(8, new int[]{43}, new float[]{1, 0, 0}), START + 600_000_000L, id -> {});
        assertNull(state.sample(42, START + 600_000_000L));
    }

    @Test void bodyZeroReleasesTheListedEntities() {
        var state = moving();
        java.util.List<Integer> released = new java.util.ArrayList<>();
        state.accept(new KontraStandersPayload(0, new int[]{42, 99}, new float[6]), START + 60_000_000L, released::add);
        assertEquals(java.util.List.of(42), released);
        assertNull(state.sample(42, START + 60_000_000L));
    }

    @Test void stepIsTheWalkOnTheBodyNotTheBodyTravel() {
        var state = moving();
        assertEquals(1.0, state.sample(42, START + 60_000_000L).stepPerTick(), 1e-9);
        java.util.List<Integer> released = new java.util.ArrayList<>();
        state.expire(START + 600_000_000L, released::add);
        assertEquals(java.util.List.of(42), released);
    }

    private static KenderStanders moving() {
        var state = new KenderStanders();
        state.accept(packet(7, 0), START, id -> {});
        state.accept(packet(7, 1), START + 50_000_000L, id -> {});
        return state;
    }

    private static KontraStandersPayload packet(long body, float x) {
        return new KontraStandersPayload(body, new int[]{42}, new float[]{x, 0, 0});
    }
}

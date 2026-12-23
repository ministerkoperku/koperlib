package com.koper.koper_lib.physics.scope;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class KhysScopeTest {

    @AfterEach
    void reset() {
        KhysScope.resetThread();
    }

    @Test
    void nestedEntryKeepsTheOuterScopeActive() {
        try (var outer = KhysScope.GRID_PLACEMENT.enter()) {
            KhysScope.GRID_PLACEMENT.run(() -> assertTrue(KhysScope.GRID_PLACEMENT.active()));
            assertTrue(KhysScope.GRID_PLACEMENT.active());
        }
        assertFalse(KhysScope.GRID_PLACEMENT.active());
    }

    @Test
    void scopesAreIndependent() {
        try (var assembly = KhysScope.ASSEMBLY.enter()) {
            assertTrue(KhysScope.ASSEMBLY.active());
            assertFalse(KhysScope.REAL_WORLD_LOOKUP.active());
        }
    }

    @Test
    void anExceptionStillLeavesTheScope() {
        assertThrows(IllegalArgumentException.class, () -> KhysScope.REAL_WORLD_LOOKUP.run(() -> {
            throw new IllegalArgumentException("boom");
        }));
        assertEquals(0, KhysScope.REAL_WORLD_LOOKUP.depth());
    }

    @Test
    void closingTwiceFailsLoudAndKeepsTheOuterDepth() {
        try (var outer = KhysScope.ASSEMBLY.enter()) {
            var inner = KhysScope.ASSEMBLY.enter();
            inner.close();
            assertThrows(IllegalStateException.class, inner::close);
            assertTrue(KhysScope.ASSEMBLY.active());
        }
    }

    @Test
    void closingOnAnotherThreadFailsLoud() throws InterruptedException {
        var entered = KhysScope.TERRAIN_SCAN.enter();
        var failure = new AtomicReference<Throwable>();
        var other = new Thread(() -> {
            try { entered.close(); } catch (Throwable t) { failure.set(t); }
        });
        other.start();
        other.join();
        assertInstanceOf(IllegalStateException.class, failure.get());
        assertTrue(KhysScope.TERRAIN_SCAN.active());
        entered.close();
        assertFalse(KhysScope.TERRAIN_SCAN.active());
    }

    @Test
    void threadsDoNotShareScopes() throws InterruptedException {
        try (var mine = KhysScope.ENTITY_COLLISION.enter()) {
            var seen = new AtomicReference<Boolean>();
            var other = new Thread(() -> seen.set(KhysScope.ENTITY_COLLISION.active()));
            other.start();
            other.join();
            assertFalse(seen.get());
        }
    }

    @Test
    void theBoundThreadAndOthersKeepTheirOwnDepths() throws InterruptedException {
        // entered before binding, still seen after: both paths are the same array
        var early = KhysScope.ASSEMBLY.enter();
        KhysScope.bindCurrentThread();
        assertTrue(KhysScope.ASSEMBLY.active());
        early.close();
        assertFalse(KhysScope.ASSEMBLY.active());
        try (var mine = KhysScope.WORLD_PLACEMENT.enter()) {
            var seen = new AtomicReference<Boolean>();
            var other = new Thread(() -> {
                seen.set(KhysScope.WORLD_PLACEMENT.active());
                try (var theirs = KhysScope.TERRAIN_SCAN.enter()) {
                    KhysScope.bindCurrentThread();   // steals the binding while we are in a scope
                }
            });
            other.start();
            other.join();
            assertFalse(seen.get(), "another thread saw the bound thread's scope");
            assertTrue(KhysScope.WORLD_PLACEMENT.active(), "losing the binding lost the scope");
            assertFalse(KhysScope.TERRAIN_SCAN.active());
        }
        assertFalse(KhysScope.WORLD_PLACEMENT.active());
    }
}

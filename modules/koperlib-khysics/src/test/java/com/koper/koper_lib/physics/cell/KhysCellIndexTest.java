package com.koper.koper_lib.physics.cell;

import it.unimi.dsi.fastutil.longs.LongList;
import net.minecraft.core.BlockPos;
import org.junit.jupiter.api.Test;

import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class KhysCellIndexTest {

    @Test
    void forgetDropsLogicalAndPhysicalCellsOfOneBody() {
        var index = new KhysCellIndex();
        var cells = index.write("overworld");
        cells.putLogical(10L, 1, BlockPos.ZERO);
        cells.putLogical(11L, 2, BlockPos.ZERO);
        cells.addPhysical(100L, 1);
        cells.addPhysical(100L, 2);
        cells.addPhysical(101L, 1);

        index.forget("overworld", 1, LongList.of(10L), LongList.of(100L, 101L));

        var read = index.read("overworld");
        assertNull(read.logical(10L));
        assertEquals(2, read.logical(11L).kontraId());
        assertEquals(1, read.ownerCount(100L));
        assertEquals(2, read.owner(100L, 0));
        assertFalse(read.hasPhysical(101L));
    }

    // whatever the caller knows or forgot, nothing of the body stays and nobody else loses a cell
    @Test
    void forgetLeavesNothingBehindWhateverTheCallerKnew() {
        var rng = new java.util.Random(7);
        for (int round = 0; round < 200; round++) {
            var index = new KhysCellIndex();
            var cells = index.write("overworld");
            var logical = new java.util.HashMap<Long, Long>();
            var physical = new java.util.HashMap<Long, java.util.Set<Long>>();
            for (int i = 0; i < 300; i++) {
                long cell = rng.nextInt(60), body = 1 + rng.nextInt(5);
                switch (rng.nextInt(5)) {
                    case 0 -> { cells.putLogical(cell, body, BlockPos.ZERO); logical.put(cell, body); }
                    case 1 -> { cells.removeLogical(cell, body); logical.remove(cell, body); }
                    case 2, 3 -> { cells.addPhysical(cell, body); physical.computeIfAbsent(cell, c -> new java.util.HashSet<>()).add(body); }
                    default -> { cells.removePhysical(cell, body); if (physical.containsKey(cell)) physical.get(cell).remove(body); }
                }
            }
            for (long body = 1; body <= 5; body++) {
                long gone = body;
                var known = new it.unimi.dsi.fastutil.longs.LongArrayList();
                for (long cell = 0; cell < 60; cell++) if (rng.nextInt(3) > 0) known.add(cell);
                index.forget("overworld", gone, known, known);
                logical.values().removeIf(owner -> owner == gone);
                physical.values().forEach(owners -> owners.remove(gone));
                for (long cell = 0; cell < 60; cell++) {
                    var at = cells.logical(cell);
                    assertEquals(logical.get(cell), at == null ? null : at.kontraId());
                    var owners = new java.util.HashSet<Long>();
                    for (int i = 0; i < cells.ownerCount(cell); i++) owners.add(cells.owner(cell, i));
                    assertEquals(physical.getOrDefault(cell, java.util.Set.of()), owners);
                }
            }
            assertFalse(cells.hasAnyPhysical());
        }
    }

    // 20 000 bodies cleared at once walked every cell of the level for each of them: ten minutes
    @Test
    void forgettingManyBodiesDoesNotWalkTheLevelForEach() {
        var index = new KhysCellIndex();
        var cells = index.write("overworld");
        int bodies = 20_000;
        for (int b = 1; b <= bodies; b++) for (int c = 0; c < 3; c++) {
            cells.putLogical(b * 3L + c, b, BlockPos.ZERO);
            cells.addPhysical(b * 3L + c, b);
        }
        assertTimeout(java.time.Duration.ofSeconds(5), () -> {
            for (int b = 1; b <= bodies; b++) {
                var own = LongList.of(b * 3L, b * 3L + 1, b * 3L + 2);
                index.forget("overworld", b, own, own);
            }
        });
        assertFalse(cells.hasAnyPhysical());
    }

    @Test
    void removingALogicalCellNeedsItsOwner() {
        var cells = new KhysCellIndex().write("overworld");
        cells.putLogical(5L, 7, BlockPos.ZERO);
        cells.removeLogical(5L, 8);
        assertEquals(7, cells.logical(5L).kontraId());
        cells.removeLogical(5L, 7);
        assertNull(cells.logical(5L));
    }

    @Test
    void overlappingOwnersAreWalkedInOrder() {
        var cells = new KhysCellIndex().write("overworld");
        cells.addPhysical(1L, 3);
        cells.addPhysical(1L, 4);
        cells.addPhysical(1L, 4);
        assertEquals(2, cells.ownerCount(1L));
        assertEquals(3, cells.owner(1L, 0));
        assertEquals(4, cells.owner(1L, 1));
        cells.removePhysical(1L, 3);
        assertEquals(1, cells.ownerCount(1L));
        assertEquals(4, cells.owner(1L, 0));
        assertEquals(0, cells.ownerCount(2L));
    }

    @Test
    void anotherThreadReadsNothingAndCannotWrite() throws InterruptedException {
        var index = new KhysCellIndex();
        index.write("overworld").addPhysical(1L, 3);
        var read = new AtomicReference<Object>("unset");
        var writeFailure = new AtomicReference<Throwable>();
        var other = new Thread(() -> {
            read.set(index.read("overworld"));
            try { index.write("overworld"); } catch (Throwable t) { writeFailure.set(t); }
        }, "foreign-reader");
        other.start();
        other.join();
        assertNull(read.get());
        assertInstanceOf(IllegalStateException.class, writeFailure.get());
        assertTrue(index.read("overworld").hasPhysical(1L));
    }

    @Test
    void clearLetsANewServerThreadOwnTheLevel() throws InterruptedException {
        var index = new KhysCellIndex();
        index.write("overworld").addPhysical(1L, 3);
        index.clear();
        var owned = new AtomicReference<Boolean>();
        var next = new Thread(() -> {
            index.write("overworld").addPhysical(2L, 4);
            owned.set(index.read("overworld").hasPhysical(2L));
        });
        next.start();
        next.join();
        assertTrue(owned.get());
    }

    @Test
    void emptySectionMemoNeverHidesACellAddedLater() {
        var physical = new KhysCellIndex.Physical();
        long a = net.minecraft.core.BlockPos.asLong(3, 70, 5);
        long sameSection = net.minecraft.core.BlockPos.asLong(4, 71, 6);
        long otherSection = net.minecraft.core.BlockPos.asLong(40, 70, 5);
        assertEquals(0, physical.ownerCount(a));          // remembers the section as empty
        physical.add(sameSection, 7);
        assertEquals(1, physical.ownerCount(sameSection)); // the add must clear that memo
        assertEquals(0, physical.ownerCount(a));
        physical.add(otherSection, 8);
        physical.add(otherSection, 9);                     // overlap: no second section count
        physical.remove(otherSection, 8);
        assertEquals(1, physical.ownerCount(otherSection));
        assertEquals(9, physical.owner(otherSection, 0));
        physical.remove(otherSection, 9);
        assertEquals(0, physical.ownerCount(otherSection));
        physical.remove(sameSection, 7);
        assertFalse(physical.contains(sameSection));
        physical.add(a, 7);                                // section empty again, then refilled
        assertTrue(physical.contains(a));
        physical.removeAll(7);
        assertEquals(0, physical.ownerCount(a));
        assertEquals(0, physical.size());
    }

    @Test
    void rememberedMissNeverHidesALevelCreatedLater() {
        var index = new KhysCellIndex();
        String nether = "nether", over = "overworld", end = "end";
        index.write(over).putLogical(1L, 3, BlockPos.ZERO);
        // two slots: alternate between a level with cells and one without, then a third key
        for (int i = 0; i < 3; i++) {
            assertNull(index.read(nether));
            assertEquals(3, index.read(over).logical(1L).kontraId());
        }
        assertNull(index.read(end));
        assertEquals(3, index.read(over).logical(1L).kontraId());
        assertNull(index.read(nether));
        index.write(nether).putLogical(2L, 4, BlockPos.ZERO);
        assertEquals(4, index.read(nether).logical(2L).kontraId(), "a remembered miss outlived the level's creation");
        assertEquals(3, index.read(over).logical(1L).kontraId());
        index.clear();
        assertNull(index.read(over));
    }
}

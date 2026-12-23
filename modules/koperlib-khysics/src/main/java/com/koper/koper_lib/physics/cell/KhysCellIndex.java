package com.koper.koper_lib.physics.cell;

import com.koper.koper_lib.coremod.KoperCore;
import it.unimi.dsi.fastutil.longs.Long2LongOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongArrayList;
import it.unimi.dsi.fastutil.longs.LongIterable;
import it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap;
import net.minecraft.core.BlockPos;

import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Which body owns a cell, per level: logical cells in the grid region and physical cells in the world.
 *
 * <p>Both indexes are plain fastutil maps, written on the server thread while bodies move. They used
 * to be readable from any thread through the {@code ServerLevel} block mixins, and a read during a
 * rehash can throw or return garbage. Every access now checks the thread the level was first indexed
 * on: a foreign read sees no body there and logs one loud error per thread, a foreign write throws.
 */
public final class KhysCellIndex {

    public record GridCell(long kontraId, BlockPos local) {}

    private final Map<String, Cells> levels = new ConcurrentHashMap<>();
    private static final Set<String> FOREIGN_READERS = ConcurrentHashMap.newKeySet();

    /** The level's cells, or null when nothing was ever indexed there or the caller is on a foreign thread. */
    public Cells read(String levelKey) {
        // the same few level keys (identical String instances from KhysWorlds) ask millions of times:
        // remember the last two answers and compare by identity before the concurrent map. misses are
        // remembered too, a level with no cells at all (nether, end) used to hit the map on every
        // getBlockState. creating a level's cells bumps gen, which retires every remembered answer,
        // even one a slow reader stores after the creation
        int g = gen.get();
        LastRead a = this.last;
        Cells cells;
        if (a != null && a.key() == levelKey && a.gen() == g) cells = a.cells();
        else {
            LastRead b = this.prev;
            if (b != null && b.key() == levelKey && b.gen() == g) {
                cells = b.cells();
                this.prev = a;
                this.last = b;
            } else {
                cells = levels.get(levelKey);
                this.prev = a;
                this.last = new LastRead(levelKey, cells, g);
            }
        }
        return cells != null && cells.readable() ? cells : null;
    }

    private record LastRead(String key, Cells cells, int gen) {}
    private volatile LastRead last, prev;
    private final java.util.concurrent.atomic.AtomicInteger gen = new java.util.concurrent.atomic.AtomicInteger();

    /** The level's cells for writing, created on first use; the creating thread becomes the owner. */
    public Cells write(String levelKey) {
        Cells cells = levels.get(levelKey);
        if (cells == null) {
            cells = levels.computeIfAbsent(levelKey, ignored -> new Cells(Thread.currentThread()));
            // after the put: a remembered "nothing here" must not outlive it
            gen.incrementAndGet();
        }
        cells.checkWriter();
        return cells;
    }

    /**
     * Forgets every logical and physical cell of the body. The caller passes the cells it knows of; only a
     * body with more than those left costs a walk over every cell of the level.
     */
    public void forget(String levelKey, long body, LongIterable knownLogical, LongIterable knownPhysical) {
        Cells cells = levels.get(levelKey);
        if (cells == null) return;
        cells.checkWriter();
        for (var it = knownLogical.iterator(); it.hasNext(); ) cells.removeLogical(it.nextLong(), body);
        for (var it = knownPhysical.iterator(); it.hasNext(); ) cells.physical.remove(it.nextLong(), body);
        if (cells.logicalHeld.get(body) > 0) {
            cells.logical.long2ObjectEntrySet().removeIf(e -> e.getValue().kontraId() == body);
            cells.logicalHeld.remove(body);
        }
        cells.physical.removeAll(body);
    }

    public void clear() {
        levels.clear();
        last = null;
        prev = null;
        gen.incrementAndGet();
    }

    public static final class Cells {
        private final Thread owner;
        private final Long2ObjectOpenHashMap<GridCell> logical = new Long2ObjectOpenHashMap<>();
        private final Physical physical = new Physical();
        // how many logical cells each body has
        private final Long2IntOpenHashMap logicalHeld = new Long2IntOpenHashMap();
        // highest z any logical cell ever had. never shrinks, so it is a safe bound: a world write
        // further out than this can't touch a grid and skips every lookup (most writes, every tick)
        private int maxLogicalZ = Integer.MIN_VALUE;

        private Cells(Thread owner) {
            this.owner = owner;
        }

        private boolean readable() {
            Thread current = Thread.currentThread();
            if (current == owner) return true;
            if (FOREIGN_READERS.add(current.getName()))
                KoperCore.LOGGER.error("[Khysics] cell index read from thread {} (owner {}): physics blocks are invisible "
                    + "to it. Report this with the stack trace.", current.getName(), owner.getName(), new Throwable("foreign read"));
            return false;
        }

        private void checkWriter() {
            if (Thread.currentThread() != owner)
                throw new IllegalStateException("Khysics cell index written from " + Thread.currentThread().getName()
                    + ", owned by " + owner.getName());
        }

        /** False when no logical cell can be at or next to z, so callers can skip the lookups. */
        public boolean mayHaveLogicalNear(int z) {
            return z - 1 <= maxLogicalZ;
        }

        public GridCell logical(long gridPacked) {
            // same bound as above: a world-side read (every getBlockState) never needs the map
            if (BlockPos.getZ(gridPacked) > maxLogicalZ) return null;
            return logical.get(gridPacked);
        }

        public void putLogical(long gridPacked, long body, BlockPos local) {
            checkWriter();
            GridCell before = logical.put(gridPacked, new GridCell(body, local.immutable()));
            if (before == null || before.kontraId() != body) {
                if (before != null) release(logicalHeld, before.kontraId());
                logicalHeld.addTo(body, 1);
            }
            int z = BlockPos.getZ(gridPacked);
            if (z > maxLogicalZ) maxLogicalZ = z;
        }

        /** Removes the logical cell only when this body owns it. */
        public void removeLogical(long gridPacked, long body) {
            checkWriter();
            GridCell cell = logical.get(gridPacked);
            if (cell == null || cell.kontraId() != body) return;
            logical.remove(gridPacked);
            release(logicalHeld, body);
        }

        public boolean hasAnyPhysical() {
            return physical.size() > 0;
        }

        public boolean hasPhysical(long cell) {
            return physical.contains(cell);
        }

        /** Number of bodies whose physical projection covers the cell; walk them with {@link #owner}. */
        public int ownerCount(long cell) {
            return physical.ownerCount(cell);
        }

        public long owner(long cell, int i) {
            return physical.owner(cell, i);
        }

        public void addPhysical(long cell, long body) {
            checkWriter();
            physical.add(cell, body);
        }

        public void removePhysical(long cell, long body) {
            checkWriter();
            physical.remove(cell, body);
        }

        public void removePhysicalAll(long body) {
            checkWriter();
            physical.removeAll(body);
        }
    }

    private static void release(Long2IntOpenHashMap held, long body) {
        if (held.addTo(body, -1) <= 1) held.remove(body);
    }

    /** One owner per cell in a primitive map, the rare overlaps of rotated bodies in a side list. */
    public static final class Physical {
        private final Long2LongOpenHashMap primary = new Long2LongOpenHashMap();
        private final Long2ObjectOpenHashMap<LongArrayList> overlaps = new Long2ObjectOpenHashMap<>();
        // cells per chunk section, and the last section a lookup found empty. every world getBlockState
        // asks ownerCount, neighbour updates ask the same section over and over, and the big cell map is a
        // cache miss each time (6 % of the server thread in an omni profile). a miss in an empty section
        // now costs a compare
        private final it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap sections = new it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap();
        // how many cells each body covers, so destroying one looks for leftovers only when there are some
        private final Long2IntOpenHashMap held = new Long2IntOpenHashMap();
        private long lastEmptySection;
        private boolean lastEmptyValid;

        public Physical() {
            primary.defaultReturnValue(0L);
        }

        private boolean sectionEmpty(long cell) {
            long section = net.minecraft.core.SectionPos.blockToSection(cell);
            if (lastEmptyValid && section == lastEmptySection) return true;
            if (sections.containsKey(section)) return false;
            lastEmptySection = section;
            lastEmptyValid = true;
            return true;
        }

        private void cellAdded(long cell) {
            long section = net.minecraft.core.SectionPos.blockToSection(cell);
            sections.addTo(section, 1);
            if (lastEmptyValid && section == lastEmptySection) lastEmptyValid = false;
        }

        private void cellRemoved(long cell) {
            long section = net.minecraft.core.SectionPos.blockToSection(cell);
            if (sections.addTo(section, -1) <= 1) sections.remove(section);
        }

        public boolean contains(long cell) {
            return !sectionEmpty(cell) && primary.get(cell) != 0L;
        }

        public int size() {
            return primary.size();
        }

        public boolean hasOverlaps() {
            return !overlaps.isEmpty();
        }

        public int ownerCount(long cell) {
            if (sectionEmpty(cell) || primary.get(cell) == 0L) return 0;
            LongArrayList more = overlaps.get(cell);
            return 1 + (more == null ? 0 : more.size());
        }

        public long owner(long cell, int i) {
            return i == 0 ? primary.get(cell) : overlaps.get(cell).getLong(i - 1);
        }

        // authoritative: forget this body everywhere. removing by a recomputed cell set only works if the
        // pose never moved since it was indexed, and a body that moved and then got destroyed (which is
        // exactly what the lift does when it picks something up) left its old cells in here
        public void removeAll(long body) {
            if (held.get(body) <= 0) return;
            LongArrayList dead = new LongArrayList();
            for (var e : primary.long2LongEntrySet()) if (e.getLongValue() == body) dead.add(e.getLongKey());
            for (int i = 0; i < dead.size(); i++) remove(dead.getLong(i), body);
            dead.clear();
            for (var e : overlaps.long2ObjectEntrySet()) if (e.getValue().contains(body)) dead.add(e.getLongKey());
            for (int i = 0; i < dead.size(); i++) remove(dead.getLong(i), body);
        }

        public void add(long cell, long body) {
            long first = primary.get(cell);
            if (first == 0L) { primary.put(cell, body); cellAdded(cell); held.addTo(body, 1); return; }
            if (first == body) return;
            LongArrayList more = overlaps.computeIfAbsent(cell, ignored -> new LongArrayList(2));
            if (more.contains(body)) return;
            more.add(body);
            held.addTo(body, 1);
        }

        public void remove(long cell, long body) {
            long first = primary.get(cell);
            if (first == body) {
                release(held, body);
                LongArrayList more = overlaps.get(cell);
                if (more == null || more.isEmpty()) {
                    primary.remove(cell);
                    overlaps.remove(cell);
                    cellRemoved(cell);
                } else {
                    primary.put(cell, more.removeLong(more.size() - 1));
                    if (more.isEmpty()) overlaps.remove(cell);
                }
                return;
            }
            LongArrayList more = overlaps.get(cell);
            if (more == null) return;
            if (more.rem(body)) release(held, body);
            if (more.isEmpty()) overlaps.remove(cell);
        }
    }
}

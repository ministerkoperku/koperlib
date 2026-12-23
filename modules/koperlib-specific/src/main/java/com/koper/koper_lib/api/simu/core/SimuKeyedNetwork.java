package com.koper.koper_lib.api.simu.core;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * {@link SimuNetwork} addressed by the caller's keys (block positions, body+pos pairs, ...) instead
 * of dense ids. Ids still move on removal; this class keeps the map in step so callers never see them.
 */
public final class SimuKeyedNetwork<K> {
    private final SimuNetwork network = new SimuNetwork();
    private final Map<K, Integer> ids = new HashMap<>();
    private final List<K> keys = new ArrayList<>();
    // nodes that are not here right now (chunk unloaded, world just loaded): they come back with their
    // node instead of being lost or spilled. an unload keeps the node's setup too. a burner that came
    // back from a chunk reload with its amount but without its inflow just went cold
    private final Map<K, Kept> pending = new HashMap<>();

    // what a closed edge carried before (valves, switches), so opening it restores that and not some
    // preset's default. keyed both ways round; dropped with either end or the edge
    private final Map<Pair<K>, Double> closed = new HashMap<>();

    private record Pair<K>(K a, K b) {
        boolean has(K k) { return a.equals(k) || b.equals(k); }
        @Override public boolean equals(Object o) {
            return o instanceof Pair<?> p && (a.equals(p.a) && b.equals(p.b) || a.equals(p.b) && b.equals(p.a));
        }
        @Override public int hashCode() { return a.hashCode() ^ b.hashCode(); }
    }

    private record Kept(double amount, double inflow, double burst, double relaxRate, double relaxTarget) {
        static Kept amountOnly(double amount) { return new Kept(amount, 0, Double.POSITIVE_INFINITY, 0, 0); }
        Kept withAmount(double value) { return new Kept(value, inflow, burst, relaxRate, relaxTarget); }
        boolean empty() { return !(amount > 0) && inflow == 0 && burst == Double.POSITIVE_INFINITY && relaxRate == 0; }
    }

    public SimuNetwork network() { return network; }
    public SimuGraph graph() { return network.graph(); }

    public boolean contains(K key) { return ids.containsKey(key); }
    public int size() { return keys.size(); }
    /** -1 when absent. Valid until the next removal. */
    public int id(K key) { Integer id = ids.get(key); return id == null ? -1 : id; }
    public K key(int id) { return keys.get(id); }

    public void setSurface(K key, double surface) {
        int id = id(key);
        if (id < 0) return;
        SimuGraph g = network.graph();
        double s = Double.isFinite(surface) ? Math.max(0, surface) : 0;
        if (g.surface(id) != s) { g.setSurface(id, s); network.wake(id); }
    }

    /** Adds the node or, if it exists, updates capacity and height and keeps its amount. */
    public int put(K key, double capacity, double height) {
        Integer old = ids.get(key);
        SimuGraph g = network.graph();
        if (old != null) {
            if (g.capacity(old) != capacity) g.setCapacity(old, capacity);
            double h = Double.isFinite(height) ? height : 0;
            if (g.height(old) != h) { g.height[old] = h; network.wake(old); }
            return old;
        }
        int id = g.addNode(capacity, height);
        ids.put(key, id);
        keys.add(key);
        Kept kept = pending.remove(key);
        if (kept != null) {
            network.setAmount(id, kept.amount());
            if (kept.inflow() != 0) network.setInflow(id, kept.inflow());
            if (kept.burst() != Double.POSITIVE_INFINITY) g.setBurst(id, kept.burst());
            if (kept.relaxRate() != 0) network.setRelax(id, kept.relaxRate(), kept.relaxTarget());
        }
        return id;
    }

    /** Removes the node with its edges and returns what it held (0 when absent), for the caller to spill. */
    public double remove(K key) {
        Integer id = ids.remove(key);
        if (id == null) return 0;
        if (!closed.isEmpty()) closed.keySet().removeIf(p -> p.has(key));
        // neighbours lose a path: wake them before the island id goes stale
        network.wake(id);
        double held = network.graph().removeNode(id, (from, to) -> {
            K moved = keys.get(from);
            keys.set(to, moved);
            ids.put(moved, to);
        });
        keys.remove(keys.size() - 1);
        return held;
    }

    /**
     * Takes the node out like {@link #remove} but keeps its amount, inflow, burst and relax for when the
     * key is put again (edges are not kept: {@code SimuBlocks.place} links them anew). For chunk
     * unloads; a broken block should use {@link #remove} and spill what it returns.
     */
    public void unload(K key) {
        Integer id = ids.get(key);
        if (id == null) return;
        SimuGraph g = network.graph();
        Kept kept = new Kept(g.amount(id), g.inflow(id), g.burst(id), g.relaxRate(id), g.relaxTarget(id));
        remove(key);
        if (!kept.empty()) pending.put(key, kept);
    }

    /** Every amount worth saving: live nodes and unloaded ones. Zero amounts are left out. */
    public Map<K, Double> amounts() {
        Map<K, Double> out = new HashMap<>();
        for (var e : pending.entrySet()) if (e.getValue().amount() > 0) out.put(e.getKey(), e.getValue().amount());
        SimuGraph g = network.graph();
        for (int i = 0; i < keys.size(); i++) {
            double a = g.amount(i);
            if (a > 0) out.put(keys.get(i), a);
        }
        return out;
    }

    /** Loads saved amounts. Live nodes take theirs now, the rest when they are put. */
    public void restore(Map<K, Double> saved) {
        for (var e : saved.entrySet()) {
            double a = e.getValue() == null ? 0 : e.getValue();
            if (!(a > 0)) continue;
            int id = id(e.getKey());
            if (id >= 0) network.setAmount(id, a);
            else pending.merge(e.getKey(), Kept.amountOnly(a), (old, fresh) -> old.withAmount(a));
        }
    }

    /** Forgets kept amounts, for example of blocks that turned out to be gone. */
    public void dropPending(K key) { pending.remove(key); }
    public int pendingCount() { return pending.size(); }
    /** Whether the key has kept contents or setup waiting for it (unloaded, or restored from a save). */
    public boolean isPending(K key) { return pending.containsKey(key); }

    /** Connects a and b, or updates the conductance of their edge. Returns the edge id, -1 if either is missing. */
    public int connect(K a, K b, double conductance) {
        int ia = id(a), ib = id(b);
        if (ia < 0 || ib < 0 || ia == ib) return -1;
        int e = network.graph().findEdge(ia, ib);
        if (e >= 0) { network.setConductance(e, conductance); return e; }
        return network.graph().addEdge(ia, ib, conductance);
    }

    public boolean disconnect(K a, K b) {
        closed.remove(new Pair<>(a, b));
        int ia = id(a), ib = id(b);
        if (ia < 0 || ib < 0) return false;
        int e = network.graph().findEdge(ia, ib);
        if (e < 0) return false;
        network.graph().removeEdge(e);
        return true;
    }

    /**
     * A valve or switch on the a-b edge. Closing sets conductance 0 and remembers what it was;
     * opening gives that back, or {@code fallback} if it was not closed through here. Opening an open
     * edge changes nothing. The islands stay as they are either way. False when there is no edge.
     */
    public boolean setOpen(K a, K b, boolean open, double fallback) {
        int e = edge(a, b);
        if (e < 0) return false;
        Pair<K> pair = new Pair<>(a, b);
        double now = network.graph().conductance(e);
        if (open) {
            Double was = closed.remove(pair);
            if (now == 0) network.setConductance(e, was != null ? was : fallback);
        } else if (now > 0) {
            closed.put(pair, now);
            network.setConductance(e, 0);
        }
        return true;
    }

    /** Edge between a and b or -1. Costs the smaller node degree, not the edge count. */
    public int edge(K a, K b) {
        int ia = id(a), ib = id(b);
        return ia < 0 || ib < 0 ? -1 : network.graph().findEdge(ia, ib);
    }

    public double amount(K key) { int id = id(key); return id < 0 ? 0 : network.graph().amount(id); }
    public double fill(K key) { int id = id(key); return id < 0 ? 0 : network.graph().fill(id); }
    public void setAmount(K key, double value) { int id = id(key); if (id >= 0) network.setAmount(id, value); }
    public void setInflow(K key, double perTick) { int id = id(key); if (id >= 0) network.setInflow(id, perTick); }
    public void setRelax(K key, double rate, double targetFill) { int id = id(key); if (id >= 0) network.setRelax(id, rate, targetFill); }
    public void setBurst(K key, double fill) { int id = id(key); if (id >= 0) network.graph().setBurst(id, fill); }

    public int tick() { return network.tick(); }
    public int tick(long budgetNanos) { return network.tick(budgetNanos); }
}

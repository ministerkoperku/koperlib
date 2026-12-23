package com.koper.koper_lib.api.simu.kinetic;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Rotation networks: shafts, gears, belts. Not diffusion but constraints. Each link says
 * {@code speed(b) = speed(a) * ratio} (a negative ratio for meshing gears, 2 for a 1:2 gear-up).
 * Sources set a speed and bring stress capacity; consumers cost {@code impact * |speed|} stress.
 *
 * <p>A connected network turns when its sources agree (also around loops) and its load fits its
 * capacity. Otherwise every node in it stands still and reports why. Solving is lazy: edits mark the
 * networks dirty, the next query or {@link #solve()} redoes only those.
 */
public final class KoperKinetics<K> {
    public enum State { TURNING, UNPOWERED, CONFLICT, OVERSTRESSED }

    /** What a node sees after solving. {@code network} stays until an edit touches that network. */
    public record Status(double speed, State state, int network, double stress, double capacity) {}

    private static final class Node<K> {
        final K key;
        double sourceSpeed = Double.NaN;  // NaN = not a source
        double capacity;
        double impact;
        final List<Link<K>> links = new ArrayList<>(2);
        // solver scratch: speed per unit of network scale, and which solve pass wrote it
        double factor;
        int pass;
        Status status;
        Node(K key) { this.key = key; }
    }

    private record Link<K>(Node<K> a, Node<K> b, double ratio) {
        Node<K> other(Node<K> n) { return n == a ? b : a; }
        // speed of `other` given speed of n
        double carry(Node<K> n, double speed) { return n == a ? speed * ratio : speed / ratio; }
    }

    private final Map<K, Node<K>> nodes = new HashMap<>();
    // nodes whose network has to be solved again. a removed node leaves its old neighbours here,
    // since the network may have split in two
    private final Set<Node<K>> dirty = new LinkedHashSet<>();
    private boolean allDirty;
    private int pass;
    private int nextNetwork;
    private double tolerance = 1e-6;
    private double maxSpeed = 256;

    public KoperKinetics<K> tolerance(double relative) { tolerance = Math.max(0, relative); allDirty = true; return this; }
    /** Speeds are clamped to ±this; a gear train that would exceed it is a CONFLICT. */
    public KoperKinetics<K> maxSpeed(double value) { maxSpeed = Math.max(0, value); allDirty = true; return this; }

    public void add(K key) { node(key); }

    public void remove(K key) {
        Node<K> n = nodes.remove(key);
        if (n == null) return;
        dirty.remove(n);
        for (Link<K> l : n.links) {
            Node<K> o = l.other(n);
            o.links.remove(l);
            dirty.add(o);
        }
    }

    /** {@code speed(b) = speed(a) * ratio}. Ratio 0 is refused (it would be a brake, not a gear). */
    public void link(K a, K b, double ratio) {
        if (ratio == 0 || !Double.isFinite(ratio)) throw new IllegalArgumentException("ratio must be finite and non-zero: " + ratio);
        Node<K> na = node(a), nb = node(b);
        if (na == nb) return;
        unlink(a, b);
        Link<K> l = new Link<>(na, nb, ratio);
        na.links.add(l);
        nb.links.add(l);
        dirty.add(na);
    }

    public void unlink(K a, K b) {
        Node<K> na = nodes.get(a), nb = nodes.get(b);
        if (na == null || nb == null) return;
        if (na.links.removeIf(l -> l.other(na) == nb) | nb.links.removeIf(l -> l.other(nb) == na)) {
            dirty.add(na);
            dirty.add(nb);
        }
    }

    /** A motor. Speed 0 is a source that holds the network still (a brake that counts as agreement). */
    public void source(K key, double speed, double capacity) {
        Node<K> n = node(key);
        // NaN means "not a source" in here, and a NaN capacity made every load fit (NaN > x is false)
        n.sourceSpeed = Double.isFinite(speed) ? speed : 0;
        n.capacity = Double.isFinite(capacity) ? Math.max(0, capacity) : 0;
        dirty.add(n);
    }

    public void stopSource(K key) {
        Node<K> n = nodes.get(key);
        if (n == null) return;
        n.sourceSpeed = Double.NaN;
        n.capacity = 0;
        dirty.add(n);
    }

    /** Stress per unit of speed this node costs while turning. */
    public void load(K key, double impact) {
        Node<K> n = node(key);
        n.impact = Double.isFinite(impact) ? Math.max(0, impact) : 0;
        dirty.add(n);
    }

    private static final Status NOTHING = new Status(0, State.UNPOWERED, -1, 0, 0);

    public Status status(K key) {
        solve();
        Node<K> n = nodes.get(key);
        return n == null || n.status == null ? NOTHING : n.status;
    }

    public double speed(K key) { return status(key).speed(); }

    public int size() { return nodes.size(); }

    /**
     * Re-solves the networks touched since the last solve; the others keep their answer. Cost: one
     * pass over the nodes and links of those networks.
     */
    public void solve() {
        if (allDirty) {
            allDirty = false;
            dirty.addAll(nodes.values());
        }
        if (dirty.isEmpty()) return;
        // a fresh pass number marks "visited", so the scratch fields never need clearing
        if (++pass == 0) {
            for (Node<K> n : nodes.values()) n.pass = 0;
            pass = 1;
        }
        ArrayDeque<Node<K>> queue = new ArrayDeque<>();
        List<Node<K>> members = new ArrayList<>();
        for (Node<K> start : dirty) {
            if (start.pass == pass) continue;
            solveNetwork(start, queue, members);
        }
        dirty.clear();
    }

    private void solveNetwork(Node<K> start, ArrayDeque<Node<K>> queue, List<Node<K>> members) {
        // walk the network once with a unit speed at `start`, so every node gets a factor
        members.clear();
        start.pass = pass;
        start.factor = 1.0;
        queue.add(start);
        boolean loopConflict = false;
        while (!queue.isEmpty()) {
            Node<K> n = queue.removeFirst();
            members.add(n);
            for (Link<K> l : n.links) {
                Node<K> o = l.other(n);
                double want = l.carry(n, n.factor);
                if (o.pass != pass) { o.pass = pass; o.factor = want; queue.add(o); }
                else if (!close(o.factor, want)) loopConflict = true; // a loop of gears that can't agree
            }
        }
        // sources fix the scale: all of them must ask for the same scale
        double scale = Double.NaN, capacity = 0, impactPerScale = 0;
        boolean conflict = loopConflict;
        for (Node<K> n : members) {
            impactPerScale += n.impact * Math.abs(n.factor);
            if (Double.isNaN(n.sourceSpeed)) continue;
            capacity += n.capacity;
            double asked = n.sourceSpeed / n.factor;
            if (Double.isNaN(scale)) scale = asked;
            else if (!close(scale, asked)) conflict = true;
        }
        State state;
        double stress = 0;
        if (conflict) state = State.CONFLICT;
        else if (Double.isNaN(scale) || scale == 0) state = State.UNPOWERED;
        else {
            stress = impactPerScale * Math.abs(scale);
            state = stress > capacity + 1e-9 ? State.OVERSTRESSED : State.TURNING;
            if (state == State.TURNING) {
                for (Node<K> n : members)
                    if (Math.abs(n.factor * scale) > maxSpeed * (1 + tolerance)) { state = State.CONFLICT; break; }
            }
        }
        // ids only grow, so a network that was not touched keeps an id nobody else gets
        int network = nextNetwork++ & Integer.MAX_VALUE;
        for (Node<K> n : members) {
            double v = state == State.TURNING ? n.factor * scale : 0;
            n.status = new Status(v, state, network, stress, capacity);
        }
    }

    private boolean close(double x, double y) {
        return Math.abs(x - y) <= tolerance * Math.max(1, Math.max(Math.abs(x), Math.abs(y)));
    }

    private Node<K> node(K key) {
        Node<K> n = nodes.get(key);
        if (n == null) { n = new Node<>(key); nodes.put(key, n); dirty.add(n); }
        return n;
    }
}

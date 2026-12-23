package com.koper.koper_lib.api.simu.signal;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * Signal networks: levels 0..15 that travel along directed links with a delay, like redstone or a
 * logic bus. Not diffusion: nothing flows, a node's output is a function of its inputs, and work
 * happens only when an input changes (an event queue, so a quiet network costs nothing).
 *
 * <ul>
 *   <li>{@link #wire} outputs the strongest input (minus each link's loss).</li>
 *   <li>{@link #source} outputs a fixed level and ignores inputs.</li>
 *   <li>{@link #gate} outputs whatever its {@link Gate} computes from the inputs, in link order.</li>
 * </ul>
 *
 * A link with delay 0 delivers in the same tick. A loop of zero-delay links that never settles
 * (a NOT gate feeding itself) is cut after {@link #MAX_EVALS_PER_TICK} evaluations of one node in
 * one tick, reported through {@link #onOscillation}, and carries on next tick.
 */
public final class KoperSignals<K> {
    public static final int MAX_LEVEL = 15;
    public static final int MAX_EVALS_PER_TICK = 64;

    /** A gate's rule. {@code inputs[0..count)} are the levels arriving on its links, in link order. */
    @FunctionalInterface
    public interface Gate { int apply(int[] inputs, int count); }

    public static final Gate OR = (in, n) -> { int m = 0; for (int i = 0; i < n; i++) m = Math.max(m, in[i]); return m; };
    public static final Gate AND = (in, n) -> {
        if (n == 0) return 0;
        int m = MAX_LEVEL;
        for (int i = 0; i < n; i++) m = Math.min(m, in[i]);
        return m;
    };
    public static final Gate NOT = (in, n) -> OR.apply(in, n) > 0 ? 0 : MAX_LEVEL;
    public static final Gate XOR = (in, n) -> { int on = 0; for (int i = 0; i < n; i++) if (in[i] > 0) on++; return on % 2 == 1 ? MAX_LEVEL : 0; };

    @FunctionalInterface
    public interface ChangeListener<K> { void changed(K key, int before, int after); }

    private enum Kind { WIRE, SOURCE, GATE }

    private static final class Node<K> {
        final K key;
        Kind kind = Kind.WIRE;
        Gate gate;
        int fixed;
        int output;
        final List<Link<K>> in = new ArrayList<>(2);
        final List<Link<K>> out = new ArrayList<>(2);
        // which tick the eval counter belongs to
        long evalTick = -1;
        int evals;
        boolean removed;
        Node(K key) { this.key = key; }
    }

    private record Link<K>(Node<K> from, Node<K> to, int delay, int loss) {}

    private final Map<K, Node<K>> nodes = new HashMap<>();
    // tick -> nodes to re-evaluate then. a set, so ten inputs changing at once evaluate a node once
    private final TreeMap<Long, LinkedHashSet<Node<K>>> due = new TreeMap<>();
    private long now;
    private int[] scratch = new int[8];
    private ChangeListener<K> onChange = (k, a, b) -> {};
    private java.util.function.Consumer<K> onOscillation = k -> {};

    public KoperSignals<K> onChange(ChangeListener<K> listener) { onChange = listener; return this; }
    public KoperSignals<K> onOscillation(java.util.function.Consumer<K> listener) { onOscillation = listener; return this; }

    public void wire(K key) { set(key, Kind.WIRE, null, 0); }

    public void source(K key, int level) { set(key, Kind.SOURCE, null, clamp(level)); }

    public void gate(K key, Gate gate) {
        if (gate == null) throw new IllegalArgumentException("gate");
        set(key, Kind.GATE, gate, 0);
    }

    /** {@code from} feeds {@code to} after {@code delay} ticks, {@code loss} levels weaker. Replaces an older link. */
    public void link(K from, K to, int delay, int loss) {
        if (delay < 0) throw new IllegalArgumentException("delay must be >= 0: " + delay);
        Node<K> a = node(from), b = node(to);
        if (a == b) {
            // a node feeding itself is fine for gates (a clock), pointless for the rest
            if (a.kind != Kind.GATE) return;
        }
        unlink(from, to);
        Link<K> l = new Link<>(a, b, delay, Math.clamp(loss, 0, MAX_LEVEL));
        a.out.add(l);
        b.in.add(l);
        schedule(b, now + delay);
    }

    public void unlink(K from, K to) {
        Node<K> a = nodes.get(from), b = nodes.get(to);
        if (a == null || b == null) return;
        if (a.out.removeIf(l -> l.to() == b)) {
            b.in.removeIf(l -> l.from() == a);
            schedule(b, now);
        }
    }

    public void remove(K key) {
        Node<K> n = nodes.remove(key);
        if (n == null) return;
        n.removed = true;
        for (Link<K> l : n.in) l.from().out.remove(l);
        for (Link<K> l : n.out) {
            l.to().in.remove(l);
            schedule(l.to(), now);
        }
    }

    /** The node's current output; 0 for an unknown key. */
    public int level(K key) {
        Node<K> n = nodes.get(key);
        return n == null ? 0 : n.output;
    }

    public boolean on(K key) { return level(key) > 0; }

    public int size() { return nodes.size(); }

    /** Ticks until the next scheduled change, or -1 when the network is quiet. */
    public long nextChangeIn() { return due.isEmpty() ? -1 : Math.max(0, due.firstKey() - now); }

    /**
     * Advances one tick: everything due now (and whatever zero-delay links make due while doing it)
     * is evaluated. Returns the number of evaluations.
     */
    public int tick() {
        int work = settle();
        now++;
        return work;
    }

    /** Runs what is due this tick without advancing time, for a query right after an edit. */
    public int settle() {
        int work = 0;
        while (true) {
            var first = due.firstEntry();
            if (first == null || first.getKey() > now) return work;
            var batch = first.getValue();
            var it = batch.iterator();
            Node<K> n = it.next();
            it.remove();
            if (batch.isEmpty()) due.remove(first.getKey());
            if (n.removed) continue;
            if (n.evalTick != now) { n.evalTick = now; n.evals = 0; }
            if (++n.evals > MAX_EVALS_PER_TICK) {
                // a zero-delay loop that won't settle. try again next tick instead of spinning
                if (n.evals == MAX_EVALS_PER_TICK + 1) onOscillation.accept(n.key);
                schedule(n, now + 1);
                continue;
            }
            work++;
            evaluate(n);
        }
    }

    private void evaluate(Node<K> n) {
        int next = switch (n.kind) {
            case SOURCE -> n.fixed;
            case WIRE -> {
                int m = 0;
                for (Link<K> l : n.in) m = Math.max(m, l.from().output - l.loss());
                yield m;
            }
            case GATE -> {
                int count = n.in.size();
                if (scratch.length < count) scratch = new int[Math.max(count, scratch.length * 2)];
                for (int i = 0; i < count; i++) {
                    Link<K> l = n.in.get(i);
                    scratch[i] = Math.max(0, l.from().output - l.loss());
                }
                yield n.gate.apply(scratch, count);
            }
        };
        next = clamp(next);
        if (next == n.output) return;
        int before = n.output;
        n.output = next;
        for (Link<K> l : n.out) schedule(l.to(), now + l.delay());
        onChange.changed(n.key, before, next);
    }

    private void set(K key, Kind kind, Gate gate, int fixed) {
        Node<K> n = node(key);
        n.kind = kind;
        n.gate = gate;
        n.fixed = fixed;
        schedule(n, now);
    }

    private void schedule(Node<K> n, long tick) {
        due.computeIfAbsent(tick, t -> new LinkedHashSet<>()).add(n);
    }

    private Node<K> node(K key) {
        Node<K> n = nodes.get(key);
        if (n == null) {
            n = new Node<>(key);
            nodes.put(key, n);
        }
        return n;
    }

    private static int clamp(int level) { return Math.clamp(level, 0, MAX_LEVEL); }
}

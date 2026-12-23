package com.koper.koper_lib.api.simu.route;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.PriorityQueue;
import java.util.TreeMap;
import java.util.function.Predicate;

/**
 * Item logistics: discrete packets (an item stack, a cart, a parcel: whatever {@code P} is) travel
 * along directed links that take time and hold a limited number at once, like conveyors or tubes.
 * A packet goes to the nearest sink, by travel time, that accepts it, and finds a new way when a link
 * on its route goes away. A packet with nowhere to go waits at its node and tries again when the
 * network changes.
 *
 * <pre>{@code
 * KoperRoutes<BlockPos, ItemStack> belts = new KoperRoutes<>();
 * belts.link(a, b, 8, 4);                          // 8 ticks from a to b, 4 items on it at most
 * belts.sink(chest, s -> s.is(Items.IRON_INGOT));
 * belts.onDeliver((at, stack) -> insert(at, stack));
 * belts.send(a, stack);                            // false: nothing could ever take it from here
 * }</pre>
 *
 * Event driven: a tick with nothing arriving costs one map lookup. Routing is a Dijkstra from the
 * packet's node, run when it is sent and when it has to reroute; fine for conveyor networks of a few
 * thousand nodes, not for millions of packets a tick.
 */
public final class KoperRoutes<K, P> {
    @FunctionalInterface
    public interface Listener<K, P> { void at(K node, P packet); }

    private static final class Node<K, P> {
        final K key;
        Predicate<? super P> accepts;
        final List<Link<K, P>> out = new ArrayList<>(2);
        final List<Link<K, P>> in = new ArrayList<>(2);
        // packets standing here: waiting for room on the next link, or for any route at all
        final ArrayDeque<Packet<K, P>> waiting = new ArrayDeque<>();
        Node(K key) { this.key = key; }
    }

    private static final class Link<K, P> {
        final Node<K, P> from, to;
        final int ticks, capacity;
        int carrying;
        boolean gone;
        Link(Node<K, P> from, Node<K, P> to, int ticks, int capacity) {
            this.from = from; this.to = to; this.ticks = ticks; this.capacity = capacity;
        }
    }

    private static final class Packet<K, P> {
        final P value;
        // the nodes still ahead, next first. empty while it has no route
        ArrayDeque<Node<K, P>> route = new ArrayDeque<>();
        Link<K, P> on;
        Packet(P value) { this.value = value; }
    }

    private final Map<K, Node<K, P>> nodes = new HashMap<>();
    private final TreeMap<Long, List<Packet<K, P>>> arriving = new TreeMap<>();
    // every node with packets standing at it (and maybe a few that just emptied)
    private final java.util.LinkedHashSet<Node<K, P>> parked = new java.util.LinkedHashSet<>();
    private boolean changed;
    private long now;
    private int inTransit;
    private Listener<K, P> onDeliver = (k, p) -> {};
    private Listener<K, P> onStuck = (k, p) -> {};

    public KoperRoutes<K, P> onDeliver(Listener<K, P> listener) { onDeliver = listener; return this; }
    /** Called once when a packet finds no sink that would take it; it keeps waiting at that node. */
    public KoperRoutes<K, P> onStuck(Listener<K, P> listener) { onStuck = listener; return this; }

    public void node(K key) { node0(key); }

    /** Makes the node a sink for packets that {@code accepts} takes (null: a plain node again). */
    public void sink(K key, Predicate<? super P> accepts) {
        node0(key).accepts = accepts;
        changed = true;
    }

    /** A one-way link: {@code ticks} >= 1 to cross it, at most {@code capacity} packets on it at once. */
    public void link(K from, K to, int ticks, int capacity) {
        if (ticks < 1) throw new IllegalArgumentException("ticks must be >= 1: " + ticks);
        if (capacity < 1) throw new IllegalArgumentException("capacity must be >= 1: " + capacity);
        Node<K, P> a = node0(from), b = node0(to);
        if (a == b) return;
        unlink(from, to);
        Link<K, P> l = new Link<>(a, b, ticks, capacity);
        a.out.add(l);
        b.in.add(l);
        changed = true;
    }

    /** Removes the link; packets already on it still arrive (they were past the point of no return). */
    public void unlink(K from, K to) {
        Node<K, P> a = nodes.get(from), b = nodes.get(to);
        if (a == null || b == null) return;
        for (var it = a.out.iterator(); it.hasNext(); ) {
            Link<K, P> l = it.next();
            if (l.to != b) continue;
            it.remove();
            b.in.remove(l);
            l.gone = true;
            changed = true;
        }
    }

    /**
     * Takes the node out. Returns the packets that were waiting there or heading into it on a link:
     * the caller drops them in the world.
     */
    public List<P> remove(K key) {
        Node<K, P> n = nodes.remove(key);
        List<P> lost = new ArrayList<>();
        if (n == null) return lost;
        for (Packet<K, P> p : n.waiting) lost.add(p.value);
        n.waiting.clear();
        parked.remove(n);
        for (Link<K, P> l : n.out) { l.gone = true; l.to.in.remove(l); }
        for (Link<K, P> l : n.in) { l.gone = true; l.from.out.remove(l); }
        // packets on links into it: pull them out of the schedule
        for (var batch : arriving.values()) {
            for (var it = batch.iterator(); it.hasNext(); ) {
                Packet<K, P> p = it.next();
                if (p.on != null && p.on.to == n) {
                    it.remove();
                    inTransit--;
                    lost.add(p.value);
                }
            }
        }
        arriving.values().removeIf(List::isEmpty);
        changed = true;
        return lost;
    }

    /**
     * Puts a packet in at a node. False (and nothing happens) when no sink reachable from there accepts
     * it right now; the caller keeps the item.
     */
    public boolean send(K at, P packet) {
        Node<K, P> n = nodes.get(at);
        if (n == null) return false;
        Packet<K, P> p = new Packet<>(packet);
        if (!route(n, p)) return false;
        arrive(n, p);
        return true;
    }

    public int size() { return nodes.size(); }
    public int inTransit() { return inTransit; }

    /** Packets standing at nodes (no room ahead yet, or no route). */
    public int waiting() {
        int w = 0;
        for (Node<K, P> n : parked) w += n.waiting.size();
        return w;
    }

    /** Ticks until the next arrival, -1 when nothing is moving. */
    public long nextArrivalIn() { return arriving.isEmpty() ? -1 : Math.max(0, arriving.firstKey() - now); }

    /** Advances one tick. Returns how many packets arrived somewhere. */
    public int tick() {
        int work = 0;
        now++;
        if (changed) {
            changed = false;
            retryParked();
        }
        while (!arriving.isEmpty() && arriving.firstKey() <= now) {
            List<Packet<K, P>> batch = arriving.pollFirstEntry().getValue();
            for (Packet<K, P> p : batch) {
                Link<K, P> l = p.on;
                p.on = null;
                inTransit--;
                l.carrying--;
                // room on that link again: whoever waited for it goes now
                if (!l.gone) release(l.from);
                arrive(l.to, p);
                work++;
            }
        }
        return work;
    }

    // the packet stands at n: deliver it, or move it one link on
    private void arrive(Node<K, P> n, Packet<K, P> p) {
        if (!p.route.isEmpty() && p.route.peekFirst() == n) p.route.pollFirst();
        if (p.route.isEmpty()) {
            if (n.accepts != null && n.accepts.test(p.value)) {
                onDeliver.at(n.key, p.value);
                return;
            }
            // its sink changed its mind: look again
            if (!route(n, p)) { park(n, p, true); return; }
        }
        Link<K, P> next = linkTo(n, p.route.peekFirst());
        if (next == null) {
            // a link on the way went away
            if (!route(n, p) || (next = linkTo(n, p.route.peekFirst())) == null) { park(n, p, true); return; }
        }
        if (next.carrying >= next.capacity) { park(n, p, false); return; }
        go(next, p);
    }

    private void go(Link<K, P> l, Packet<K, P> p) {
        l.carrying++;
        inTransit++;
        p.on = l;
        arriving.computeIfAbsent(now + l.ticks, t -> new ArrayList<>(2)).add(p);
    }

    private void park(Node<K, P> n, Packet<K, P> p, boolean noRoute) {
        if (noRoute) {
            p.route.clear();
            onStuck.at(n.key, p.value);
        }
        n.waiting.addLast(p);
        parked.add(n);
    }

    // a link out of n has room: send on whoever waited for it, in order
    private void release(Node<K, P> n) {
        int tries = n.waiting.size();
        while (tries-- > 0) {
            Packet<K, P> p = n.waiting.pollFirst();
            if (p.route.isEmpty()) { n.waiting.addLast(p); continue; }   // no route: only a change frees it
            Link<K, P> next = linkTo(n, p.route.peekFirst());
            if (next == null || next.carrying >= next.capacity) { n.waiting.addLast(p); continue; }
            go(next, p);
        }
    }

    // the network changed: everyone standing anywhere gets another look. a packet waiting for room on a
    // link that is gone now would otherwise wait forever, and one with no route may have one now
    private void retryParked() {
        if (parked.isEmpty()) return;
        List<Node<K, P>> retry = new ArrayList<>(parked);
        parked.clear();
        for (Node<K, P> n : retry) {
            if (nodes.get(n.key) != n) continue;
            int count = n.waiting.size();
            while (count-- > 0) {
                Packet<K, P> p = n.waiting.pollFirst();
                boolean hadRoute = !p.route.isEmpty();
                Link<K, P> next = hadRoute ? linkTo(n, p.route.peekFirst()) : null;
                if (next == null && !route(n, p)) {
                    // nowhere to go. say so only when it just lost its way, not on every retry
                    if (hadRoute) onStuck.at(n.key, p.value);
                    n.waiting.addLast(p);
                    continue;
                }
                arrive(n, p);
            }
            if (!n.waiting.isEmpty()) parked.add(n);
        }
    }

    private static <K, P> Link<K, P> linkTo(Node<K, P> from, Node<K, P> to) {
        if (to == null) return null;
        for (Link<K, P> l : from.out) if (l.to == to) return l;
        return null;
    }

    // dijkstra by travel time to the nearest node that accepts the packet. fills p.route (next first)
    private boolean route(Node<K, P> start, Packet<K, P> p) {
        p.route.clear();
        if (start.accepts != null && start.accepts.test(p.value)) return true;
        Map<Node<K, P>, Long> best = new HashMap<>();
        Map<Node<K, P>, Node<K, P>> cameFrom = new HashMap<>();
        PriorityQueue<Step<K, P>> open = new PriorityQueue<>((x, y) -> Long.compare(x.d(), y.d()));
        best.put(start, 0L);
        open.add(new Step<>(start, 0L));
        while (!open.isEmpty()) {
            Step<K, P> top = open.poll();
            Node<K, P> n = top.n();
            long d = top.d();
            if (d > best.get(n)) continue;
            if (n != start && n.accepts != null && n.accepts.test(p.value)) {
                for (Node<K, P> at = n; at != start; at = cameFrom.get(at)) p.route.addFirst(at);
                return true;
            }
            for (Link<K, P> l : n.out) {
                long nd = d + l.ticks;
                Long old = best.get(l.to);
                if (old == null || nd < old) {
                    best.put(l.to, nd);
                    cameFrom.put(l.to, n);
                    open.add(new Step<>(l.to, nd));
                }
            }
        }
        return false;
    }

    private record Step<K, P>(Node<K, P> n, long d) {}

    private Node<K, P> node0(K key) {
        Node<K, P> n = nodes.get(key);
        if (n == null) {
            n = new Node<>(key);
            nodes.put(key, n);
        }
        return n;
    }
}

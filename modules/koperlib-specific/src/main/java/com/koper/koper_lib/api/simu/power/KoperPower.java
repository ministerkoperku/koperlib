package com.koper.koper_lib.api.simu.power;

import com.koper.koper_lib.api.simu.core.SimuKeyedNetwork;

/**
 * Electricity on top of {@link SimuKeyedNetwork}: charge flows towards the emptier buffer, so the
 * fill of a node is its voltage (0..1). Units are whatever the mod counts energy in, per tick.
 *
 * <p>Generators push charge in and stop when their buffer is full (output is wasted, not stored
 * past capacity). Consumers pull charge out; when the network can't keep up, {@link #satisfaction}
 * drops below 1, which is how a machine knows it is running slow or browned out.
 * Batteries are just big buffers. Wires are small ones with a conductance that limits throughput.
 */
public final class KoperPower<K> {
    public static final double WIRE_BUFFER = 100;
    public static final double WIRE_CONDUCTANCE = 400;

    private final SimuKeyedNetwork<K> net = new SimuKeyedNetwork<>();

    public KoperPower() {
        net.network().inflowStopsAtCapacity(true);
    }

    public SimuKeyedNetwork<K> keyed() { return net; }

    public void wire(K key) { node(key, WIRE_BUFFER); }

    /** Any node with a buffer: a wire, a battery, a machine's internal store. */
    public void node(K key, double buffer) {
        net.put(key, buffer, 0);
        net.setBurst(key, Double.POSITIVE_INFINITY); // power doesn't burst wires, at least not here
    }

    public void battery(K key, double capacity) { node(key, capacity); }

    /** Generator output per tick into {@code key}'s buffer. 0 switches it off. */
    public void generate(K key, double perTick) { net.setInflow(key, Math.max(0, perTick)); }

    /** Consumer draw per tick from {@code key}'s buffer. 0 switches it off. */
    public void consume(K key, double perTick) { net.setInflow(key, -Math.max(0, perTick)); }

    /**
     * Share of a consumer's draw that it actually got last tick, 0..1. 1 for nodes that don't
     * consume. A generator with a full network reads 1 too: use {@link #wasted} for that side.
     */
    public double satisfaction(K key) {
        int id = net.id(key);
        if (id < 0) return 0;
        double in = net.graph().inflow(id);
        if (in >= 0) return 1;
        return Math.max(0, 1 - net.network().unmet(id) / -in);
    }

    /** Generator output that found no room last tick. */
    public double wasted(K key) {
        int id = net.id(key);
        if (id < 0 || net.graph().inflow(id) <= 0) return 0;
        return net.network().unmet(id);
    }

    public double charge(K key) { return net.amount(key); }
    public double voltage(K key) { return net.fill(key); }
    public void setCharge(K key, double value) { net.setAmount(key, value); }

    public double remove(K key) { return net.remove(key); }
    public void unload(K key) { net.unload(key); }
    public java.util.Map<K, Double> charges() { return net.amounts(); }
    public void restore(java.util.Map<K, Double> saved) { net.restore(saved); }

    public void connect(K a, K b) { net.connect(a, b, WIRE_CONDUCTANCE); }
    public void connect(K a, K b, double conductance) { net.connect(a, b, conductance); }
    public void disconnect(K a, K b) { net.disconnect(a, b); }

    /** A switch or breaker: keeps the island, only stops the current. Closing it again restores the wire's own conductance. */
    public void setSwitch(K a, K b, boolean closed) { net.setOpen(a, b, closed, WIRE_CONDUCTANCE); }

    /** Charge moved over a-b last tick, positive from a to b. */
    public double current(K a, K b) {
        int e = net.edge(a, b);
        if (e < 0) return 0;
        double f = net.network().flow(e);
        return net.graph().edgeA(e) == net.id(a) ? f : -f;
    }

    public int tick() { return net.tick(); }
    public int tick(long budgetNanos) { return net.tick(budgetNanos); }
}

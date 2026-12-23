package com.koper.koper_lib.api.simu.pipe;

import com.koper.koper_lib.api.simu.core.SimuKeyedNetwork;

/**
 * Pipe pressure on top of {@link SimuKeyedNetwork}. Amounts are millibuckets, flows mB per tick.
 *
 * <p>Pressure is fill plus {@link #headPerBlock} per block of height, so liquid runs downhill and a
 * pump has to lift it. A node gives nothing up to a node above its liquid's surface until it is full
 * (a half full tank does not push water up a pipe into the tank on top of it). A pump is an edge with
 * lift and pulls past that; a valve is an edge whose conductance goes to 0.
 * Minecraft-free on purpose: a mod maps its block positions (or body+pos) to keys and calls this.
 */
public final class KoperPipes<K> {
    public static final double PIPE_MB = 1000;
    public static final double PIPE_CONDUCTANCE = 250;
    public static final double TANK_CONDUCTANCE = 400;
    /** 150 % fill held for {@link #DEFAULT_BURST_TICKS} bursts a pipe */
    public static final double DEFAULT_BURST = 1.5;
    public static final int DEFAULT_BURST_TICKS = 40;

    public interface BurstHandler<K> { void burst(K key, double fill); }

    private final SimuKeyedNetwork<K> net = new SimuKeyedNetwork<>();
    private double headPerBlock = 0.05;

    public KoperPipes() {
        net.network().burstTicks(DEFAULT_BURST_TICKS);
    }

    public SimuKeyedNetwork<K> keyed() { return net; }

    /** Pressure added per block of height. 0 turns gravity off. Applies to nodes added afterwards. */
    public KoperPipes<K> headPerBlock(double fill) { headPerBlock = Math.max(0, fill); return this; }

    /** The handler runs inside the tick. Removing the burst node there is fine. */
    public KoperPipes<K> onBurst(BurstHandler<K> handler) {
        net.network().onBurst(handler == null ? null : (node, fill) -> handler.burst(net.key(node), fill));
        return this;
    }

    public void pipe(K key, int y) { pipe(key, y, PIPE_MB, DEFAULT_BURST); }

    public void pipe(K key, int y, double capacityMb, double burstFill) {
        net.put(key, capacityMb, y * headPerBlock);
        net.setSurface(key, headPerBlock);
        net.setBurst(key, burstFill);
    }

    /** Tanks don't burst by default. Their contents can be pushed in with {@link #setAmount}. */
    public void tank(K key, int y, double capacityMb) { tank(key, y, capacityMb, 1); }

    /** A tank {@code blocks} tall from {@code y} up: its liquid reaches pipes that high when full. */
    public void tank(K key, int y, double capacityMb, double blocks) {
        net.put(key, capacityMb, y * headPerBlock);
        net.setSurface(key, headPerBlock * Math.max(0, blocks));
        net.setBurst(key, Double.POSITIVE_INFINITY);
    }

    /** A broken pipe: returns what it held, for the caller to spill. */
    public double remove(K key) { return net.remove(key); }
    /**
     * A chunk unload: the contents and source wait for the pipe to load again. Edges don't, so pumps
     * and valves are set again by the block when it loads.
     */
    public void unload(K key) { net.unload(key); }
    public java.util.Map<K, Double> amounts() { return net.amounts(); }
    public void restore(java.util.Map<K, Double> saved) { net.restore(saved); }

    public void connect(K a, K b) { net.connect(a, b, PIPE_CONDUCTANCE); }
    public void connect(K a, K b, double conductance) { net.connect(a, b, conductance); }
    public void disconnect(K a, K b) { net.disconnect(a, b); }

    /** A pump from {@code from} to {@code to}: pushes until {@code to} is {@code liftFill} higher in pressure. */
    public void pump(K from, K to, double conductance, double liftFill) {
        int e = net.connect(from, to, conductance);
        if (e < 0) return;
        int a = net.graph().edgeA(e);
        // the edge may have been stored the other way round
        net.network().setLift(e, a == net.id(from) ? liftFill : -liftFill);
    }

    public void stopPump(K from, K to) {
        int e = net.edge(from, to);
        if (e >= 0) net.network().setLift(e, 0);
    }

    /** Closing keeps the edge's conductance; opening gives it back (the pipe default if it was never closed here). */
    public void valve(K a, K b, boolean open) { net.setOpen(a, b, open, PIPE_CONDUCTANCE); }

    /** Signed: positive pours in (a source, a seep), negative drains (stops at empty). */
    public void source(K key, double mbPerTick) { net.setInflow(key, mbPerTick); }

    public double amount(K key) { return net.amount(key); }
    public double fill(K key) { return net.fill(key); }
    public void setAmount(K key, double mb) { net.setAmount(key, mb); }

    /** Flow over the a-b edge last tick, positive from a to b. */
    public double flow(K a, K b) {
        int e = net.edge(a, b);
        if (e < 0) return 0;
        double f = net.network().flow(e);
        return net.graph().edgeA(e) == net.id(a) ? f : -f;
    }

    public int tick() { return net.tick(); }
    public int tick(long budgetNanos) { return net.tick(budgetNanos); }
}

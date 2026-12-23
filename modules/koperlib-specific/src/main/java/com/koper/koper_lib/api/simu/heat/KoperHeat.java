package com.koper.koper_lib.api.simu.heat;

import com.koper.koper_lib.api.simu.core.SimuKeyedNetwork;

import java.util.Map;

/**
 * Heat on top of {@link SimuKeyedNetwork}: a node's amount is its heat and its capacity the heat
 * capacity, so {@code amount / capacity} is its temperature, in whatever unit the mod likes (°C works,
 * as long as it stays above 0; amounts can't go negative). Heat flows from hot to cold through conductances.
 * Burners are sources, coolers drains.
 *
 * <p>Losing heat to the air is a per-node pull towards {@link #ambient} ({@link #exposeToAmbient}), not a
 * shared air node, so separate machines stay separate islands and a cooled-down one can sleep.
 * Overheat uses the core's burst: above its limit for {@code overheatTicks} calls the handler once per streak.
 */
public final class KoperHeat<K> {
    public interface OverheatHandler<K> { void overheat(K key, double temperature); }

    private final SimuKeyedNetwork<K> net = new SimuKeyedNetwork<>();
    private double ambient = 20;

    public KoperHeat() {
        net.network().burstTicks(40);
    }

    public SimuKeyedNetwork<K> keyed() { return net; }

    public double ambient() { return ambient; }

    /** Temperature of the surroundings. Exposed nodes start drifting to it; new bodies start at it. */
    public KoperHeat<K> ambient(double temperature) {
        if (!Double.isFinite(temperature)) return this;
        ambient = Math.max(0, temperature);
        var g = net.graph();
        for (int i = 0; i < g.nodeCount(); i++)
            if (g.relaxRate(i) > 0) net.network().setRelax(i, g.relaxRate(i), ambient);
        return this;
    }

    public KoperHeat<K> overheatTicks(int ticks) { net.network().burstTicks(ticks); return this; }

    public KoperHeat<K> onOverheat(OverheatHandler<K> handler) {
        net.network().onBurst(handler == null ? null : (node, fill) -> handler.overheat(net.key(node), fill));
        return this;
    }

    /** A block that holds heat, starting at the ambient temperature. {@code limit} ≤ 0: never overheats. */
    public void body(K key, double heatCapacity, double limit) {
        // an unloaded or restored body keeps its heat: only a brand new one starts at ambient. checking
        // contains() alone reset a hot boiler to room temperature on every chunk reload
        boolean fresh = !net.contains(key) && !net.isPending(key);
        net.put(key, heatCapacity, 0);
        net.setBurst(key, limit > 0 ? limit : Double.POSITIVE_INFINITY);
        if (fresh) net.setAmount(key, ambient * heatCapacity);
    }

    public void connect(K a, K b, double conductance) { net.connect(a, b, conductance); }
    public void disconnect(K a, K b) { net.disconnect(a, b); }

    /** Share of the gap to ambient closed per tick (0..0.9). 0 insulates the node completely. */
    public void exposeToAmbient(K key, double rate) { net.setRelax(key, rate, ambient); }

    /** Heat per tick put in (a burner) or, negative, taken out (a cooler). */
    public void heat(K key, double perTick) { net.setInflow(key, perTick); }

    public double temperature(K key) { return net.fill(key); }

    public void setTemperature(K key, double temperature) {
        int id = net.id(key);
        if (id >= 0) net.setAmount(key, Math.max(0, temperature) * net.graph().capacity(id));
    }

    /** Heat moved a→b last tick. */
    public double flow(K a, K b) {
        int e = net.edge(a, b);
        if (e < 0) return 0;
        double f = net.network().flow(e);
        return net.graph().edgeA(e) == net.id(a) ? f : -f;
    }

    public double remove(K key) { return net.remove(key); }
    public void unload(K key) { net.unload(key); }
    public Map<K, Double> amounts() { return net.amounts(); }
    public void restore(Map<K, Double> saved) { net.restore(saved); }

    public int tick() { return net.tick(); }
    public int tick(long budgetNanos) { return net.tick(budgetNanos); }
}

package com.koper.koper_lib.api.simu.core;

import java.util.Arrays;

/**
 * A {@link SimuGraph} split into islands (connected parts) that step, sleep and wake on their own.
 *
 * <p>Edit topology through {@link #graph()}; the islands rebuild lazily at the next {@link #tick}.
 * Change values through the setters here, not on the graph, so the island they touch wakes up.
 *
 * <p>The step is explicit and conserving: whatever leaves one node arrives in another, and a node
 * never sends more than it holds. Only {@code inflow} creates or destroys amount.
 */
public final class SimuNetwork {
    /** Pressure held too long. Called once per {@code burstTicks} streak; the counter resets after. */
    public interface BurstListener { void burst(int node, double fill); }

    private static final double STABLE_RATE = 0.45;

    private final SimuGraph graph = new SimuGraph();
    private int builtFor = -1;

    private int[] islandOf = new int[0];
    private int islands;
    private int[] nodeStart = new int[1], nodeOrder = new int[0];
    private int[] edgeStart = new int[1], edgeOrder = new int[0];
    private int[] substeps = new int[0];
    private boolean[] rateDirty = new boolean[0];
    private int[] quiet = new int[0];
    private boolean[] asleep = new boolean[0];
    private int cursor;

    // scratch, sized at rebuild, never allocated in a tick
    private double[] out = new double[0], before = new double[0], flow = new double[0], stepFlow = new double[0];
    private double[] unmet = new double[0];
    private int[] parent = new int[0];

    private double epsilon = 1e-6;
    private int sleepTicks = 40;
    private int burstTicks = 40;
    private int maxSubsteps = 32;
    private BurstListener burstListener;
    private boolean inflowStopsAtCapacity;

    public SimuGraph graph() { return graph; }

    public SimuNetwork epsilon(double fillPerTick) { epsilon = Math.max(0, fillPerTick); return this; }
    public SimuNetwork sleepTicks(int ticks) { sleepTicks = Math.max(1, ticks); return this; }
    public SimuNetwork burstTicks(int ticks) { burstTicks = Math.max(1, ticks); return this; }
    public SimuNetwork maxSubsteps(int n) { maxSubsteps = Math.max(1, n); return this; }
    public SimuNetwork onBurst(BurstListener listener) { burstListener = listener; return this; }
    /**
     * Positive inflow stops at capacity instead of overfilling (power, heat buffers). Off by default:
     * a pipe source that overfills is what makes pipes burst.
     */
    public SimuNetwork inflowStopsAtCapacity(boolean value) { inflowStopsAtCapacity = value; return this; }

    public void setAmount(int node, double value) { graph.setAmount(node, value); wake(node); }
    public void setInflow(int node, double perTick) { graph.setInflow(node, perTick); wake(node); }
    public void setRelax(int node, double rate, double targetFill) { graph.setRelax(node, rate, targetFill); wake(node); }
    public void setConductance(int edge, double value) {
        graph.setConductance(edge, value);
        int a = graph.edgeA[edge];
        wake(a);
        if (fresh()) rateDirty[islandOf[a]] = true;
    }
    public void setLift(int edge, double value) { graph.setLift(edge, value); wake(graph.edgeA[edge]); }

    /** Wakes the island holding {@code node}. Free when the islands are stale (they all wake on rebuild). */
    public void wake(int node) {
        if (!fresh() || node < 0 || node >= graph.nodes) return;
        int i = islandOf[node];
        asleep[i] = false;
        quiet[i] = 0;
    }

    public boolean asleep(int node) {
        rebuildIfStale();
        return asleep[islandOf[node]];
    }

    public int island(int node) {
        rebuildIfStale();
        return islandOf[node];
    }

    public int islandCount() {
        rebuildIfStale();
        return islands;
    }

    public int awakeIslands() {
        rebuildIfStale();
        int n = 0;
        for (int i = 0; i < islands; i++) if (!asleep[i]) n++;
        return n;
    }

    /** Last tick's flow on an edge, A to B positive. Zero for edges of sleeping islands. */
    /**
     * Inflow that could not happen during this node's last step: a drain on an empty node, or a
     * source on a full one when {@link #inflowStopsAtCapacity} is on. Per tick, always {@code >= 0}.
     * Reads 0 until the node has stepped since the last topology change.
     */
    public double unmet(int node) {
        graph.checkNode(node);
        return fresh() && node < unmet.length ? unmet[node] : 0;
    }

    public double flow(int edge) {
        if (!fresh() || edge < 0 || edge >= graph.edges) return 0;
        return flow[edge];
    }

    /** One tick for every awake island. */
    public int tick() { return tick(Long.MAX_VALUE); }

    /**
     * Steps awake islands round robin until {@code budgetNanos} is spent. Islands that miss out run
     * first next tick, so a busy level slows its simulation down instead of the server.
     * Returns how many islands stepped.
     */
    public int tick(long budgetNanos) {
        rebuildIfStale();
        if (islands == 0) return 0;
        long start = budgetNanos == Long.MAX_VALUE ? 0 : System.nanoTime();
        int stepped = 0;
        for (int k = 0; k < islands; k++) {
            int i = (cursor + k) % islands;
            if (asleep[i]) continue;
            if (stepped > 0 && budgetNanos != Long.MAX_VALUE && System.nanoTime() - start > budgetNanos) {
                cursor = i;
                return stepped;
            }
            step(i);
            stepped++;
        }
        cursor = 0;
        return stepped;
    }

    private boolean fresh() { return builtFor == graph.topology; }

    private void rebuildIfStale() {
        if (!fresh()) rebuild();
    }

    private void step(int island) {
        if (rateDirty[island]) {
            substeps[island] = substepsFor(island);
            rateDirty[island] = false;
        }
        SimuGraph g = graph;
        int n0 = nodeStart[island], n1 = nodeStart[island + 1];
        int e0 = edgeStart[island], e1 = edgeStart[island + 1];
        for (int k = n0; k < n1; k++) {
            int n = nodeOrder[k];
            before[n] = g.amount[n];
            unmet[n] = 0;
        }
        boolean fed = false;
        for (int k = e0; k < e1; k++) flow[edgeOrder[k]] = 0;

        int subs = substeps[island];
        double h = 1.0 / subs;
        for (int s = 0; s < subs; s++) {
            for (int k = n0; k < n1; k++) {
                int n = nodeOrder[k];
                out[n] = 0;
                double in = g.inflow[n], r = g.relaxRate[n];
                if (in == 0 && r == 0) continue;
                double relax = r == 0 ? 0 : r * (g.relaxTarget[n] * g.capacity[n] - g.amount[n]);
                double want = g.amount[n] + (in + relax) * h;
                double got = Math.max(0, want);
                if (inflowStopsAtCapacity && in + relax > 0) got = Math.min(got, Math.max(g.amount[n], g.capacity[n]));
                // only a real source keeps the island up. relaxing fades out, so it may sleep near its target
                if (in != 0 && got != g.amount[n]) fed = true;
                unmet[n] += Math.abs(want - got);
                g.amount[n] = got;
            }
            for (int k = e0; k < e1; k++) {
                int e = edgeOrder[k];
                double c = g.conductance[e];
                if (c == 0) continue; // closed valve
                int a = g.edgeA[e], b = g.edgeB[e];
                double f = c * (pressure(a) - pressure(b) + g.lift[e]) * h;
                // liquid lying under the joint stays put, only a pump pulls it up
                if (f != 0 && g.lift[e] == 0 && !(f > 0 ? g.reaches(a, b) : g.reaches(b, a))) f = 0;
                stepFlow[e] = f;
                if (f > 0) out[a] += f; else out[b] -= f;
            }
            for (int k = e0; k < e1; k++) {
                int e = edgeOrder[k];
                double f = stepFlow[e];
                if (f == 0) continue;
                int a = g.edgeA[e], b = g.edgeB[e];
                int src = f > 0 ? a : b;
                double o = out[src];
                if (o > g.amount[src]) f *= g.amount[src] / o; // never send more than is there
                stepFlow[e] = f;
            }
            for (int k = e0; k < e1; k++) {
                int e = edgeOrder[k];
                double f = stepFlow[e];
                if (f == 0) continue;
                g.amount[g.edgeA[e]] -= f;
                g.amount[g.edgeB[e]] += f;
                flow[e] += f;
                stepFlow[e] = 0;
            }
            // rounding can leave -1e-17 behind, clean it so nothing reads negative
            for (int k = n0; k < n1; k++) if (g.amount[nodeOrder[k]] < 0) g.amount[nodeOrder[k]] = 0;
        }

        double moved = 0;
        for (int k = n0; k < n1; k++) {
            int n = nodeOrder[k];
            double fill = g.amount[n] / g.capacity[n];
            moved = Math.max(moved, Math.abs(g.amount[n] - before[n]) / g.capacity[n]);
            if (fill > g.burst[n]) {
                if (++g.overTicks[n] >= burstTicks) {
                    g.overTicks[n] = 0;
                    if (burstListener != null) burstListener.burst(n, fill);
                    if (!fresh()) return; // listener edited topology; everything rebuilds next tick
                }
            } else {
                g.overTicks[n] = 0;
            }
        }
        // a working source or drain keeps the island awake, however small it is next to the capacity.
        // sleeping on a 0.0001 mB/tick drip used to switch the drip off for good
        if (moved < epsilon && !fed) {
            if (++quiet[island] >= sleepTicks) asleep[island] = true;
        } else {
            quiet[island] = 0;
        }
    }

    private double pressure(int node) {
        return graph.amount[node] / graph.capacity[node] + graph.height[node];
    }

    private int substepsFor(int island) {
        // explicit diffusion stays calm while each node exchanges under ~half its fill per substep
        int n0 = nodeStart[island], n1 = nodeStart[island + 1];
        int e0 = edgeStart[island], e1 = edgeStart[island + 1];
        for (int k = n0; k < n1; k++) out[nodeOrder[k]] = 0;
        for (int k = e0; k < e1; k++) {
            int e = edgeOrder[k];
            out[graph.edgeA[e]] += graph.conductance[e];
            out[graph.edgeB[e]] += graph.conductance[e];
        }
        double rate = 0;
        for (int k = n0; k < n1; k++) {
            int n = nodeOrder[k];
            rate = Math.max(rate, out[n] / graph.capacity[n]);
            out[n] = 0;
        }
        int subs = (int) Math.ceil(rate / STABLE_RATE);
        return Math.max(1, Math.min(maxSubsteps, subs));
    }

    private void rebuild() {
        int n = graph.nodes, m = graph.edges;
        if (parent.length < n) {
            int cap = Math.max(16, Integer.highestOneBit(Math.max(1, n)) << 1);
            parent = new int[cap];
            islandOf = new int[cap];
            nodeOrder = new int[cap];
            out = new double[cap];
            before = new double[cap];
            unmet = new double[cap];
        }
        if (flow.length < m) {
            int cap = Math.max(16, Integer.highestOneBit(Math.max(1, m)) << 1);
            flow = new double[cap];
            stepFlow = new double[cap];
            edgeOrder = new int[cap];
        } else {
            Arrays.fill(flow, 0, m, 0);
        }
        Arrays.fill(unmet, 0, n, 0);
        for (int i = 0; i < n; i++) parent[i] = i;
        for (int e = 0; e < m; e++) union(graph.edgeA[e], graph.edgeB[e]);

        // number islands by first node, then bucket nodes and edges (counting sort, two passes)
        Arrays.fill(islandOf, 0, n, -1);
        int count = 0;
        for (int i = 0; i < n; i++) {
            int r = find(i);
            if (islandOf[r] < 0) islandOf[r] = count++;
            islandOf[i] = islandOf[r];
        }
        islands = count;
        nodeStart = new int[count + 1];
        edgeStart = new int[count + 1];
        for (int i = 0; i < n; i++) nodeStart[islandOf[i] + 1]++;
        for (int e = 0; e < m; e++) edgeStart[islandOf[graph.edgeA[e]] + 1]++;
        for (int i = 0; i < count; i++) {
            nodeStart[i + 1] += nodeStart[i];
            edgeStart[i + 1] += edgeStart[i];
        }
        int[] fillN = Arrays.copyOf(nodeStart, count);
        int[] fillE = Arrays.copyOf(edgeStart, count);
        for (int i = 0; i < n; i++) nodeOrder[fillN[islandOf[i]]++] = i;
        for (int e = 0; e < m; e++) edgeOrder[fillE[islandOf[graph.edgeA[e]]]++] = e;

        substeps = new int[count];
        rateDirty = new boolean[count];
        Arrays.fill(rateDirty, true);
        quiet = new int[count];
        asleep = new boolean[count];
        cursor = 0;
        builtFor = graph.topology;
    }

    private int find(int x) {
        while (parent[x] != x) {
            parent[x] = parent[parent[x]];
            x = parent[x];
        }
        return x;
    }

    private void union(int a, int b) {
        int ra = find(a), rb = find(b);
        if (ra != rb) parent[Math.max(ra, rb)] = Math.min(ra, rb);
    }
}

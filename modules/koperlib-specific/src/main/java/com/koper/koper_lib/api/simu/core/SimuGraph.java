package com.koper.koper_lib.api.simu.core;

import java.util.Arrays;

/**
 * Nodes holding an amount, edges moving it between them. Plain arrays, dense ids.
 *
 * <p>Pressure of a node is {@code amount / capacity + height}. Height is in fill units: a pipe type
 * that wants fluid to fall passes {@code y * headPerBlock}, a type without gravity passes 0. An edge moves
 * {@code conductance * (pressureA - pressureB + lift)} per tick from A to B, so {@code lift > 0}
 * makes a pump and {@code conductance == 0} a closed valve.
 *
 * <p>A node with a {@code surface} (gravity on) is a vessel with its liquid lying at the bottom: its
 * surface stands at {@code height + min(fill, 1) * surface}. It gives nothing to a node whose height is
 * above that, unless the edge has lift (a pump sucks). Full, it presses up like before. Without that a
 * half full tank pushed as if it stood ten blocks higher and filled a tank above it through a pipe.
 *
 * <p>Not thread safe. Owned by one level's simu tick.
 */
public final class SimuGraph {
    /** Called when {@link #removeNode} moves the last node into the freed id. */
    public interface MoveListener { void moved(int from, int to); }

    double[] amount = new double[16];
    double[] capacity = new double[16];
    double[] height = new double[16];
    // the vessel's own height in height units, where its liquid's surface can stand; 0 = no gravity gate
    double[] surface = new double[16];
    double[] inflow = new double[16];
    double[] burst = new double[16];
    // pull towards a fill each tick (heat loss to the air, a slow leak to a level): rate per tick, target fill
    double[] relaxRate = new double[16];
    double[] relaxTarget = new double[16];
    int[] overTicks = new int[16];
    // incident edge ids per node. find/remove used to scan every edge, so loading n pipes was n²
    int[][] adj = new int[16][];
    int[] degree = new int[16];
    int nodes;

    int[] edgeA = new int[16];
    int[] edgeB = new int[16];
    double[] conductance = new double[16];
    double[] lift = new double[16];
    int edges;

    /** bumped by every topology change, islands compare it to know they are stale */
    int topology;

    public int addNode(double capacity, double height) {
        if (!(capacity > 0)) throw new IllegalArgumentException("capacity must be > 0: " + capacity);
        if (nodes == amount.length) growNodes();
        int id = nodes++;
        amount[id] = 0;
        this.capacity[id] = capacity;
        this.height[id] = finite(height);
        surface[id] = 0;
        inflow[id] = 0;
        burst[id] = Double.POSITIVE_INFINITY;
        relaxRate[id] = 0;
        relaxTarget[id] = 0;
        overTicks[id] = 0;
        degree[id] = 0;
        if (adj[id] == null) adj[id] = new int[4];
        topology++;
        return id;
    }

    /**
     * Removes a node and its edges. The last node takes over the id, the listener hears about it.
     * Returns what the node held, so the caller can spill it.
     */
    public double removeNode(int id, MoveListener listener) {
        checkNode(id);
        double held = amount[id];
        while (degree[id] > 0) removeEdge(adj[id][degree[id] - 1]);
        int last = --nodes;
        if (id != last) {
            amount[id] = amount[last];
            capacity[id] = capacity[last];
            height[id] = height[last];
            surface[id] = surface[last];
            inflow[id] = inflow[last];
            burst[id] = burst[last];
            relaxRate[id] = relaxRate[last];
            relaxTarget[id] = relaxTarget[last];
            overTicks[id] = overTicks[last];
            for (int k = 0; k < degree[last]; k++) {
                int e = adj[last][k];
                if (edgeA[e] == last) edgeA[e] = id;
                if (edgeB[e] == last) edgeB[e] = id;
            }
            // hand over the list, keep the emptied array around for the next node in that slot
            int[] spare = adj[id];
            adj[id] = adj[last];
            degree[id] = degree[last];
            adj[last] = spare;
            degree[last] = 0;
            if (listener != null) listener.moved(last, id);
        }
        topology++;
        return held;
    }

    public int addEdge(int a, int b, double conductance) {
        checkNode(a);
        checkNode(b);
        if (a == b) throw new IllegalArgumentException("self edge " + a);
        if (edges == edgeA.length) growEdges();
        int id = edges++;
        edgeA[id] = a;
        edgeB[id] = b;
        this.conductance[id] = Math.max(0, finite(conductance));
        lift[id] = 0;
        attach(a, id);
        attach(b, id);
        topology++;
        return id;
    }

    /** Edge ids are dense too: the last edge takes the freed id. Returns the id that moved, or -1. */
    public int removeEdge(int id) {
        checkEdge(id);
        detach(edgeA[id], id);
        detach(edgeB[id], id);
        int last = --edges;
        topology++;
        if (id == last) return -1;
        rename(edgeA[last], last, id);
        rename(edgeB[last], last, id);
        edgeA[id] = edgeA[last];
        edgeB[id] = edgeB[last];
        conductance[id] = conductance[last];
        lift[id] = lift[last];
        return last;
    }

    /** An edge between a and b in either direction, or -1. Costs the smaller of the two degrees. */
    public int findEdge(int a, int b) {
        if (a == b || a < 0 || b < 0 || a >= nodes || b >= nodes) return -1;
        int from = degree[a] <= degree[b] ? a : b, to = from == a ? b : a;
        int[] list = adj[from];
        for (int k = 0; k < degree[from]; k++) {
            int e = list[k];
            if (edgeA[e] == to || edgeB[e] == to) return e;
        }
        return -1;
    }

    /** How many edges touch the node. */
    public int degree(int node) { checkNode(node); return degree[node]; }

    private void attach(int node, int edge) {
        if (degree[node] == adj[node].length) adj[node] = Arrays.copyOf(adj[node], adj[node].length * 2);
        adj[node][degree[node]++] = edge;
    }

    private void detach(int node, int edge) {
        int[] list = adj[node];
        int d = degree[node];
        for (int k = 0; k < d; k++) {
            if (list[k] == edge) {
                list[k] = list[d - 1];
                degree[node] = d - 1;
                return;
            }
        }
    }

    private void rename(int node, int from, int to) {
        int[] list = adj[node];
        for (int k = 0; k < degree[node]; k++) if (list[k] == from) { list[k] = to; return; }
    }

    public int nodeCount() { return nodes; }
    public int edgeCount() { return edges; }

    public double amount(int node) { checkNode(node); return amount[node]; }
    public double capacity(int node) { checkNode(node); return capacity[node]; }
    public double height(int node) { checkNode(node); return height[node]; }
    public double surface(int node) { checkNode(node); return surface[node]; }
    /** The vessel's height in height units, see the class doc. 0 = no gate. */
    public void setSurface(int node, double value) { checkNode(node); surface[node] = Math.max(0, finite(value)); }

    /** Whether {@code from}'s liquid reaches up to {@code to} (always, for a node without a surface). */
    public boolean reaches(int from, int to) {
        double s = surface[from];
        if (s == 0) return true;
        double fill = Math.min(1, amount[from] / capacity[from]);
        return height[from] + fill * s >= height[to] - 1e-9;
    }
    public double inflow(int node) { checkNode(node); return inflow[node]; }
    public double burst(int node) { checkNode(node); return burst[node]; }
    public double relaxRate(int node) { checkNode(node); return relaxRate[node]; }
    public double relaxTarget(int node) { checkNode(node); return relaxTarget[node]; }

    /**
     * Each tick the node moves {@code rate} of the way from its fill towards {@code targetFill}, through
     * the same path as inflow (so it creates or destroys amount). Rate is clamped to 0..0.9.
     */
    public void setRelax(int node, double rate, double targetFill) {
        checkNode(node);
        relaxRate[node] = Double.isFinite(rate) ? Math.max(0, Math.min(0.9, rate)) : 0;
        relaxTarget[node] = Double.isFinite(targetFill) ? Math.max(0, targetFill) : 0;
    }
    public double fill(int node) { checkNode(node); return amount[node] / capacity[node]; }
    public int edgeA(int edge) { checkEdge(edge); return edgeA[edge]; }
    public int edgeB(int edge) { checkEdge(edge); return edgeB[edge]; }
    public double conductance(int edge) { checkEdge(edge); return conductance[edge]; }
    public double lift(int edge) { checkEdge(edge); return lift[edge]; }

    // one NaN from a mod's maths (0/0 somewhere) would spread through its island and stay forever, since
    // every sum with it is NaN too. non-finite input counts as 0 in all the setters
    private static double finite(double v) { return Double.isFinite(v) ? v : 0; }

    public void setAmount(int node, double value) { checkNode(node); amount[node] = Math.max(0, finite(value)); }
    /** Signed source term, amount per tick. Negative drains (and stops at empty). */
    public void setInflow(int node, double perTick) { checkNode(node); inflow[node] = finite(perTick); }
    /** Fill (amount/capacity) above which the node counts as over pressure. Infinity = never bursts. */
    public void setBurst(int node, double fill) { checkNode(node); burst[node] = fill > 0 ? fill : Double.POSITIVE_INFINITY; overTicks[node] = 0; }
    /** Capacity changes don't change who is connected, so islands stay valid. */
    public void setCapacity(int node, double value) {
        checkNode(node);
        if (!(value > 0)) throw new IllegalArgumentException("capacity must be > 0: " + value);
        capacity[node] = value;
        topology++; // the step limit depends on capacity
    }
    /** 0 closes the edge without removing it, so a valve toggling doesn't rebuild islands. */
    public void setConductance(int edge, double value) { checkEdge(edge); conductance[edge] = Math.max(0, finite(value)); }
    public void setLift(int edge, double value) { checkEdge(edge); lift[edge] = finite(value); }

    public double total() {
        double sum = 0;
        for (int i = 0; i < nodes; i++) sum += amount[i];
        return sum;
    }

    void checkNode(int id) {
        if (id < 0 || id >= nodes) throw new IndexOutOfBoundsException("node " + id + " of " + nodes);
    }

    private void checkEdge(int id) {
        if (id < 0 || id >= edges) throw new IndexOutOfBoundsException("edge " + id + " of " + edges);
    }

    private void growNodes() {
        int n = amount.length * 2;
        amount = Arrays.copyOf(amount, n);
        capacity = Arrays.copyOf(capacity, n);
        height = Arrays.copyOf(height, n);
        surface = Arrays.copyOf(surface, n);
        inflow = Arrays.copyOf(inflow, n);
        burst = Arrays.copyOf(burst, n);
        relaxRate = Arrays.copyOf(relaxRate, n);
        relaxTarget = Arrays.copyOf(relaxTarget, n);
        overTicks = Arrays.copyOf(overTicks, n);
        adj = Arrays.copyOf(adj, n);
        degree = Arrays.copyOf(degree, n);
    }

    private void growEdges() {
        int n = edgeA.length * 2;
        edgeA = Arrays.copyOf(edgeA, n);
        edgeB = Arrays.copyOf(edgeB, n);
        conductance = Arrays.copyOf(conductance, n);
        lift = Arrays.copyOf(lift, n);
    }
}

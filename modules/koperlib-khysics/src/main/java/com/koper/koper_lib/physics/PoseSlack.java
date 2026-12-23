package com.koper.koper_lib.physics;

/**
 * How far a body may drift from the pose a cache was built at before any answer of that cache could
 * come out different. Exact, no tolerance: the build writes down how close each of its decisions came
 * to flipping (a cell centre to a block edge, a SAT test to its limit, the nearest cell to the
 * runner-up), and a later pose may reuse the cache only while the worst-case movement of every point
 * the build looked at, float rounding included, stays under the smallest of those.
 *
 * Movement bound: a point at body offset {@code o} moves at most {@code |dpos| + a * |o|}, where
 * {@code a} is the Frobenius distance between the two rotation matrices (both the one localToWorld
 * applies and the one quaternionAxes returns, whichever is larger: no unit-quaternion assumption).
 * Rotated unit axes move at most {@code a}, and every SAT limit and box half-extent moves at most a
 * small multiple of it. Everything is folded into one number: {@code |dpos| + a * (reach + 9)} (the 9 covers SAT tests on cells up
 * to about 4 blocks from the point, which is as far as any caller looks).
 * Decisions that compare two distances record half their gap, since both ends move.
 *
 * Margins stay relative to the build pose, so a body that creeps a hair per tick still rebuilds once
 * the creep adds up. Server thread only.
 *
 * Today only the logic cells of a body snapped to the grid use it (KontraEntry). The SAT and nearest-
 * contact margins were tried on the boundary scan and on turned bodies, proven right in two full
 * check-mode game-test runs, and measured slower than just redoing the work: the margins are nearly
 * always tiny there and cost about as much as the scan. The general parts stay for whoever tries again.
 */
final class PoseSlack {
    /**
     * -Dkoperlib.poseSlackCheck=true: every skip also does the full work and compares, and says so in
     * the log when they differ. For test runs; it costs what the skip saves and more.
     */
    static final boolean CHECK = Boolean.getBoolean("koperlib.poseSlackCheck");
    static final boolean STATS = CHECK || Boolean.getBoolean("koperlib.poseSlackStats");
    static int mismatches;

    static void mismatch(String what) {
        mismatches++;
        if (mismatches <= 20) com.koper.koper_lib.coremod.KoperCore.LOGGER.warn("[PoseSlack] skip was WRONG: {}", what);
    }
    private final float[] pos = new float[3];
    private final float[] rot = new float[4];
    private double margin;
    private double reach;
    private boolean valid;
    // below this no pose but the build pose itself could ever pass holds() (its float slack alone is
    // bigger), so the build stops writing margins down the moment one falls under it
    private double hopeless;

    void start(float[] p, float[] r) {
        System.arraycopy(p, 0, pos, 0, 3);
        System.arraycopy(r, 0, rot, 0, 4);
        margin = Double.MAX_VALUE;
        reach = 0;
        valid = true;
        float big = Math.max(Math.max(Math.abs(p[0]), Math.abs(p[1])), Math.abs(p[2])) + 2;
        hopeless = 2 * Math.ulp(big) + 4e-6;
    }

    /** Nothing may be reused until the next start (someone edited the cache in place). */
    void kill() { valid = false; }

    boolean started() { return valid; }

    double margin() { return margin; }

    /** Something took floor(v). It stays the same while v moves less than this. */
    void floorOf(float v) {
        double d = v, f = Math.floor(d);
        decision(Math.min(d - f, f + 1 - d));
    }

    /** A decision that holds while the bound stays under {@code m}. Zero or less: never reusable. */
    void decision(double m) {
        if (m >= margin) return;
        margin = m;
        if (m < hopeless) valid = false;
    }

    /** The build looked at a point this far from the body origin. */
    void offset(float x, float y, float z) {
        double r = Math.sqrt((double)x * x + (double)y * y + (double)z * z);
        if (r > reach) reach = r;
    }

    /** True when the pose is the build pose bit for bit. */
    boolean samePose(float[] p, float[] r) {
        return valid && p[0] == pos[0] && p[1] == pos[1] && p[2] == pos[2]
            && r[0] == rot[0] && r[1] == rot[1] && r[2] == rot[2] && r[3] == rot[3];
    }

    float[] rot() { return rot; }

    /** Every decision the build made still comes out the same at this pose (the discrete checks aside). */
    boolean holds(float[] p, float[] r) {
        if (!valid || margin <= 0) return false;
        double dx = p[0] - pos[0], dy = p[1] - pos[1], dz = p[2] - pos[2];
        double dp = Math.sqrt(dx * dx + dy * dy + dz * dz);
        double a = rotationDistance(rot, r);
        double bound = dp + a * (reach + 9);
        // float rounding at both poses: the add onto pos, and the products in the rotation and SAT
        double big = Math.max(Math.max(Math.abs(p[0]), Math.abs(p[1])), Math.abs(p[2])) + reach + 2;
        double eps = 4 * Math.ulp((float)big) + 1e-6 * (reach + 4);
        return bound + eps < margin;
    }

    static double rotationDistance(float[] a, float[] b) {
        double[] ma = localMatrix(a), mb = localMatrix(b), xa = axesMatrix(a), xb = axesMatrix(b);
        double sm = 0, sx = 0;
        for (int i = 0; i < 9; i++) {
            double d = ma[i] - mb[i]; sm += d * d;
            d = xa[i] - xb[i]; sx += d * d;
        }
        return Math.sqrt(Math.max(sm, sx));
    }

    // v + 2w(q x v) + 2 q x (q x v), what localToWorld and rotateStateVector do, as a matrix
    static double[] localMatrix(float[] q) {
        double x = q[0], y = q[1], z = q[2], w = q[3];
        double[] m = new double[9];
        for (int c = 0; c < 3; c++) {
            double vx = c == 0 ? 1 : 0, vy = c == 1 ? 1 : 0, vz = c == 2 ? 1 : 0;
            double tx = 2 * (y * vz - z * vy), ty = 2 * (z * vx - x * vz), tz = 2 * (x * vy - y * vx);
            m[c] = vx + w * tx + y * tz - z * ty;
            m[3 + c] = vy + w * ty + z * tx - x * tz;
            m[6 + c] = vz + w * tz + x * ty - y * tx;
        }
        return m;
    }

    // quaternionAxes, which drops the |q| = 1 terms differently
    static double[] axesMatrix(float[] q) {
        double x = q[0], y = q[1], z = q[2], w = q[3];
        return new double[]{
            1 - 2 * (y * y + z * z), 2 * (x * y + w * z), 2 * (x * z - w * y),
            2 * (x * y - w * z), 1 - 2 * (x * x + z * z), 2 * (y * z + w * x),
            2 * (x * z + w * y), 2 * (y * z - w * x), 1 - 2 * (x * x + y * y)};
    }
}

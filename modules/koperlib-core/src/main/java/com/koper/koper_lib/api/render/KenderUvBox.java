package com.koper.koper_lib.api.render;

// texture source boxes for scaled block pieces. a scaled copy of a block model normally shows the whole
// texture on every face, shrunk. a source box says which part of a full block's faces the piece shows
// instead: {x, y, z, w, h, d} in unit cube coords. {0,0,0,1,1,1} is the whole texture, the piece's own
// place in the cell gives a cut that lines up with its neighbours, anything else picks a window.
// works for any texture rotation (a log lying on its side) because the uv is fitted from the quad itself
public final class KenderUvBox {

    public static final float[] WHOLE = {0f, 0f, 0f, 1f, 1f, 1f};

    private KenderUvBox() {}

    public static boolean whole(float[] source) {
        if (source == null) return true;
        for (int i = 0; i < 6; i++) if (Math.abs(source[i] - WHOLE[i]) > 1e-5f) return false;
        return true;
    }

    // rewrites the uv of one quad of a full block model so it shows the source box's part of that face.
    // xyz: the 4 corners in unit cube space, uv: the 4 atlas uvs, rewritten in place. a quad not flat on one
    // axis is left alone. the result stays inside the quad's own uv bounds, so a window off the face clamps
    // to its edge instead of reading the next sprite in the atlas
    public static boolean remap(float[] xyz, float[] uv, float[] source) {
        if (whole(source)) return false;
        int n = flatAxis(xyz);
        if (n < 0) return false;
        int a = n == 0 ? 2 : 0, b = n == 1 ? 2 : 1;
        // uv = c + A * pa + B * pb, from three corners that span the plane
        double[] fit = fit(xyz, uv, a, b, 0, 1, 2);
        if (fit == null) fit = fit(xyz, uv, a, b, 0, 1, 3);
        if (fit == null) fit = fit(xyz, uv, a, b, 0, 2, 3);
        if (fit == null) return false;
        float uMin = Float.MAX_VALUE, uMax = -Float.MAX_VALUE, vMin = Float.MAX_VALUE, vMax = -Float.MAX_VALUE;
        for (int c = 0; c < 4; c++) {
            uMin = Math.min(uMin, uv[c * 2]); uMax = Math.max(uMax, uv[c * 2]);
            vMin = Math.min(vMin, uv[c * 2 + 1]); vMax = Math.max(vMax, uv[c * 2 + 1]);
        }
        for (int c = 0; c < 4; c++) {
            double pa = source[a] + xyz[c * 3 + a] * source[a + 3];
            double pb = source[b] + xyz[c * 3 + b] * source[b + 3];
            uv[c * 2] = (float) Math.clamp(fit[0] + fit[1] * pa + fit[2] * pb, uMin, uMax);
            uv[c * 2 + 1] = (float) Math.clamp(fit[3] + fit[4] * pa + fit[5] * pb, vMin, vMax);
        }
        return true;
    }

    // which axis all four corners share, or -1
    private static int flatAxis(float[] xyz) {
        for (int axis = 0; axis < 3; axis++) {
            float v = xyz[axis];
            boolean flat = true;
            for (int c = 1; c < 4; c++) if (Math.abs(xyz[c * 3 + axis] - v) > 1e-4f) { flat = false; break; }
            if (flat) return axis;
        }
        return -1;
    }

    // {cu, Au, Bu, cv, Av, Bv}, or null when the three corners are on one line
    private static double[] fit(float[] xyz, float[] uv, int a, int b, int i, int j, int k) {
        double a0 = xyz[i * 3 + a], b0 = xyz[i * 3 + b];
        double da1 = xyz[j * 3 + a] - a0, db1 = xyz[j * 3 + b] - b0;
        double da2 = xyz[k * 3 + a] - a0, db2 = xyz[k * 3 + b] - b0;
        double det = da1 * db2 - da2 * db1;
        if (Math.abs(det) < 1e-6) return null;
        double[] out = new double[6];
        for (int t = 0; t < 2; t++) {
            double v0 = uv[i * 2 + t], dv1 = uv[j * 2 + t] - v0, dv2 = uv[k * 2 + t] - v0;
            double A = (dv1 * db2 - dv2 * db1) / det;
            double B = (da1 * dv2 - da2 * dv1) / det;
            out[t * 3] = v0 - A * a0 - B * b0;
            out[t * 3 + 1] = A;
            out[t * 3 + 2] = B;
        }
        return out;
    }
}

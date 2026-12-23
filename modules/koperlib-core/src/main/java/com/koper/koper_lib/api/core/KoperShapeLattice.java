package com.koper.koper_lib.api.core;

import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.shapes.BooleanOp;
import net.minecraft.world.phys.shapes.Shapes;
import net.minecraft.world.phys.shapes.VoxelShape;

import java.util.ArrayList;
import java.util.List;

/**
 * Turns many boxes into a cheap {@link VoxelShape}.
 *
 * A voxel shape keeps a grid over every distinct coordinate its boxes have. A model of 152 cubes
 * gives a grid of hundreds of thousands of cells, and joining the cubes one by one, outlining,
 * picking and colliding all walk that grid. Snapping the boxes to a lattice first and merging the
 * filled cells into as few boxes as cover them keeps the grid to a few thousand cells.
 */
public final class KoperShapeLattice {
    private KoperShapeLattice() {}

    /**
     * The boxes on a {@code grid} sized lattice, merged greedily. A lattice cell counts when a box
     * covers more than a pixel of it on every axis, so half a pixel sunk into a floor claims no cell
     * there; a box thinner than that still keeps the cell under its middle.
     */
    public static List<AABB> coarse(List<AABB> boxes, double grid) {
        if (boxes.isEmpty()) return List.of();
        double minX = Double.MAX_VALUE, minY = Double.MAX_VALUE, minZ = Double.MAX_VALUE;
        double maxX = -Double.MAX_VALUE, maxY = -Double.MAX_VALUE, maxZ = -Double.MAX_VALUE;
        for (AABB b : boxes) {
            minX = Math.min(minX, b.minX); minY = Math.min(minY, b.minY); minZ = Math.min(minZ, b.minZ);
            maxX = Math.max(maxX, b.maxX); maxY = Math.max(maxY, b.maxY); maxZ = Math.max(maxZ, b.maxZ);
        }
        int ox = (int) Math.floor(minX / grid), oy = (int) Math.floor(minY / grid), oz = (int) Math.floor(minZ / grid);
        int nx = Math.max(1, (int) Math.ceil(maxX / grid) - ox);
        int ny = Math.max(1, (int) Math.ceil(maxY / grid) - oy);
        int nz = Math.max(1, (int) Math.ceil(maxZ / grid) - oz);
        boolean[] filled = new boolean[nx * ny * nz];
        double margin = Math.min(0.49, 1.0 / 16.0 / grid);
        for (AABB b : boxes) {
            int[] x = span(b.minX / grid - ox, b.maxX / grid - ox, margin, nx);
            int[] y = span(b.minY / grid - oy, b.maxY / grid - oy, margin, ny);
            int[] z = span(b.minZ / grid - oz, b.maxZ / grid - oz, margin, nz);
            for (int i = x[0]; i < x[1]; i++)
                for (int j = y[0]; j < y[1]; j++)
                    for (int k = z[0]; k < z[1]; k++) filled[(k * ny + j) * nx + i] = true;
        }
        List<AABB> out = new ArrayList<>();
        boolean[] used = new boolean[filled.length];
        for (int k = 0; k < nz; k++)
            for (int j = 0; j < ny; j++)
                for (int i = 0; i < nx; i++) {
                    if (!free(filled, used, (k * ny + j) * nx + i)) continue;
                    int w = 1;
                    while (i + w < nx && free(filled, used, (k * ny + j) * nx + i + w)) w++;
                    int h = 1;
                    while (j + h < ny && row(filled, used, nx, ny, i, w, j + h, k)) h++;
                    int d = 1;
                    grow:
                    while (k + d < nz) {
                        for (int jj = j; jj < j + h; jj++) if (!row(filled, used, nx, ny, i, w, jj, k + d)) break grow;
                        d++;
                    }
                    for (int kk = k; kk < k + d; kk++)
                        for (int jj = j; jj < j + h; jj++)
                            for (int ii = i; ii < i + w; ii++) used[(kk * ny + jj) * nx + ii] = true;
                    out.add(new AABB((ox + i) * grid, (oy + j) * grid, (oz + k) * grid,
                            (ox + i + w) * grid, (oy + j + h) * grid, (oz + k + d) * grid));
                }
        return out;
    }

    /** One optimized shape of the boxes. */
    public static VoxelShape union(List<AABB> boxes) {
        VoxelShape out = Shapes.empty();
        for (AABB box : boxes) out = Shapes.joinUnoptimized(out, Shapes.create(box), BooleanOp.OR);
        return out.optimize();
    }

    private static int[] span(double from, double to, double margin, int size) {
        int a = (int) Math.floor(from + margin), b = (int) Math.ceil(to - margin);
        if (b <= a) {
            int mid = (int) Math.floor((from + to) * 0.5);
            a = mid;
            b = mid + 1;
        }
        return new int[] {Math.max(0, a), Math.min(size, b)};
    }

    private static boolean free(boolean[] filled, boolean[] used, int at) {
        return filled[at] && !used[at];
    }

    private static boolean row(boolean[] filled, boolean[] used, int nx, int ny, int i, int w, int j, int k) {
        for (int ii = i; ii < i + w; ii++) if (!free(filled, used, (k * ny + j) * nx + ii)) return false;
        return true;
    }
}

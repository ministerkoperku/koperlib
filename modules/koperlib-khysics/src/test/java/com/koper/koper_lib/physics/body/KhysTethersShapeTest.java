package com.koper.koper_lib.physics.body;

import net.minecraft.core.BlockPos;
import net.minecraft.world.phys.AABB;
import org.joml.Quaternionf;
import org.joml.Vector3d;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

class KhysTethersShapeTest {

    private static double drawnLength(Vector3d[] points) {
        double total = 0;
        for (int i = 0; i + 1 < points.length; i++) total += points[i].distance(points[i + 1]);
        return total;
    }

    @Test
    void aTautRopeIsNearlyStraight() {
        var points = KhysRopeShape.shape(new Vector3d(0, 10, 0), new Vector3d(8, 10, 0), 8);
        double lowest = 10;
        for (var p : points) lowest = Math.min(lowest, p.y);
        assertTrue(10 - lowest < 0.15, "a taut 8 block rope sags " + (10 - lowest));
        assertEquals(new Vector3d(0, 10, 0), points[0]);
        assertEquals(new Vector3d(8, 10, 0), points[points.length - 1]);
    }

    @Test
    void aSlackRopeHangsAboutAsLongAsItIs() {
        var points = KhysRopeShape.shape(new Vector3d(0, 10, 0), new Vector3d(8, 10, 0), 12);
        double drawn = drawnLength(points);
        assertTrue(drawn > 10.8 && drawn < 13, "a 12 block rope is drawn " + drawn + " long");
        assertTrue(points[points.length / 2].y < 7, "a slack rope hangs at " + points[points.length / 2].y);
    }

    @Test
    void ropesAreMadeOfAFewChunkyPieces() {
        assertEquals(4, KhysRopeShape.shape(new Vector3d(), new Vector3d(1, 0, 0), 1).length);
        assertEquals(25, KhysRopeShape.shape(new Vector3d(), new Vector3d(100, 0, 0), 100).length);
    }

    @Test
    void aSlackRopeRestsOnAFloorInsteadOfClippingThroughIt() {
        // flat floor at y = 8: a slack rope hung between y = 9 ends would sag below y = 6 without collision
        var points = KhysRopeShape.shape(new Vector3d(0, 9, 0), new Vector3d(8, 9, 0), 12, (p, r) -> {
            if (p.y < 8.0 + r) { p.y = 8.0 + r; return true; }
            return false;
        });
        for (int i = 1; i < points.length - 1; i++) {
            assertTrue(points[i].y >= 8.0, "joint " + i + " clipped into floor at y=" + points[i].y);
        }
    }

    @Test
    void aRopeWrapsAroundASolidWall() {
        // vertical wall in x in [3, 5], z in [-1, 1]
        var points = KhysRopeShape.shape(new Vector3d(0, 10, 0.2), new Vector3d(8, 10, 0.2), 8.5, (p, r) -> {
            if (p.x > 3 - r && p.x < 5 + r && p.z > -1 - r && p.z < 1 + r) {
                p.z = 1 + r;
                return true;
            }
            return false;
        });
        boolean wrapped = false;
        for (var p : points) {
            if (p.x > 3 && p.x < 5) {
                assertTrue(p.z >= 1.0, "joint clipped into wall at z=" + p.z);
                wrapped = true;
            }
        }
        assertTrue(wrapped, "rope should pass around the wall");
    }

    @Test
    void simplifyReducesStraightRunsWhileKeepingEnds() {
        var straight = KhysRopeShape.shape(new Vector3d(0, 10, 0), new Vector3d(20, 10, 0), 20);
        var lowPoly = KhysRopeShape.simplify(straight, 0.995, 10);
        assertTrue(lowPoly.length < straight.length, "expected fewer joints: " + lowPoly.length + " vs " + straight.length);
        assertEquals(straight[0], lowPoly[0]);
        assertEquals(straight[straight.length - 1], lowPoly[lowPoly.length - 1]);
    }

    @Test
    void aSlackRopeRestsOnAPhysicsBodyDeck() {
        // 3x1x3 deck centered at (4, 8, 0), top surface at y = 8.5
        Set<BlockPos> cells = Set.of(
            new BlockPos(-1, 0, -1), new BlockPos(0, 0, -1), new BlockPos(1, 0, -1),
            new BlockPos(-1, 0, 0),  new BlockPos(0, 0, 0),  new BlockPos(1, 0, 0),
            new BlockPos(-1, 0, 1),  new BlockPos(0, 0, 1),  new BlockPos(1, 0, 1)
        );
        List<AABB> fullCube = List.of(new AABB(0, 0, 0, 1, 1, 1));
        KhysRopeShape.Surface body = KhysRopeShape.bodySurface(
            new float[]{4f, 8f, 0f}, new float[]{0f, 0f, 0f, 1f}, 3.0,
            0.0, 0.0, 0.0, cell -> cells.contains(cell) ? fullCube : null);

        var points = KhysRopeShape.shape(new Vector3d(0, 9.5, 0), new Vector3d(8, 9.5, 0), 9.0, body);
        boolean restedOnDeck = false;
        for (int i = 1; i < points.length - 1; i++) {
            Vector3d p = points[i];
            if (p.x > 2.6 && p.x < 5.4) {
                assertTrue(p.y >= 8.5, "joint " + i + " clipped into physics deck at y=" + p.y);
                restedOnDeck = true;
            }
        }
        assertTrue(restedOnDeck, "rope should pass over and rest on the physics deck");
    }

    @Test
    void aRopeCollidesWithRotatedPhysicsBody() {
        // single 1x1x1 block at (4, 9, 0) rotated 45 deg around Y
        Quaternionf rot = new Quaternionf().rotationY((float) (Math.PI / 4.0));
        List<AABB> fullCube = List.of(new AABB(0, 0, 0, 1, 1, 1));
        KhysRopeShape.Surface body = KhysRopeShape.bodySurface(
            new float[]{4f, 9f, 0f}, new float[]{rot.x, rot.y, rot.z, rot.w}, 2.0,
            0.0, 0.0, 0.0, cell -> cell.equals(BlockPos.ZERO) ? fullCube : null);

        Vector3d inside = new Vector3d(4.0, 9.0, 0.25);
        assertTrue(body.pushOut(inside, 0.1), "point inside rotated physics body should be pushed out");
        // transform back to local space and verify outside [-0.5, 0.5]^3
        org.joml.Quaterniond q = new org.joml.Quaterniond(rot.x, rot.y, rot.z, rot.w);
        Vector3d local = q.transformInverse(new Vector3d(inside).sub(4.0, 9.0, 0.0));
        boolean outside = Math.abs(local.x) >= 0.5 + 0.099
            || Math.abs(local.y) >= 0.5 + 0.099
            || Math.abs(local.z) >= 0.5 + 0.099;
        assertTrue(outside, "point remained inside rotated body: local=" + local);
    }

    @Test
    void aRopeDeflectsAroundAMobBoundingBox() {
        // mob standing at (4, 8, 0) with box width 0.8, height 1.8
        AABB mob = new AABB(3.6, 8.0, -0.4, 4.4, 9.8, 0.4);
        var points = KhysRopeShape.shape(new Vector3d(0, 9.0, 0.15), new Vector3d(8, 9.0, 0.15), 8.2,
            (p, r) -> KhysRopeShape.pushOutOfBox(p, r, mob));
        for (int i = 1; i < points.length - 1; i++) {
            Vector3d p = points[i];
            boolean inside = p.x > mob.minX && p.x < mob.maxX
                && p.y > mob.minY && p.y < mob.maxY
                && p.z > mob.minZ && p.z < mob.maxZ;
            assertFalse(inside, "joint " + i + " clipped through mob box at " + p);
        }
    }
}

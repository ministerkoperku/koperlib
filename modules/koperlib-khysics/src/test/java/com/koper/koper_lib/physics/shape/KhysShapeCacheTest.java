package com.koper.koper_lib.physics.shape;

import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.shapes.BooleanOp;
import net.minecraft.world.phys.shapes.Shapes;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;

class KhysShapeCacheTest {
    @Test
    void repeatedCompoundCollisionQueriesReuseTheSameExactShape() {
        var boxes = List.of(new AABB(0, 0, 0, 0.25, 0.5, 1), new AABB(0.75, 0, 0, 1, 0.75, 1));
        var expected = Shapes.or(Shapes.box(0, 0, 0, 0.25, 0.5, 1), Shapes.box(0.75, 0, 0, 1, 0.75, 1));
        var actual = KhysShapeCache.collisionVoxel(boxes);

        assertFalse(Shapes.joinIsNotEmpty(expected, actual, BooleanOp.NOT_SAME));
        assertSame(actual, KhysShapeCache.collisionVoxel(boxes));
    }

    @Test
    void aParkedQuarterTurnRotatesACellShapeAroundItsCenter() {
        float halfTurnComponent = (float) Math.sqrt(0.5);
        var rotation = KhysShapeCache.gridRotation(new float[]{0, halfTurnComponent, 0, halfTurnComponent});
        var eastPanel = List.of(new AABB(0.8125, 0, 0, 1, 1, 1));
        var northPanel = Shapes.box(0, 0, 0, 1, 1, 0.1875);

        var turned = KhysShapeCache.inWorldAxes(eastPanel, rotation);

        assertFalse(Shapes.joinIsNotEmpty(northPanel, KhysShapeCache.collisionVoxel(turned), BooleanOp.NOT_SAME));
        assertSame(turned, KhysShapeCache.inWorldAxes(eastPanel, rotation));
    }
}

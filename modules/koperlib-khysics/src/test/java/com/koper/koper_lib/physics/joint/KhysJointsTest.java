package com.koper.koper_lib.physics.joint;

import com.koper.koper_lib.physics.KoperPhys.JointSpec;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class KhysJointsTest {
    private static JointSpec spec(long a, long b) {
        return new JointSpec(a, b, new float[]{0, 0, 0}, new float[]{0, 1, 0}, new float[]{0, 1, 0},
            false, 0f, 0f, Float.NaN, Float.NaN);
    }

    @Test void removingAJointForgetsEverythingAboutIt() {
        var joints = new KhysJoints();
        joints.add(7, 1, spec(10, 11));
        joints.update(7, j -> j.withPosition(new KhysJoints.PositionMotor(1f, 2f, 3f, 4f, false))
            .withBladeHand(-1f).withStretched(true));
        joints.remove(7);
        assertNull(joints.get(7));
        assertFalse(joints.specs().containsKey(7L));
        assertEquals(0, joints.size());
        // a reused id starts clean, no stale servo, hand or stretch warning
        joints.add(7, 1, spec(10, 11));
        var fresh = joints.get(7);
        assertNull(fresh.position());
        assertNull(fresh.bladeHand());
        assertFalse(fresh.stretched());
    }

    @Test void updateOfAGoneJointDoesNotBringItBack() {
        var joints = new KhysJoints();
        joints.update(3, j -> j.withBladeHand(1f));
        assertFalse(joints.contains(3));
    }

    @Test void touchingFindsBothEndsAndWorldJoints() {
        var joints = new KhysJoints();
        joints.add(1, 1, spec(10, 11));
        joints.add(2, 1, spec(11, 12));
        joints.add(3, 1, spec(11, 0));
        joints.add(4, 1, spec(20, 21));
        var ids = joints.touching(11).stream().map(KhysJoints.Joint::id).sorted().toList();
        assertEquals(java.util.List.of(1L, 2L, 3L), ids);
        assertArrayEquals(new long[]{11, 0}, joints.get(3).ends());
    }

    @Test void touchingIndexFollowsSpecChangesRemovalsAndReusedIds() {
        var joints = new KhysJoints();
        joints.add(1, 1, spec(10, 11));
        joints.update(1, j -> j.withSpec(spec(10, 12)));      // B end moved to 12
        assertTrue(joints.touching(11).isEmpty());
        assertEquals(1, joints.touching(12).size());
        joints.update(1, j -> j.withBladeHand(1f));           // no spec change, still indexed
        assertEquals(1, joints.touching(10).size());
        joints.add(1, 1, spec(30, 31));                      // same id, new joint
        assertTrue(joints.touching(10).isEmpty());
        assertEquals(1, joints.touching(31).size());
        joints.remove(1);
        assertTrue(joints.touching(30).isEmpty());
        joints.add(2, 1, spec(40, 41));
        joints.clear();
        assertTrue(joints.touching(40).isEmpty());
        joints.touching(99).add(null);                       // still a fresh mutable list for callers
    }

    @Test void specViewIsLiveAndReadOnly() {
        var joints = new KhysJoints();
        Map<Long, JointSpec> view = joints.specs();
        joints.add(5, 1, spec(1, 2));
        assertEquals(1, view.size());
        assertEquals(2L, view.get(5L).b());
        joints.update(5, j -> j.withSpec(spec(1, 3)));
        assertEquals(3L, view.get(5L).b());
        assertEquals(Map.of(5L, view.get(5L)), new HashMap<>(view));
        assertThrows(UnsupportedOperationException.class, () -> view.put(6L, spec(1, 2)));
        assertThrows(UnsupportedOperationException.class, () -> view.remove(5L));
        assertThrows(UnsupportedOperationException.class, view::clear);
        assertTrue(joints.contains(5));
    }
}

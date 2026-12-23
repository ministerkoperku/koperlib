package com.koper.koper_lib.physics.joint;

import com.koper.koper_lib.physics.KoperPhys.JointSpec;

import java.util.AbstractMap;
import java.util.AbstractSet;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.UnaryOperator;

/**
 * Every live joint and everything Java remembers about it, in one record per joint.
 *
 * <p>Before this a joint was spread over six maps keyed by the same id (world, ends, spec, blade
 * hand, position motor, stretched flag). Each removal path had to clear all six by hand, and the
 * stretched flag was never cleared at all. A joint now goes in and out as one record, so it cannot
 * be half forgotten.
 */
public final class KhysJoints {

    public record PositionMotor(float target, float stiffness, float damping, float maxForce,
                                boolean forceBased) {}

    /**
     * @param world      native world handle the joint lives in
     * @param spec       creation params plus the last motor/limit command, what saves restore from
     * @param position   last position servo, null when the joint runs on a velocity motor
     * @param bladeHand  last blade hand the engine accepted, null when nobody set it (native +1)
     * @param stretched  the stretch watchdog already warned about this joint
     */
    public record Joint(long id, long world, JointSpec spec, PositionMotor position, Float bladeHand,
                        boolean stretched) {
        public boolean touches(long body) {
            return spec.a() == body || spec.b() == body;
        }

        public long[] ends() {
            return new long[]{spec.a(), spec.b()};
        }

        public Joint withSpec(JointSpec value) {
            return new Joint(id, world, value, position, bladeHand, stretched);
        }

        public Joint withPosition(PositionMotor value) {
            return new Joint(id, world, spec, value, bladeHand, stretched);
        }

        public Joint withBladeHand(float value) {
            return new Joint(id, world, spec, position, value, stretched);
        }

        public Joint withStretched(boolean value) {
            return new Joint(id, world, spec, position, bladeHand, value);
        }
    }

    private final Map<Long, Joint> joints = new ConcurrentHashMap<>();
    private final Map<Long, JointSpec> specs = new SpecView();
    // body -> ids of joints with that body on an end. "which joint holds this bearing's plate" scanned
    // every joint in the world, several times per engine per tick (16 % of the server thread in an omni
    // profile); the index makes it the handful of joints the body actually has
    private final Map<Long, Set<Long>> byBody = new ConcurrentHashMap<>();

    public void add(long id, long world, JointSpec spec) {
        Joint old = joints.put(id, new Joint(id, world, spec, null, null, false));
        if (old != null) unindex(old);
        index(id, spec);
    }

    private void index(long id, JointSpec spec) {
        if (spec == null) return;
        byBody.computeIfAbsent(spec.a(), k -> ConcurrentHashMap.newKeySet()).add(id);
        byBody.computeIfAbsent(spec.b(), k -> ConcurrentHashMap.newKeySet()).add(id);
    }

    private void unindex(Joint joint) {
        JointSpec spec = joint.spec();
        if (spec == null) return;
        for (long body : new long[]{spec.a(), spec.b()}) {
            byBody.computeIfPresent(body, (k, ids) -> {
                ids.remove(joint.id());
                return ids.isEmpty() ? null : ids;
            });
        }
    }

    public Joint get(long id) {
        return joints.get(id);
    }

    public JointSpec spec(long id) {
        Joint joint = joints.get(id);
        return joint == null ? null : joint.spec();
    }

    public boolean contains(long id) {
        return joints.containsKey(id);
    }

    /** Replaces the record atomically. Does nothing for a joint that is already gone. */
    public void update(long id, UnaryOperator<Joint> change) {
        Joint[] before = new Joint[1];
        Joint after = joints.computeIfPresent(id, (key, joint) -> { before[0] = joint; return change.apply(joint); });
        // only a new spec can move the ends; motor/flag updates leave the index alone
        if (before[0] != null && after != null && before[0].spec() != after.spec()) {
            unindex(before[0]);
            index(id, after.spec());
        }
    }

    public Joint remove(long id) {
        Joint gone = joints.remove(id);
        if (gone != null) unindex(gone);
        return gone;
    }

    public Collection<Joint> all() {
        return Collections.unmodifiableCollection(joints.values());
    }

    /** Joints with this body on either end, in no particular order. */
    public List<Joint> touching(long body) {
        Set<Long> ids = byBody.get(body);
        if (ids == null) return new ArrayList<>();
        List<Joint> out = new ArrayList<>(ids.size());
        for (long id : ids) {
            Joint joint = joints.get(id);
            if (joint != null && joint.touches(body)) out.add(joint);
        }
        return out;
    }

    /** Read-only live view, id to spec. Kept because a lot of callers grew up on a map. */
    public Map<Long, JointSpec> specs() {
        return specs;
    }

    public int size() {
        return joints.size();
    }

    public void clear() {
        joints.clear();
        byBody.clear();
    }

    // a live read-only map over the records. get/containsKey stay O(1), callers hit them every tick
    private final class SpecView extends AbstractMap<Long, JointSpec> {
        @Override public JointSpec get(Object key) {
            Joint joint = joints.get(key);
            return joint == null ? null : joint.spec();
        }

        @Override public boolean containsKey(Object key) {
            return joints.containsKey(key);
        }

        @Override public int size() {
            return joints.size();
        }

        @Override public Set<Entry<Long, JointSpec>> entrySet() {
            return new AbstractSet<>() {
                @Override public Iterator<Entry<Long, JointSpec>> iterator() {
                    Iterator<Joint> inner = joints.values().iterator();
                    return new Iterator<>() {
                        @Override public boolean hasNext() {
                            return inner.hasNext();
                        }

                        @Override public Entry<Long, JointSpec> next() {
                            Joint joint = inner.next();
                            return Map.entry(joint.id(), joint.spec());
                        }
                    };
                }

                @Override public int size() {
                    return joints.size();
                }
            };
        }
    }
}

package com.koper.koper_lib.kodel;

import org.joml.Matrix4f;
import org.joml.Quaternionf;
import org.joml.Vector3f;

import java.util.ArrayList;
import java.util.List;

/**
 * Client side jiggle (spring bone) physics for Kodel models. Pure Java, no native, no
 * Minecraft: a jiggled bone gets a tail point that is a damped spring chasing where the
 * animation puts it, in world space, so walking, turning and jumping swing it. The bone is
 * then turned about its pivot to point at the tail, and its children follow.
 *
 * <p>Not Rapier on purpose. A spring bone is a few vector ops per bone per frame; a rigid
 * body world would add a native, a solver and collision for nothing. Nothing here is sent
 * anywhere, every client simulates the bones it draws.
 *
 * <p>A {@link Mode#JELLY} bone does not turn. Its middle is a free spring point and the bone
 * is sheared toward it, keeping its volume: the top of a pudding lags behind when the
 * wearer starts walking, wobbles back, and squashes when they land.
 *
 * <p>Damping works on the speed relative to the animated pose, so walking or flying at a
 * steady speed leaves the bones at rest; starting, stopping, turning and jumping swing them.
 *
 * <p>One {@link Rig} per drawn model instance. Call {@link Rig#apply} after sampling the
 * pose and before rendering it.
 */
public final class KodelJiggle {
    /** Gravity at {@code gravity = 1}, blocks per second squared. */
    public static final float GRAVITY = 9.81f;
    public static final int MAX_SPRINGS = 64;

    private static final float STEP = 1f / 120f;
    private static final int MAX_STEPS = 24;
    // a hitch is simulated as at most this much time, the bones swing on instead of snapping
    private static final double MAX_GAP = 0.1;
    // gone this long (tabbed out, out of range, clock reset) restarts at rest
    private static final double MAX_ABSENCE = 2.0;
    // the tail jumping this far in one frame is a teleport, not motion
    private static final float TELEPORT = 4f;

    private KodelJiggle() {}

    /** How a spring moves its bone. */
    public enum Mode {
        /** Turns about the pivot toward the tail point; the bone keeps its shape. */
        SWING,
        /** Shears and squashes toward the tail point, keeping its volume; the bone does not turn. */
        JELLY;

        public String id() {
            return name().toLowerCase(java.util.Locale.ROOT);
        }

        /** {@code "swing"} or {@code "jelly"}, any case; anything else is null. */
        public static Mode byId(String id) {
            for (Mode m : values()) if (m.id().equalsIgnoreCase(id)) return m;
            return null;
        }
    }

    /**
     * One jiggled bone.
     *
     * @param stiffness spring pull toward the animated pose, 1/s². 20 floppy, 150 springy, 600 stiff
     * @param damping   velocity loss per second. 2 wobbles long, 10 settles fast
     * @param gravity   share of {@link #GRAVITY} that pulls the tail down
     * @param limit     largest swing away from the animated pose, degrees. A jelly bone's
     *                  middle moves at most {@code limit / 90} of its distance from the pivot
     * @param mode      swing or jelly
     */
    public record Spring(String bone, float stiffness, float damping, float gravity, float limit, Mode mode) {
        public static final float DEFAULT_STIFFNESS = 150f, DEFAULT_DAMPING = 8f,
            DEFAULT_GRAVITY = 0.3f, DEFAULT_LIMIT = 70f;
        /** Jelly wants to be soft and wobble for a while. */
        public static final float JELLY_STIFFNESS = 70f, JELLY_DAMPING = 3f,
            JELLY_GRAVITY = 0.2f, JELLY_LIMIT = 40f;

        public Spring {
            if (bone == null || bone.isEmpty()) throw new IllegalArgumentException("spring needs a bone");
            if (!(stiffness >= 0 && stiffness <= 10000)) throw new IllegalArgumentException("stiffness must be in [0,10000]");
            if (!(damping >= 0 && damping <= 1000)) throw new IllegalArgumentException("damping must be in [0,1000]");
            if (!(gravity >= -10 && gravity <= 10)) throw new IllegalArgumentException("gravity must be in [-10,10]");
            if (!(limit >= 0 && limit <= 180)) throw new IllegalArgumentException("limit must be in [0,180]");
            if (mode == null) mode = Mode.SWING;
        }

        public Spring(String bone, float stiffness, float damping, float gravity, float limit) {
            this(bone, stiffness, damping, gravity, limit, Mode.SWING);
        }

        public static Spring of(String bone) {
            return new Spring(bone, DEFAULT_STIFFNESS, DEFAULT_DAMPING, DEFAULT_GRAVITY, DEFAULT_LIMIT);
        }

        public static Spring jelly(String bone) {
            return new Spring(bone, JELLY_STIFFNESS, JELLY_DAMPING, JELLY_GRAVITY, JELLY_LIMIT, Mode.JELLY);
        }
    }

    public static final class Rig {
        private final KodelModel model;
        private final Node[] byBone;
        private final List<Node> nodes = new ArrayList<>();
        private double last = Double.NaN;
        private boolean resting = true;
        private float strength = 1;

        // scratch, a rig is only touched by the render thread
        private final Matrix4f world = new Matrix4f(), inverse = new Matrix4f(), delta = new Matrix4f();
        private final Vector3f pivot = new Vector3f(), target = new Vector3f(), dir = new Vector3f(),
            want = new Vector3f(), rest = new Vector3f();
        private final Quaternionf scaled = new Quaternionf();
        private final Matrix4f shape = new Matrix4f();

        /** Springs naming bones the model lacks are skipped, so a pack typo does not break the model. */
        public Rig(KodelModel model, List<Spring> springs) {
            this.model = model;
            this.byBone = new Node[model.bones.size()];
            for (Spring s : springs) {
                if (nodes.size() == MAX_SPRINGS) break;
                int i = model.boneIndex(s.bone());
                if (i < 0 || byBone[i] != null) continue;
                var n = new Node(i, s, restTail(model, i));
                byBone[i] = n;
                nodes.add(n);
            }
        }

        public boolean isEmpty() {
            return nodes.isEmpty();
        }

        /** The model the springs were laid on; a reloaded model needs a new rig. */
        public KodelModel model() {
            return model;
        }

        /**
         * How much of the swing is shown, 0 none, 1 all of it. The springs keep running, so
         * turning it down and back up does not jerk.
         */
        public void strength(float strength) {
            this.strength = Float.isFinite(strength) ? Math.clamp(strength, 0f, 1f) : 1f;
        }

        public float strength() {
            return strength;
        }

        /** Drops the motion; the next frame starts at the animated pose. */
        public void reset() {
            last = Double.NaN;
            resting = true;
        }

        /**
         * Turns the jiggled bones of {@code boneWorld} (16 column-major floats per bone, model
         * pixels, parents before children as {@link KodelSampler} writes them) in place.
         *
         * @param modelToWorld model pixels to world blocks, the same transform the model is drawn with
         * @param time         seconds on any steady clock; drawing the same time twice re-uses the step
         */
        public void apply(float[] boneWorld, Matrix4f modelToWorld, double time) {
            if (nodes.isEmpty()) return;
            double dt = time - last;
            // only a first frame or a long absence starts at rest. a lag spike used to as well and
            // snapped every bone back mid swing, now it is stepped as a short frame. a clock that
            // runs back a little (tick vs partial tick) re-uses the last step instead
            boolean restart = resting || !(Math.abs(dt) <= MAX_ABSENCE);
            boolean step = restart || dt > 0;
            if (step) last = time;
            resting = false;

            Matrix4f[] fix = new Matrix4f[byBone.length];
            for (int i = 0; i < byBone.length; i++) {
                int parent = model.bones.get(i).parent;
                Matrix4f carried = parent >= 0 ? fix[parent] : null;
                Node node = byBone[i];
                if (carried == null && node == null) continue;
                world.set(boneWorld, i * KodelSampler.MAT4_FLOATS);
                Matrix4f original = new Matrix4f(world);
                if (carried != null) world.mulLocal(carried);
                if (node != null) {
                    if (step) node.step(this, modelToWorld, restart, restart ? 0 : (float) dt);
                    float[] p = model.bones.get(i).pivot;
                    world.translate(p[0], p[1], p[2]);
                    if (node.spring.mode() == Mode.JELLY) world.mul(node.shape(shape, strength, p));
                    else world.rotate(strength >= 1 ? node.turn : scaled.identity().slerp(node.turn, strength));
                    world.translate(-p[0], -p[1], -p[2]);
                }
                world.get(boneWorld, i * KodelSampler.MAT4_FLOATS);
                // children ride on final * original^-1. a bone scaled to zero hides its children
                // anyway, so a singular one just stops carrying
                if (Math.abs(original.determinant()) > 1e-12f) fix[i] = original.invert().mulLocal(world);
                else fix[i] = carried;
            }
        }
    }

    private static final class Node {
        final int bone;
        final Spring spring;
        final Vector3f restTail;
        final Vector3f tail = new Vector3f(), velocity = new Vector3f(), lastTarget = new Vector3f(),
            lastPivot = new Vector3f();
        final Quaternionf turn = new Quaternionf();
        // jelly: where the middle sits relative to the animated one, in the bone's rest space (pixels)
        final Vector3f offset = new Vector3f();

        Node(int bone, Spring spring, Vector3f restTail) {
            this.bone = bone;
            this.spring = spring;
            this.restTail = restTail;
        }

        /**
         * The jelly deform about the pivot: shear that carries the rest middle onto
         * {@code middle + offset * strength}, then thin or fatten across the bone so the
         * volume stays the same.
         */
        Matrix4f shape(Matrix4f out, float strength, float[] pivot) {
            out.identity();
            float vx = restTail.x - pivot[0], vy = restTail.y - pivot[1], vz = restTail.z - pivot[2];
            float l2 = vx * vx + vy * vy + vz * vz;
            if (!(l2 > 1e-8f)) return out;
            float ux = offset.x * strength, uy = offset.y * strength, uz = offset.z * strength;
            // squashing flat would invert the bone; past 70% squash it just stops squashing
            float along = (ux * vx + uy * vy + uz * vz) / l2;
            if (along < -0.7f) {
                float fix = -0.7f - along;
                ux += vx * fix;
                uy += vy * fix;
                uz += vz * fix;
                along = -0.7f;
            }
            float det = 1 + along;
            // I + u v^T / |v|^2, column major: column c is v_c / |v|^2 * u
            out.m00(1 + ux * vx / l2).m01(uy * vx / l2).m02(uz * vx / l2)
                .m10(ux * vy / l2).m11(1 + uy * vy / l2).m12(uz * vy / l2)
                .m20(ux * vz / l2).m21(uy * vz / l2).m22(1 + uz * vz / l2);
            // across the bone by 1/sqrt(det): det(shear) * det(this) = 1, the jelly keeps its volume
            float s = (float) (1 / Math.sqrt(det)), n = (float) Math.sqrt(l2);
            float nx = vx / n, ny = vy / n, nz = vz / n, a = 1 - s;
            Matrix4f across = new Matrix4f(
                s + a * nx * nx, a * nx * ny, a * nx * nz, 0,
                a * ny * nx, s + a * ny * ny, a * ny * nz, 0,
                a * nz * nx, a * nz * ny, s + a * nz * nz, 0,
                0, 0, 0, 1);
            return out.mul(across);
        }

        // rig.world holds this bone's matrix with its ancestors' jiggle already in it
        void step(Rig rig, Matrix4f modelToWorld, boolean restart, float frame) {
            float[] p = rig.model.bones.get(bone).pivot;
            Matrix4f toWorld = new Matrix4f(modelToWorld).mul(rig.world);
            toWorld.transformPosition(p[0], p[1], p[2], rig.pivot);
            toWorld.transformPosition(restTail, rig.target);
            float length = rig.target.distance(rig.pivot);
            if (restart || !(length > 1e-6f) || rig.target.distance(lastTarget) > TELEPORT
                    || !Float.isFinite(tail.x + tail.y + tail.z)) {
                tail.set(rig.target);
                velocity.zero();
                lastTarget.set(rig.target);
                lastPivot.set(rig.pivot);
                turn.identity();
                offset.zero();
                return;
            }

            float dt = (float) Math.min(frame, MAX_GAP);
            if (frame > dt) {
                // a hitch: only the last MAX_GAP is simulated, the rest of the way the bone is
                // carried along stiffly instead of being yanked at hitch speed
                float carried = 1 - dt / frame;
                Vector3f shift = new Vector3f(rig.target).sub(lastTarget).mul(carried);
                tail.add(shift);
                lastTarget.add(shift);
                lastPivot.lerp(rig.pivot, carried);
            }
            if (!(dt > 0)) return;

            int steps = Math.min(MAX_STEPS, Math.max(1, Math.round(dt / STEP)));
            float k = spring.stiffness(), drag = spring.damping(), g = spring.gravity() * GRAVITY;
            // semi-implicit euler holds while k * h² < 4; a very stiff spring takes smaller steps
            steps = Math.min(MAX_STEPS * 4, Math.max(steps, (int) Math.ceil(dt * Math.sqrt(k) / 1.5f)));
            float h = dt / steps;
            float decay = (float) Math.exp(-drag * h);
            // the animated pose moves at this speed all frame; damping only eats speed relative to it,
            // so a steady walk does not drag the tail out to its limit (it did, and flapped there)
            Vector3f carry = new Vector3f(rig.target).sub(lastTarget).div(dt);
            boolean jelly = spring.mode() == Mode.JELLY;
            float limit = (float) Math.toRadians(spring.limit());
            float reach = length * spring.limit() / 90f;
            Vector3f goal = new Vector3f(), origin = new Vector3f(), before = new Vector3f();
            for (int s = 1; s <= steps; s++) {
                // the animated tail and pivot moved over the whole frame, chase them a slice at a time.
                // the pivot used to jump straight to the end of the frame while the goal crept up on it,
                // which pointed fast moving bones backwards for a frame
                float f = (float) s / steps;
                lastTarget.lerp(rig.target, f, goal);
                lastPivot.lerp(rig.pivot, f, origin);
                velocity.x += k * (goal.x - tail.x) * h;
                velocity.y += (k * (goal.y - tail.y) - g) * h;
                velocity.z += k * (goal.z - tail.z) * h;
                // exact decay, an explicit drag term blows up once damping * h passes 2
                velocity.sub(carry).mul(decay).add(carry);
                before.set(tail);
                tail.fma(h, velocity);
                if (jelly) {
                    tail.sub(goal, rig.dir);
                    if (rig.dir.length() > reach) goal.add(rig.dir.normalize(reach), tail);
                } else {
                    // the bone does not stretch: back onto the sphere around the pivot
                    tail.sub(origin, rig.dir);
                    if (rig.dir.lengthSquared() < 1e-12f) goal.sub(origin, rig.dir);
                    rig.dir.normalize(length);
                    goal.sub(origin, rig.want).normalize();
                    float angle = rig.want.angle(new Vector3f(rig.dir).normalize());
                    if (angle > limit && angle > 1e-5f) {
                        // swing back to the cone edge along the arc
                        Quaternionf back = new Quaternionf().rotationTo(new Vector3f(rig.dir).normalize(), rig.want);
                        new Quaternionf().slerp(back, (angle - limit) / angle).transform(rig.dir);
                    }
                    origin.add(rig.dir, tail);
                }
                // the projection is the true move, keep velocity honest with it
                tail.sub(before, velocity).div(h);
            }
            lastTarget.set(rig.target);
            lastPivot.set(rig.pivot);

            // world tail back into this bone's rest frame
            if (Math.abs(toWorld.determinant()) < 1e-12f) {
                turn.identity();
                offset.zero();
                return;
            }
            Matrix4f back = toWorld.invert(rig.inverse);
            if (jelly) {
                back.transformDirection(tail.x - rig.target.x, tail.y - rig.target.y, tail.z - rig.target.z, offset);
                return;
            }
            Vector3f local = back.transformPosition(tail, new Vector3f());
            local.sub(p[0], p[1], p[2]);
            restTail.sub(p[0], p[1], p[2], rig.rest);
            if (local.lengthSquared() < 1e-12f || rig.rest.lengthSquared() < 1e-12f) turn.identity();
            else turn.rotationTo(rig.rest.normalize(), local.normalize());
        }
    }

    /**
     * Where a bone points: the middle of its own cubes, else of its descendants' cubes, else its
     * first child's pivot, else four pixels down. In the model's rest space, like the pivot.
     */
    static Vector3f restTail(KodelModel model, int index) {
        var bone = model.bones.get(index);
        Vector3f pivot = new Vector3f(bone.pivot);
        Vector3f c = cubeCentre(List.of(bone));
        if (c == null) {
            List<KodelModel.KodelBone> below = new ArrayList<>();
            for (int i = index + 1; i < model.bones.size(); i++)
                if (descends(model, i, index)) below.add(model.bones.get(i));
            c = cubeCentre(below);
            if (c == null)
                for (var b : below) if (b.parent == index) { c = new Vector3f(b.pivot); break; }
        }
        if (c == null || c.distanceSquared(pivot) < 0.25f) c = new Vector3f(pivot).add(0, -4, 0);
        return c;
    }

    private static boolean descends(KodelModel model, int bone, int ancestor) {
        for (int p = model.bones.get(bone).parent, guard = 0; p >= 0 && guard < 1024; p = model.bones.get(p).parent, guard++)
            if (p == ancestor) return true;
        return false;
    }

    private static Vector3f cubeCentre(List<KodelModel.KodelBone> bones) {
        Vector3f sum = new Vector3f();
        float weight = 0;
        for (var b : bones)
            for (var cube : b.cubes) {
                float w = Math.max(1e-3f, cube.size[0] * cube.size[1] * cube.size[2]);
                // a rotated cube's centre turns with it about the cube pivot
                Vector3f centre = new Vector3f(cube.origin[0] + cube.size[0] / 2,
                    cube.origin[1] + cube.size[1] / 2, cube.origin[2] + cube.size[2] / 2);
                centre.sub(cube.pivot[0], cube.pivot[1], cube.pivot[2])
                    .rotate(new Quaternionf(cube.rotation[0], cube.rotation[1], cube.rotation[2], cube.rotation[3]))
                    .add(cube.pivot[0], cube.pivot[1], cube.pivot[2]);
                sum.fma(w, centre);
                weight += w;
            }
        return weight > 0 ? sum.div(weight) : null;
    }
}

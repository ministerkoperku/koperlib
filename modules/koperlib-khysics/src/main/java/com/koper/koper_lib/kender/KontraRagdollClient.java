package com.koper.koper_lib.kender;

import com.koper.koper_lib.network.KontraRagdollPayloads;
import com.koper.koper_lib.physics.KontraImpact;
import com.koper.koper_lib.physics.KontraRagdoll;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking;
import net.minecraft.client.Minecraft;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import org.joml.Quaternionf;
import org.joml.Vector3f;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

// client half of the ragdoll: plays the server's bone poses back on the physics clock, mirrors the
// physical hitbox, moves the local player with its body and blends back to the normal pose on
// stand up. poses arrive once a server tick but cover an uneven 2 to 4 physics steps each, and the
// packets themselves jitter; interpolating packet to packet stuttered. a short buffer played about
// 100 ms behind the newest step runs at a steady 60 steps per second instead.
public final class KontraRagdollClient {
    private KontraRagdollClient() {}

    private static final int BLEND_TICKS = 6;
    // the standing frame to model space: x and y flipped, a half turn about z
    private static final Quaternionf FLIP = new Quaternionf().rotationZ((float) Math.PI);

    private static final int DELAY_STEPS = 7, BUFFER = 20;

    private static final class Body {
        final java.util.ArrayDeque<KontraRagdollPayloads.Pose> poses = new java.util.ArrayDeque<>();
        KontraRagdollPayloads.Pose cur;
        double playhead = Double.NaN; // physics step being shown
        long lastNanos;
        Quaternionf headStart, cameraStart; // first-person view at the first drawn pose
        int blend; // ticks left of standing back up, 0 while ragdolled
    }

    /**
     * One frame: the trunk's world position and rotation, its rest centre in the standing frame,
     * each other bone's rotation relative to the trunk in model space by part name, and the blend weight.
     */
    public record Frame(Vec3 trunk, Quaternionf rotation, Vector3f trunkRest, Map<String, Quaternionf> parts, float weight,
                        Vec3 at, Vec3 head, Quaternionf headRotation, AABB box) {}

    private static final Map<Integer, Body> BODIES = new HashMap<>();
    private static final Map<Long, Long> LAST_REPORT = new HashMap<>();

    public static void init() {
        ClientTickEvents.END_CLIENT_TICK.register(KontraRagdollClient::tick);
        KontraImpact.CLIENT_REPORT = (entity, kontraId) -> {
            var mc = Minecraft.getInstance();
            if (entity != mc.player || mc.level == null) return;
            long now = mc.level.getGameTime();
            Long last = LAST_REPORT.get(kontraId);
            if (last != null && now - last < 4 && now >= last) return;
            LAST_REPORT.put(kontraId, now);
            ClientPlayNetworking.send(new KontraRagdollPayloads.Hit(kontraId));
        };
    }

    public static void clear() {
        BODIES.clear();
        LAST_REPORT.clear();
        KontraRagdollModels.clear();
    }

    public static void receive(KontraRagdollPayloads.Pose p) {
        var mc = Minecraft.getInstance();
        if (mc.level == null) return;
        Entity e = mc.level.getEntity(p.entityId());
        Body b = BODIES.get(p.entityId());
        if (!p.active()) {
            if (b != null) b.blend = BLEND_TICKS;
            if (e != null) {
                KontraRagdoll.setBox(e, null);
                e.refreshDimensions();
                float[] at = p.at();
                // the local player places itself; the server found it a clear spot to stand in
                if (e == mc.player) { e.setDeltaMovement(Vec3.ZERO); e.setPos(at[0], at[1], at[2]); }
                else e.setPos(e.position());
            }
            return;
        }
        if (b == null || b.blend > 0 || b.cur.names().size() != p.names().size()) {
            b = new Body();
            BODIES.put(p.entityId(), b);
        }
        if (b.poses.isEmpty() || p.step() > b.poses.peekLast().step()) {
            b.poses.addLast(p);
            while (b.poses.size() > BUFFER) b.poses.removeFirst();
        }
        b.cur = p;
        if (e == null) return;
        float[] r = p.box(), at = p.at();
        KontraRagdoll.setBox(e, new AABB(r[0], r[1], r[2], r[3], r[4], r[5]));
        // the local player is moved each tick from the same smoothed playback the model is drawn from
        if (e != mc.player) e.setPos(e.position());
        else if (b.poses.size() == 1) { e.setDeltaMovement(Vec3.ZERO); e.setPos(at[0], at[1], at[2]); }
    }

    public static boolean localRagdolled() {
        var player = Minecraft.getInstance().player;
        return player != null && KontraRagdoll.isRagdolled(player);
    }

    public static Frame frame(Entity e, float partial) {
        Body b = BODIES.get(e.getId());
        if (b == null || b.cur == null) return null;
        KontraRagdollPayloads.Pose from = b.cur, to = b.cur;
        float k = 1f;
        if (b.blend == 0 && b.poses.size() > 1) {
            advance(b);
            for (var p : b.poses) {
                if (p.step() <= b.playhead) from = p;
                if (p.step() >= b.playhead) { to = p; break; }
            }
            if (b.playhead <= b.poses.peekFirst().step()) from = to = b.poses.peekFirst();
            if (b.playhead >= b.poses.peekLast().step()) from = to = b.poses.peekLast();
            k = to.step() == from.step() ? 1f : (float) ((b.playhead - from.step()) / (to.step() - from.step()));
        }
        float[] a = from.bones(), c = to.bones();
        List<String> names = b.cur.names();
        Quaternionf[] rot = new Quaternionf[names.size()];
        for (int i = 0; i < names.size(); i++) {
            int o = i * 7;
            rot[i] = new Quaternionf(a[o + 3], a[o + 4], a[o + 5], a[o + 6]).slerp(new Quaternionf(c[o + 3], c[o + 4], c[o + 5], c[o + 6]), k);
        }
        Vec3 trunk = new Vec3(lerp(a[0], c[0], k), lerp(a[1], c[1], k), lerp(a[2], c[2], k));
        float[] fa = from.at(), ta = to.at();
        Vec3 at = new Vec3(lerp(fa[0], ta[0], k), lerp(fa[1], ta[1], k), lerp(fa[2], ta[2], k));
        float[] fb = from.box(), tb = to.box();
        AABB box = new AABB(lerp(fb[0], tb[0], k), lerp(fb[1], tb[1], k), lerp(fb[2], tb[2], k),
            lerp(fb[3], tb[3], k), lerp(fb[4], tb[4], k), lerp(fb[5], tb[5], k)).move(at);
        int h = Math.max(0, names.indexOf("head"));
        Vec3 head = new Vec3(lerp(a[h * 7], c[h * 7], k), lerp(a[h * 7 + 1], c[h * 7 + 1], k), lerp(a[h * 7 + 2], c[h * 7 + 2], k));
        Quaternionf trunkInv = new Quaternionf(rot[0]).conjugate();
        Map<String, Quaternionf> parts = new HashMap<>();
        for (int i = 1; i < names.size(); i++) {
            Quaternionf rel = new Quaternionf(trunkInv).mul(rot[i]);
            parts.put(names.get(i), new Quaternionf(FLIP).mul(rel).mul(new Quaternionf(FLIP).conjugate()));
        }
        float[] rest = b.cur.trunkRest();
        float weight = b.blend > 0 ? Math.max(0f, (b.blend - partial) / BLEND_TICKS) : 1f;
        return new Frame(trunk, rot[0], new Vector3f(rest[0], rest[1], rest[2]), parts, weight, at, head, new Quaternionf(rot[h]), box);
    }

    /**
     * First-person view riding the head bone: position at the head, rotation turned by however far
     * the head has turned since the first drawn pose. Null when the local player is not ragdolled.
     */
    /** Where the drawn body stands now, for a third-person camera to follow; null when not ragdolled. */
    public static Vec3 drawnPosition(Entity e, float partial) {
        Frame f = frame(e, partial);
        return f == null ? null : e.getPosition(partial).lerp(f.at(), f.weight());
    }

    public static Quaternionf headView(Entity e, float partial, Quaternionf currentCamera, Vec3[] position) {
        Body b = BODIES.get(e.getId());
        Frame f = frame(e, partial);
        if (b == null || f == null) return null;
        if (b.headStart == null) { b.headStart = new Quaternionf(f.headRotation()); b.cameraStart = new Quaternionf(currentCamera); }
        Quaternionf turned = new Quaternionf(f.headRotation()).mul(new Quaternionf(b.headStart).conjugate());
        Quaternionf view = turned.mul(b.cameraStart);
        position[0] = f.head();
        return new Quaternionf(currentCamera).slerp(view, f.weight());
    }

    // the playhead runs on wall time at the physics rate. packets land 2 to 4 steps apart and late or
    // early, so the newest step jumps around its true pace: inside a few steps of the target the
    // playhead is left alone, beyond that it is steered slowly; only a big gap resyncs it
    private static void advance(Body b) {
        long now = System.nanoTime();
        double target = b.poses.peekLast().step() - DELAY_STEPS;
        if (Double.isNaN(b.playhead)) { b.playhead = target; b.lastNanos = now; return; }
        double dt = Math.min(0.25, (now - b.lastNanos) / 1.0e9);
        if (dt <= 0) return;
        b.lastNanos = now;
        b.playhead += dt * 60.0;
        double error = target - b.playhead;
        if (Math.abs(error) > 30) b.playhead = target;
        else if (Math.abs(error) > 3) b.playhead += (error - Math.copySign(3, error)) * Math.min(1.0, dt * 0.8);
    }

    private static void tick(Minecraft mc) {
        if (mc.level == null) { if (!BODIES.isEmpty()) clear(); return; }
        if (mc.isPaused()) return;
        // skeletons for everything around, the local player included: in first person it is never
        // drawn, so the render hook alone would never measure it
        if (mc.level.getGameTime() % 20 == 0) {
            var dispatcher = mc.getEntityRenderDispatcher();
            for (Entity e : mc.level.entitiesForRendering())
                if (e instanceof net.minecraft.world.entity.LivingEntity living) KontraRagdollModels.offer(living, dispatcher.getRenderer(e));
        }
        // the local player stands where the drawn body is, one step per tick so vanilla interpolates
        // it; every ragdoll's hitbox is shown from the same moment as its drawn body, not ~100 ms ahead
        for (var en : BODIES.entrySet()) {
            Entity e = mc.level.getEntity(en.getKey());
            if (e == null || en.getValue().blend > 0 || !KontraRagdoll.isRagdolled(e)) continue;
            Frame f = frame(e, 1f);
            if (f == null) continue;
            if (e == mc.player) { e.setDeltaMovement(Vec3.ZERO); e.setPos(f.at()); }
            KontraRagdoll.setBox(e, f.box().move(e.position().scale(-1)));
            if (e != mc.player) e.setPos(e.position());
        }
        BODIES.entrySet().removeIf(en -> {
            Entity e = mc.level.getEntity(en.getKey());
            Body b = en.getValue();
            return e == null || e.isRemoved() || (b.blend > 0 && --b.blend == 0);
        });
    }

    /** Turns each top-level part of {@code model} like its bone, by part name, over its rest pose. */
    public static void applyBones(net.minecraft.client.model.Model<?> model, Object state) {
        if (!(state instanceof KontraRagdollVisualState visual)) return;
        Map<String, Quaternionf> parts = visual.koperlib$ragdollParts();
        if (parts == null || parts.isEmpty()) return;
        float w = visual.koperlib$ragdollWeight();
        for (var en : model.root().children.entrySet()) {
            Quaternionf rel = parts.get(en.getKey());
            if (rel == null) continue;
            var part = en.getValue();
            var rest = part.getInitialPose();
            Quaternionf target = new Quaternionf(rel).mul(new Quaternionf().rotationZYX(rest.zRot(), rest.yRot(), rest.xRot()));
            Vector3f e = new Quaternionf().rotationZYX(part.zRot, part.yRot, part.xRot).slerp(target, w).getEulerAnglesZYX(new Vector3f());
            part.setRotation(e.x, e.y, e.z);
        }
    }

    private static float lerp(float a, float b, float k) { return a + (b - a) * k; }
}

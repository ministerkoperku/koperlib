package com.koper.koper_lib.physics.body;

import com.koper.koper_lib.kender.KenderClientState;
import com.koper.koper_lib.network.KhysTethersPayload;
import com.koper.koper_lib.physics.shape.KhysShapeCache;
import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexConsumer;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayConnectionEvents;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking;
import net.fabricmc.fabric.api.client.rendering.v1.level.LevelRenderContext;
import net.fabricmc.fabric.api.client.rendering.v1.level.LevelRenderEvents;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.rendertype.RenderTypes;
import net.minecraft.client.renderer.texture.OverlayTexture;
import net.minecraft.core.BlockPos;
import net.minecraft.resources.Identifier;
import net.minecraft.util.LightCoordsUtil;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;
import org.joml.Quaternionf;
import org.joml.Vector3d;
import org.joml.Vector3f;

import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

// draws the ropes with lightweight client-side Verlet physics and terrain collision.
// endpoints track each ship's interpolated render pose every frame, interior nodes swing
// smoothly under gravity and drape over solid blocks, and the mesh uses shared parallel-
// transported rings at every joint so bends never show gaps.
public final class KhysTethersClient {
    private KhysTethersClient() {}

    // default 16x16 (or 8x8) vertical rope texture; addons may swap it via setTexture(...)
    public static final Identifier DEFAULT_TEXTURE = Identifier.fromNamespaceAndPath("koper_lib", "textures/misc/rope.png");
    private static volatile Identifier texture = DEFAULT_TEXTURE;
    // a rope is 2 pixels thick by default
    static final float HALF = 1f / 16f;
    private static volatile float halfWidth = HALF;
    // 3 = low-poly triangular cord, 4 = classic square cord
    private static volatile int sides = 4;
    // max segments simulated and drawn per rope (low-poly default)
    private static volatile int maxPieces = 12;
    private static final int[] FACE_SHADE = {0xFFFFFFFF, 0xFFE6E6E6, 0xFFCCCCCC, 0xFFE0E0E0};
    private static final double GRAVITY = 24.0;
    private static final double ROPE_RADIUS = 0.10;
    private static volatile List<KhysTethersPayload.Rope> ropes = List.of();
    private static final Map<String, RopeSim> SIMS = new HashMap<>();

    /** swap the rope texture (any 8x8 or 16x16 vertical tileable PNG works out of the box) */
    public static void setTexture(Identifier id) { texture = id == null ? DEFAULT_TEXTURE : id; }

    /** set half-width of the drawn cord in blocks (default 1/16) */
    public static void setHalfWidth(float half) { halfWidth = Math.max(0.01f, half); }

    /** set cross-section sides: 3 for low-poly triangular prism, 4 for square cord */
    public static void setSides(int count) { sides = Math.max(3, Math.min(4, count)); }

    /** set max low-poly segments rendered per rope */
    public static void setMaxPieces(int max) { maxPieces = Math.max(4, Math.min(24, max)); }

    public static void init() {
        KhysRopeShape.CLIENT_BODIES = KhysTethersClient::collectClientBodies;
        ClientPlayNetworking.registerGlobalReceiver(KhysTethersPayload.TYPE, (payload, context) -> ropes = payload.ropes());
        ClientPlayConnectionEvents.DISCONNECT.register((handler, client) -> {
            ropes = List.of();
            SIMS.clear();
        });
        LevelRenderEvents.COLLECT_SUBMITS.register(KhysTethersClient::collect);
    }

    private static void collectClientBodies(AABB bounds, long nowNanos, List<KhysRopeShape.Surface> out) {
        for (var k : KenderClientState.all()) {
            if (k.offsets.length < 3 || k.localMap.isEmpty()) continue;
            float[] pos = KenderClientState.renderPos(k, nowNanos);
            float[] rot = KenderClientState.renderRot(k, nowNanos);
            if (pos == null || rot == null) continue;
            double radius = Math.sqrt((double) k.obbHalfX * k.obbHalfX
                + (double) k.obbHalfY * k.obbHalfY
                + (double) k.obbHalfZ * k.obbHalfZ) + 1.0;
            if (!KhysRopeShape.sphereIntersectsAabb(pos[0], pos[1], pos[2], radius, bounds)) continue;
            double sx = k.offsets[0] - k.locals[0];
            double sy = k.offsets[1] - k.locals[1];
            double sz = k.offsets[2] - k.locals[2];
            out.add(KhysRopeShape.bodySurface(pos, rot, radius, sx, sy, sz, cell -> {
                BlockState state = k.localMap.get(cell);
                return state == null || state.isAir() ? null : KhysShapeCache.get(state, k.localData.get(cell));
            }));
        }
    }

    public static List<KhysTethersPayload.Rope> ropes() { return ropes; }

    // Fixed-timestep (60 Hz) PBD rope simulation with render interpolation so ropes swing smoothly
    // at any frame rate and stay completely still when resting on terrain.
    private static final double FIXED_DT = 1.0 / 60.0;

    private static final class RopeSim {
        final Vector3d[] pos;
        final Vector3d[] prevPos;
        final Vector3d[] vel;
        final Vector3d[] oldPos;
        final boolean[] grounded;
        double accum;
        long lastNanos;

        RopeSim(Vector3d[] initial, long now) {
            int n = initial.length;
            this.pos = new Vector3d[n];
            this.prevPos = new Vector3d[n];
            this.vel = new Vector3d[n];
            this.oldPos = new Vector3d[n];
            this.grounded = new boolean[n];
            for (int i = 0; i < n; i++) {
                this.pos[i] = new Vector3d(initial[i]);
                this.prevPos[i] = new Vector3d(initial[i]);
                this.vel[i] = new Vector3d();
                this.oldPos[i] = new Vector3d(initial[i]);
            }
            this.lastNanos = now;
        }

        void update(Level level, Vector3d a, Vector3d b, double length, long now) {
            double frameDt = (now - lastNanos) * 1.0e-9;
            lastNanos = now;
            if (frameDt < 0) frameDt = 0;
            if (frameDt > 0.05) frameDt = 0.05;

            int n = pos.length;
            if (pos[0].distanceSquared(a) > 64.0 || pos[n - 1].distanceSquared(b) > 64.0) {
                Vector3d[] fresh = initialNodes(level, a, b, length, n - 1);
                for (int i = 0; i < n; i++) {
                    pos[i].set(fresh[i]);
                    prevPos[i].set(fresh[i]);
                    vel[i].zero();
                }
                accum = 0;
                return;
            }

            accum += frameDt;
            int steps = 0;
            while (accum >= FIXED_DT && steps < 3) {
                accum -= FIXED_DT;
                stepFixed(level, a, b, length, now);
                steps++;
            }
            if (steps == 3 && accum > FIXED_DT) accum = FIXED_DT;
        }

        private void stepFixed(Level level, Vector3d a, Vector3d b, double length, long now) {
            int n = pos.length;
            for (int i = 0; i < n; i++) {
                prevPos[i].set(pos[i]);
                oldPos[i].set(pos[i]);
                grounded[i] = false;
            }
            for (int i = 1; i < n - 1; i++) {
                vel[i].mul(0.92);
                vel[i].y -= GRAVITY * FIXED_DT;
                pos[i].fma(FIXED_DT, vel[i]);
            }
            pos[0].set(a);
            pos[n - 1].set(b);

            double segLen = Math.max(a.distance(b), length) / (n - 1);
            KhysRopeShape.Surface surface = null;
            if (level != null) {
                double minX = Double.POSITIVE_INFINITY, minY = Double.POSITIVE_INFINITY, minZ = Double.POSITIVE_INFINITY;
                double maxX = Double.NEGATIVE_INFINITY, maxY = Double.NEGATIVE_INFINITY, maxZ = Double.NEGATIVE_INFINITY;
                for (int i = 0; i < n; i++) {
                    Vector3d p = pos[i];
                    if (p.x < minX) minX = p.x; if (p.x > maxX) maxX = p.x;
                    if (p.y < minY) minY = p.y; if (p.y > maxY) maxY = p.y;
                    if (p.z < minZ) minZ = p.z; if (p.z > maxZ) maxZ = p.z;
                }
                surface = KhysRopeShape.levelSurface(level,
                    new AABB(minX - 1.5, minY - 1.5, minZ - 1.5, maxX + 1.5, maxY + 1.5, maxZ + 1.5), now, KhysRopeShape.climbed(a, b));
            }
            Vector3d mid = new Vector3d();
            Vector3d midBefore = new Vector3d();

            for (int iter = 0; iter < 6; iter++) {
                // Distance constraints between consecutive nodes.
                for (int i = 0; i + 1 < n; i++) {
                    Vector3d p0 = pos[i], p1 = pos[i + 1];
                    double dx = p1.x - p0.x, dy = p1.y - p0.y, dz = p1.z - p0.z;
                    double d = Math.sqrt(dx * dx + dy * dy + dz * dz);
                    if (d <= segLen || d < 1e-9) continue;
                    double diff = (d - segLen) / d;
                    if (i == 0) {
                        p1.sub(dx * diff, dy * diff, dz * diff);
                    } else if (i + 1 == n - 1) {
                        p0.add(dx * diff, dy * diff, dz * diff);
                    } else {
                        double half = diff * 0.5;
                        p0.add(dx * half, dy * half, dz * half);
                        p1.sub(dx * half, dy * half, dz * half);
                    }
                }
                // Terrain, physics body and mob collision on interior nodes + segment midpoints.
                if (surface != null) {
                    for (int i = 1; i < n - 1; i++) {
                        if (surface.pushOut(pos[i], ROPE_RADIUS)) {
                            grounded[i] = true;
                        }
                    }
                    // Midpoint check only on final two iterations so it prevents corner clipping without fighting nodes.
                    if (iter >= 4) {
                        for (int i = 0; i + 1 < n; i++) {
                            mid.set(pos[i]).add(pos[i + 1]).mul(0.5);
                            midBefore.set(mid);
                            if (surface.pushOut(mid, ROPE_RADIUS)) {
                                double px = mid.x - midBefore.x;
                                double py = mid.y - midBefore.y;
                                double pz = mid.z - midBefore.z;
                                if (i > 0 && i + 1 < n - 1) {
                                    pos[i].add(px * 0.5, py * 0.5, pz * 0.5);
                                    pos[i + 1].add(px * 0.5, py * 0.5, pz * 0.5);
                                    grounded[i] = true;
                                    grounded[i + 1] = true;
                                } else if (i > 0) {
                                    pos[i].add(px, py, pz);
                                    grounded[i] = true;
                                } else if (i + 1 < n - 1) {
                                    pos[i + 1].add(px, py, pz);
                                    grounded[i + 1] = true;
                                }
                            }
                        }
                    }
                }
            }
            pos[0].set(a);
            pos[n - 1].set(b);

            double invDt = 1.0 / FIXED_DT;
            for (int i = 1; i < n - 1; i++) {
                vel[i].set(pos[i]).sub(oldPos[i]).mul(invDt);
                if (grounded[i]) {
                    // Ropes do not bounce off terrain: kill any upward rebound from push-out and damp slide.
                    if (vel[i].y > 0) vel[i].y = 0;
                    vel[i].x *= 0.2;
                    vel[i].z *= 0.2;
                    if (vel[i].lengthSquared() < 0.04) vel[i].zero();
                } else {
                    double sp2 = vel[i].lengthSquared();
                    if (sp2 < 0.0025) {
                        vel[i].zero();
                    } else if (sp2 > 225.0) {
                        vel[i].mul(15.0 / Math.sqrt(sp2));
                    }
                }
            }
            vel[0].zero();
            vel[n - 1].zero();
        }

        Vector3d[] interpolatedRelative(Vector3d a, Vector3d b, double camX, double camY, double camZ) {
            int n = pos.length;
            double alpha = Math.max(0.0, Math.min(1.0, accum / FIXED_DT));
            Vector3d[] rel = new Vector3d[n];
            rel[0] = new Vector3d(a.x - camX, a.y - camY, a.z - camZ);
            rel[n - 1] = new Vector3d(b.x - camX, b.y - camY, b.z - camZ);
            for (int i = 1; i < n - 1; i++) {
                rel[i] = new Vector3d(prevPos[i]).lerp(pos[i], alpha).sub(camX, camY, camZ);
            }
            return rel;
        }
    }

    private static Vector3d[] initialNodes(Level level, Vector3d a, Vector3d b, double length, int pieces) {
        Vector3d[] base = KhysRopeShape.shape(level, a, b, length);
        Vector3d[] out = new Vector3d[pieces + 1];
        double total = KhysRopeShape.length(base);
        out[0] = new Vector3d(a);
        out[pieces] = new Vector3d(b);
        for (int i = 1; i < pieces; i++) {
            out[i] = KhysRopeShape.at(base, total * i / pieces);
        }
        return out;
    }

    private static void collect(LevelRenderContext ctx) {
        var list = ropes;
        Minecraft mc = Minecraft.getInstance();
        if (list.isEmpty() || mc.level == null) {
            SIMS.clear();
            return;
        }
        var cam = mc.gameRenderer.mainCamera().position();
        long now = System.nanoTime();
        Set<String> liveIds = new HashSet<>(list.size());
        Identifier tex = texture;
        float hw = halfWidth;
        int sideCount = sides;

        for (var rope : list) {
            liveIds.add(rope.id());
            Vector3d a = endPoint(rope.body(), rope.lx(), rope.ly(), rope.lz(), now);
            Vector3d b = endPoint(rope.other(), rope.ax(), rope.ay(), rope.az(), now);
            if (a == null || b == null) continue;
            if (a.distanceSquared(cam.x, cam.y, cam.z) > 256 * 256 && b.distanceSquared(cam.x, cam.y, cam.z) > 256 * 256) continue;

            int pieces = Math.max(4, Math.min(maxPieces, (int) Math.ceil(Math.max(a.distance(b), rope.length()) / 1.4)));
            RopeSim sim = SIMS.get(rope.id());
            if (sim == null || sim.pos.length != pieces + 1) {
                sim = new RopeSim(initialNodes(mc.level, a, b, rope.length(), pieces), now);
                SIMS.put(rope.id(), sim);
            }
            if (!mc.isPaused()) {
                sim.update(mc.level, a, b, rope.length(), now);
            } else {
                sim.lastNanos = now;
            }

            int light = LightCoordsUtil.getLightCoords(mc.level, BlockPos.containing(
                (a.x + b.x) / 2, (a.y + b.y) / 2 + 0.5, (a.z + b.z) / 2));
            Vector3d[] rel = sim.interpolatedRelative(a, b, cam.x, cam.y, cam.z);
            ctx.submitNodeCollector().submitCustomGeometry(ctx.poseStack(), RenderTypes.entitySolid(tex),
                (pose, out) -> drawTube(pose, out, rel, hw, sideCount, light));
        }
        SIMS.keySet().retainAll(liveIds);
    }

    private static Vector3d endPoint(long body, float x, float y, float z, long now) {
        return body == 0 ? new Vector3d(x, y, z) : point(body, x, y, z, now);
    }

    private static Vector3d point(long body, float x, float y, float z, long now) {
        var data = KenderClientState.getById(body);
        if (data == null) return null;
        float[] pos = KenderClientState.renderPos(data, now), rot = KenderClientState.renderRot(data, now);
        if (pos == null || rot == null) return null;
        Vector3f local = new Quaternionf(rot[0], rot[1], rot[2], rot[3]).transform(new Vector3f(x, y, z));
        return new Vector3d(pos[0] + local.x, pos[1] + local.y, pos[2] + local.z);
    }

    /** the joints of a rope from a to b this long (KhysRopeShape) */
    static Vector3d[] shape(Vector3d a, Vector3d b, double length) {
        return KhysRopeShape.shape(a, b, length);
    }

    /** every rope's joints as drawn this frame, by rope id */
    public static Map<String, Vector3d[]> shapes() {
        Map<String, Vector3d[]> out = new HashMap<>();
        long now = System.nanoTime();
        for (var rope : ropes) {
            RopeSim sim = SIMS.get(rope.id());
            if (sim != null) {
                Vector3d[] copy = new Vector3d[sim.pos.length];
                for (int i = 0; i < sim.pos.length; i++) copy[i] = new Vector3d(sim.pos[i]);
                out.put(rope.id(), copy);
            } else {
                Vector3d[] points = shapeOf(rope, now);
                if (points != null) out.put(rope.id(), points);
            }
        }
        return out;
    }

    static Vector3d[] shapeOf(KhysTethersPayload.Rope rope, long now) {
        Vector3d a = endPoint(rope.body(), rope.lx(), rope.ly(), rope.lz(), now);
        Vector3d b = endPoint(rope.other(), rope.ax(), rope.ay(), rope.az(), now);
        return a == null || b == null ? null : KhysRopeShape.shape(Minecraft.getInstance().level, a, b, rope.length());
    }

    // Draws a continuous low-poly 3- or 4-sided tube with shared rings at every joint (zero gaps at bends).
    // Uses parallel transport along the chain so the cross-section never twists or pinches.
    private static void drawTube(PoseStack.Pose pose, VertexConsumer out, Vector3d[] pts,
                                 float hw, int sideCount, int light) {
        int n = pts.length;
        if (n < 2) return;

        Vector3f[] tangents = new Vector3f[n];
        for (int i = 0; i < n; i++) {
            Vector3f t = new Vector3f();
            if (i > 0) {
                Vector3f prev = new Vector3f(
                    (float) (pts[i].x - pts[i - 1].x),
                    (float) (pts[i].y - pts[i - 1].y),
                    (float) (pts[i].z - pts[i - 1].z));
                if (prev.lengthSquared() > 1e-8f) t.add(prev.normalize());
            }
            if (i + 1 < n) {
                Vector3f next = new Vector3f(
                    (float) (pts[i + 1].x - pts[i].x),
                    (float) (pts[i + 1].y - pts[i].y),
                    (float) (pts[i + 1].z - pts[i].z));
                if (next.lengthSquared() > 1e-8f) t.add(next.normalize());
            }
            if (t.lengthSquared() < 1e-8f) t.set(0, 1, 0);
            else t.normalize();
            tangents[i] = t;
        }

        // Parallel-transport initial frame (u, v) along the rope to avoid sudden flips.
        Vector3f u = new Vector3f(tangents[0]).cross(0, 1, 0);
        if (u.lengthSquared() < 1e-4f) u.set(1, 0, 0);
        u.normalize();
        Vector3f v = new Vector3f(tangents[0]).cross(u).normalize();

        Vector3f[][] rings = new Vector3f[n][sideCount];
        for (int i = 0; i < n; i++) {
            if (i > 0) {
                // Project previous u onto the plane perpendicular to tangents[i].
                Vector3f ti = tangents[i];
                float dot = u.dot(ti);
                u.fma(-dot, ti);
                if (u.lengthSquared() < 1e-6f) {
                    u.set(ti).cross(0, 1, 0);
                    if (u.lengthSquared() < 1e-4f) u.set(1, 0, 0);
                }
                u.normalize();
                v.set(ti).cross(u).normalize();
            }
            if (sideCount == 3) {
                float r = hw * 1.35f;
                // CW in the (u, v) plane so t x (a1 - a0) points outward and front faces are not back-face culled
                rings[i][0] = new Vector3f(u).mul(r);
                rings[i][1] = new Vector3f(u).mul(-0.5f * r).fma(-0.8660254f * r, v);
                rings[i][2] = new Vector3f(u).mul(-0.5f * r).fma(0.8660254f * r, v);
            } else {
                rings[i][0] = new Vector3f(u).add(v).mul(hw);
                rings[i][1] = new Vector3f(u).sub(v).mul(hw);
                rings[i][2] = new Vector3f(u).negate().sub(v).mul(hw);
                rings[i][3] = new Vector3f(u).negate().add(v).mul(hw);
            }
        }

        Vector3f n0 = new Vector3f(), n1 = new Vector3f();
        // tile V by physical segment length at 1:1 pixel aspect with the cord width so long segments do not stretch
        float tileLen = Math.max(0.0625f, hw * 2f);
        float vAlong = 0f;
        for (int i = 0; i + 1 < n; i++) {
            Vector3d p = pts[i], q = pts[i + 1];
            float segLen = (float) p.distance(q);
            float v0 = vAlong;
            float v1 = vAlong + segLen / tileLen;
            vAlong = v1;
            for (int s = 0; s < sideCount; s++) {
                int sNext = (s + 1) % sideCount;
                Vector3f a0 = rings[i][s], a1 = rings[i][sNext];
                Vector3f b0 = rings[i + 1][s], b1 = rings[i + 1][sNext];
                n0.set(a0).add(a1).normalize();
                n1.set(b0).add(b1).normalize();
                int color = FACE_SHADE[s % FACE_SHADE.length];
                vertex(pose, out, p, a0, n0, color, light, 0, v0);
                vertex(pose, out, q, b0, n1, color, light, 0, v1);
                vertex(pose, out, q, b1, n1, color, light, 1, v1);
                vertex(pose, out, p, a1, n0, color, light, 1, v0);
            }
        }
    }

    private static void vertex(PoseStack.Pose pose, VertexConsumer out, Vector3d at, Vector3f corner, Vector3f n,
                               int color, int light, float u, float v) {
        out.addVertex(pose, (float) at.x + corner.x, (float) at.y + corner.y, (float) at.z + corner.z)
            .setColor(color).setUv(u, v).setOverlay(OverlayTexture.NO_OVERLAY).setLight(light)
            .setNormal(pose, n.x, n.y, n.z);
    }
}

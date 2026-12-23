package com.koper.koper_lib.physics.body;

import com.koper.koper_lib.physics.KoperPhys;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import org.joml.Vector3d;
import org.joml.Vector3dc;

import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

// ropes. a tether ties a point of a body to a point in the world, or to a point of another body, with
// a length. a slack rope does nothing at all; past its length it pulls back like a very stiff spring
// with damping, scaled by the body's mass, so a ten block skiff and a whole airship both stop at the
// end of their rope within a few centimetres and do not bounce. a rope never pushes.
//
// it is a force and not an engine joint on purpose: the engine snaps jointed bodies back onto their
// joints every step, and a rope must be free while it is slack.
//
// a plain tie lives while the game runs. tieSaved also writes the rope into the body's stash, so it
// is saved with the body and tied again when the body comes back from disk (restore checks let the
// owner, an anchor block say, refuse it if the anchor is gone). the pusher comes back by itself once
// the body is loaded. a rope pulled past SNAP_STRETCH snaps: it is untied and the snap listeners hear it.
// tieBodiesSaved does the same for a rope between two bodies: it is kept on the first and finds the
// second by its saved uid. tieWorld strings a rope between two world points: no body, no force, only
// something to draw, climb and ride (KhysRopes), kept in the world's own data
public final class KhysTethers {

    // how stiff a taut rope is: a body bounces on it at this many hertz before the damping eats it.
    // at 2.5 a body hanging in Mechanics Dream gravity (28) stretches its rope about a tenth of a block
    static final double STIFF_HZ = 2.5;
    // damping ratio, just under critical: no bounce, no mush
    static final double DAMPING = 0.8;
    // past this many lengths the rope snaps rather than fling the body across the map
    static final double SNAP_STRETCH = 3.0;

    public static final class Tether {
        final String id;
        final long body;
        final Vector3d local;
        // a world point, or a point of the other body when other != 0
        final long other;
        final Vector3d at;
        volatile double length;
        volatile boolean snapped;
        // last seen mass and attachment-point velocity of each end, for reduced-mass body-to-body pulls
        volatile double bodyMass;
        volatile double otherMass;
        volatile Vector3d bodyPointVel;
        volatile Vector3d otherPointVel;
        boolean saved;
        // the dimension of a rope between two world points (body == 0), else null
        String levelKey;

        Tether(String id, long body, Vector3dc local, long other, Vector3dc at, double length) {
            this.id = id;
            this.body = body;
            this.local = new Vector3d(local);
            this.other = other;
            this.at = new Vector3d(at);
            this.length = length;
        }

        public String id() { return id; }
        public long body() { return body; }
        public Vector3dc local() { return local; }
        public long other() { return other; }
        public Vector3dc at() { return at; }
        public double length() { return length; }
        public boolean snapped() { return snapped; }
        public boolean saved() { return saved; }
        /** a rope between two world points: local() is one end, at() the other */
        public boolean world() { return body == 0; }
        public String levelKey() { return levelKey; }
    }

    /** asked before a saved rope is tied again after a load; false drops it from the body for good */
    @FunctionalInterface public interface RestoreCheck {
        boolean keep(net.minecraft.server.level.ServerLevel level, String id, Vector3dc world);
    }

    static final String STASH = "koperlib:tethers";
    private static final List<RestoreCheck> RESTORE_CHECKS = new java.util.concurrent.CopyOnWriteArrayList<>();
    private static final List<java.util.function.Consumer<Tether>> SNAP_LISTENERS = new java.util.concurrent.CopyOnWriteArrayList<>();
    // what each player was last sent, so the ropes go out only when they change
    private static final Map<java.util.UUID, Integer> SENT = new ConcurrentHashMap<>();
    private static int ticks;

    public static void addRestoreCheck(RestoreCheck check) { RESTORE_CHECKS.add(check); }

    public static void onSnap(java.util.function.Consumer<Tether> listener) { SNAP_LISTENERS.add(listener); }

    private static final Map<String, Tether> TETHERS = new ConcurrentHashMap<>();
    // pusher keys currently on a body, so a body that came back from disk gets its ropes again
    private static final Set<String> ATTACHED = ConcurrentHashMap.newKeySet();
    private static boolean initialized;

    private KhysTethers() {}

    public static synchronized void init() {
        if (initialized) return;
        initialized = true;
        ServerTickEvents.END_SERVER_TICK.register(server -> {
            keepAttached();
            if (++ticks % 20 == 0) restoreSaved();
            if (ticks % 2 == 0) sync(server);
        });
        ServerLifecycleEvents.SERVER_STARTED.register(KhysTethers::loadWorldRopes);
        ServerLifecycleEvents.SERVER_STOPPED.register(server -> {
            TETHERS.clear();
            ATTACHED.clear();
            SENT.clear();
            worldRopes = null;
        });
        com.koper.koper_lib.api.core.KoperNetwork.onLeave("khysics", "tethers", (player, server) -> SENT.remove(player.getUUID()));
    }

    /** ties a body point (body frame) to a world point with this rope length; replaces a tie of the same id */
    public static Tether tie(String id, long body, Vector3dc local, Vector3dc world, double length) {
        return put(new Tether(id, body, local, 0L, world, Math.max(0, length)));
    }

    /** like tie, and the rope is saved with the body: it comes back after a world load */
    public static Tether tieSaved(String id, long body, Vector3dc local, Vector3dc world, double length) {
        Tether tether = tie(id, body, local, world, length);
        tether.saved = true;
        save(tether);
        return tether;
    }

    /** ties a body point to a point of another body (both body frame) */
    public static Tether tieBodies(String id, long body, Vector3dc local, long other, Vector3dc otherLocal, double length) {
        return put(new Tether(id, body, local, other, otherLocal, Math.max(0, length)));
    }

    /** like tieBodies, and saved with the first body; the second is found again by its uid after a load */
    public static Tether tieBodiesSaved(String id, long body, Vector3dc local, long other, Vector3dc otherLocal, double length) {
        Tether tether = tieBodies(id, body, local, other, otherLocal, length);
        tether.saved = true;
        save(tether);
        return tether;
    }

    /** strings a rope between two world points of this level; saved with the world */
    public static Tether tieWorld(String id, net.minecraft.server.level.ServerLevel level, Vector3dc a, Vector3dc b, double length) {
        untie(id);
        Tether tether = new Tether(id, 0L, a, 0L, b, Math.max(0, length));
        tether.levelKey = KoperPhys.levelKey(level);
        tether.saved = true;
        TETHERS.put(id, tether);
        saveWorld(tether);
        return tether;
    }

    private static Tether put(Tether tether) {
        untie(tether.id);
        TETHERS.put(tether.id, tether);
        attach(tether);
        return tether;
    }

    public static void untie(String id) {
        Tether old = TETHERS.remove(id);
        if (old == null) return;
        if (old.world()) { unsaveWorld(old.id); return; }
        detach(old);
        if (old.saved) unsave(old.body, old.id);
    }

    /** a winch: the new length works from the next physics step */
    public static void setLength(String id, double length) {
        Tether tether = TETHERS.get(id);
        if (tether == null) return;
        tether.length = Math.max(0, length);
        if (tether.world()) saveWorld(tether);
        else if (tether.saved) save(tether);
    }

    public static Tether get(String id) { return TETHERS.get(id); }

    public static List<Tether> all() { return List.copyOf(TETHERS.values()); }

    /** the rope's ends in the world right now, from the cached poses: {x1,y1,z1, x2,y2,z2}, or null */
    public static double[] ends(Tether tether) {
        Vector3d a = tether.world() ? new Vector3d(tether.local) : worldPoint(tether.body, tether.local);
        Vector3d b = tether.other == 0 ? new Vector3d(tether.at) : worldPoint(tether.other, tether.at);
        if (a == null || b == null) return null;
        return new double[]{a.x, a.y, a.z, b.x, b.y, b.z};
    }

    private static Vector3d worldPoint(long body, Vector3dc local) {
        float[] p = KoperPhys.getCachedPos(body), r = KoperPhys.getCachedRot(body);
        if (p == null || r == null) return null;
        float[] w = KoperPhys.localToWorld((float) local.x(), (float) local.y(), (float) local.z(), p, r);
        return new Vector3d(w[0], w[1], w[2]);
    }

    private static String key(Tether tether, boolean onOther) {
        return "tether:" + tether.id + (onOther ? ":b" : "");
    }

    private static void attach(Tether tether) {
        if (tether.world()) return;
        attachEnd(tether, false);
        if (tether.other != 0) attachEnd(tether, true);
    }

    private static void attachEnd(Tether tether, boolean onOther) {
        long body = onOther ? tether.other : tether.body;
        KhysBody handle = KhysBody.of(body);
        if (handle == null) return;
        String key = key(tether, onOther);
        handle.pusher(key, (state, push) -> pull(tether, onOther, state, push));
        ATTACHED.add(body + "|" + key);
    }

    private static void detach(Tether tether) {
        if (tether.world()) return;
        detachEnd(tether.body, key(tether, false));
        if (tether.other != 0) detachEnd(tether.other, key(tether, true));
    }

    private static void detachEnd(long body, String key) {
        ATTACHED.remove(body + "|" + key);
        KhysBody handle = KhysBody.of(body);
        if (handle != null) handle.clearPusher(key);
    }

    private static void save(Tether tether) {
        var entry = KoperPhys.all().get(tether.body);
        if (entry == null) return;
        var tag = new net.minecraft.nbt.CompoundTag();
        tag.putDouble("lx", tether.local.x); tag.putDouble("ly", tether.local.y); tag.putDouble("lz", tether.local.z);
        tag.putDouble("ax", tether.at.x); tag.putDouble("ay", tether.at.y); tag.putDouble("az", tether.at.z);
        tag.putDouble("len", tether.length);
        // the far end is a spot in this dimension: a body that leaves it leaves the rope behind
        var home = KoperPhys.levelFor(entry);
        if (tether.other == 0 && home != null) tag.putString("dim", home.dimension().identifier().toString());
        if (tether.other != 0) {
            var otherEntry = KoperPhys.all().get(tether.other);
            if (otherEntry == null) return;
            tag.putString("other_uid", com.koper.koper_lib.physics.KontraRiderMemory.uid(otherEntry));
        }
        var all = entry.stash.getCompoundOrEmpty(STASH);
        all.put(tether.id, tag);
        entry.stash.put(STASH, all);
    }

    private static void unsave(long body, String id) {
        var entry = KoperPhys.all().get(body);
        if (entry == null || !(entry.stash.get(STASH) instanceof net.minecraft.nbt.CompoundTag all)) return;
        all.remove(id);
        if (all.isEmpty()) entry.stash.remove(STASH);
    }

    // a body that came back from disk has a new id: tie the ropes in its stash to it again
    private static void restoreSaved() {
        for (var e : KoperPhys.all().entrySet()) {
            long body = e.getKey();
            var entry = e.getValue();
            if (!(entry.stash.get(STASH) instanceof net.minecraft.nbt.CompoundTag all) || all.isEmpty()) continue;
            for (String id : List.copyOf(all.keySet())) {
                Tether known = TETHERS.get(id);
                if (known != null && known.body == body) continue;
                // the rope was tied to another body since; this copy is stale
                if (known != null && KoperPhys.all().containsKey(known.body)) { all.remove(id); continue; }
                var tag = all.getCompoundOrEmpty(id);
                var local = new Vector3d(tag.getDoubleOr("lx", 0), tag.getDoubleOr("ly", 0), tag.getDoubleOr("lz", 0));
                var at = new Vector3d(tag.getDoubleOr("ax", 0), tag.getDoubleOr("ay", 0), tag.getDoubleOr("az", 0));
                var level = KoperPhys.levelFor(entry);
                String otherUid = tag.getStringOr("other_uid", "");
                if (!otherUid.isEmpty()) {
                    // a rope to another body: tie it once that body is back too
                    long other = bodyByUid(entry.levelKey(), otherUid);
                    if (other == 0 || other == body) continue;
                    Tether tether = tieBodies(id, body, local, other, at, tag.getDoubleOr("len", 1));
                    tether.saved = true;
                    continue;
                }
                String dim = tag.getStringOr("dim", "");
                boolean keep = level != null && (dim.isEmpty() || dim.equals(level.dimension().identifier().toString()));
                for (RestoreCheck check : RESTORE_CHECKS) if (keep && !check.keep(level, id, at)) keep = false;
                if (!keep) { all.remove(id); untie(id); continue; }
                Tether tether = tie(id, body, local, at, tag.getDoubleOr("len", 1));
                tether.saved = true;
            }
            if (all.isEmpty()) entry.stash.remove(STASH);
        }
    }

    private static long bodyByUid(String levelKey, String uid) {
        for (var e : KoperPhys.all().entrySet())
            if (levelKey.equals(e.getValue().levelKey()) && uid.equals(e.getValue().stash.getStringOr("koperlib.uid", "")))
                return e.getKey();
        return 0;
    }

    // ── ropes between world points, kept in the overworld's data folder ──

    private static final class WorldRopes extends net.minecraft.world.level.saveddata.SavedData {
        final net.minecraft.nbt.CompoundTag ropes;
        WorldRopes() { this(new net.minecraft.nbt.CompoundTag()); }
        WorldRopes(net.minecraft.nbt.CompoundTag ropes) { this.ropes = ropes.copy(); }
        net.minecraft.nbt.CompoundTag write() { return ropes.copy(); }
        @SuppressWarnings("DataFlowIssue")
        static final net.minecraft.world.level.saveddata.SavedDataType<WorldRopes> TYPE =
            new net.minecraft.world.level.saveddata.SavedDataType<>(
                net.minecraft.resources.Identifier.fromNamespaceAndPath("koper_lib", "world_ropes"), WorldRopes::new,
                net.minecraft.nbt.CompoundTag.CODEC.xmap(WorldRopes::new, WorldRopes::write), null);
    }

    private static WorldRopes worldRopes;

    private static void loadWorldRopes(net.minecraft.server.MinecraftServer server) {
        worldRopes = server.overworld().getDataStorage().computeIfAbsent(WorldRopes.TYPE);
        for (String id : List.copyOf(worldRopes.ropes.keySet())) {
            var tag = worldRopes.ropes.getCompoundOrEmpty(id);
            String levelKey = KoperPhys.savedLevelKey(server, tag.getStringOr("level", ""));
            net.minecraft.server.level.ServerLevel level = null;
            for (var candidate : server.getAllLevels()) if (KoperPhys.levelKey(candidate).equals(levelKey)) level = candidate;
            var a = new Vector3d(tag.getDoubleOr("lx", 0), tag.getDoubleOr("ly", 0), tag.getDoubleOr("lz", 0));
            var b = new Vector3d(tag.getDoubleOr("ax", 0), tag.getDoubleOr("ay", 0), tag.getDoubleOr("az", 0));
            boolean keep = level != null;
            for (RestoreCheck check : RESTORE_CHECKS)
                if (keep && !(check.keep(level, id, a) && check.keep(level, id, b))) keep = false;
            if (!keep) { worldRopes.ropes.remove(id); worldRopes.setDirty(); continue; }
            Tether tether = new Tether(id, 0L, a, 0L, b, tag.getDoubleOr("len", a.distance(b)));
            tether.levelKey = levelKey;
            tether.saved = true;
            TETHERS.put(id, tether);
        }
    }

    private static void saveWorld(Tether tether) {
        if (worldRopes == null) return;
        var tag = new net.minecraft.nbt.CompoundTag();
        tag.putString("level", tether.levelKey);
        tag.putDouble("lx", tether.local.x); tag.putDouble("ly", tether.local.y); tag.putDouble("lz", tether.local.z);
        tag.putDouble("ax", tether.at.x); tag.putDouble("ay", tether.at.y); tag.putDouble("az", tether.at.z);
        tag.putDouble("len", tether.length);
        worldRopes.ropes.put(tether.id, tag);
        worldRopes.setDirty();
    }

    private static void unsaveWorld(String id) {
        if (worldRopes == null || !worldRopes.ropes.contains(id)) return;
        worldRopes.ropes.remove(id);
        worldRopes.setDirty();
    }

    /** the dimension a rope is in, or null when its body is not loaded */
    public static String levelOf(Tether tether) {
        if (tether.world()) return tether.levelKey;
        var entry = KoperPhys.all().get(tether.body);
        return entry == null ? null : entry.levelKey();
    }

    // the ropes of each player's dimension, sent when they change
    private static void sync(net.minecraft.server.MinecraftServer server) {
        for (var player : server.getPlayerList().getPlayers()) {
            String level = KoperPhys.levelKey(player.level());
            List<com.koper.koper_lib.network.KhysTethersPayload.Rope> ropes = new java.util.ArrayList<>();
            for (Tether t : TETHERS.values()) {
                if (!level.equals(levelOf(t))) continue;
                // the other body is gone or in another dimension: there is no far end to draw
                if (t.other != 0) {
                    var far = KoperPhys.all().get(t.other);
                    if (far == null || !level.equals(far.levelKey())) continue;
                }
                ropes.add(new com.koper.koper_lib.network.KhysTethersPayload.Rope(t.id, t.body,
                    (float) t.local.x, (float) t.local.y, (float) t.local.z, t.other,
                    (float) t.at.x, (float) t.at.y, (float) t.at.z, (float) t.length));
            }
            ropes.sort(java.util.Comparator.comparing(com.koper.koper_lib.network.KhysTethersPayload.Rope::id));
            int hash = level.hashCode() * 31 + ropes.hashCode();
            Integer last = SENT.get(player.getUUID());
            if (last != null && last == hash) continue;
            if (last == null && ropes.isEmpty()) { SENT.put(player.getUUID(), hash); continue; }
            SENT.put(player.getUUID(), hash);
            if (net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking.canSend(player, com.koper.koper_lib.network.KhysTethersPayload.TYPE))
                net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking.send(player, new com.koper.koper_lib.network.KhysTethersPayload(List.copyOf(ropes)));
        }
    }

    // a body unloaded and loaded again lost its pushers with it: put the ropes back on
    private static void keepAttached() {
        if (TETHERS.isEmpty()) return;
        for (Tether tether : List.copyOf(TETHERS.values())) {
            if (!tether.snapped || TETHERS.get(tether.id) != tether) continue;
            untie(tether.id);
            for (var listener : SNAP_LISTENERS) {
                try { listener.accept(tether); }
                catch (RuntimeException e) { com.koper.koper_lib.coremod.KoperCore.LOGGER.error("[Tethers] snap listener failed for {}", tether.id, e); }
            }
        }
        Set<String> live = new HashSet<>();
        for (Tether tether : TETHERS.values()) {
            if (tether.world()) continue;
            for (boolean onOther : tether.other == 0 ? new boolean[]{false} : new boolean[]{false, true}) {
                long body = onOther ? tether.other : tether.body;
                String mark = body + "|" + key(tether, onOther);
                if (!KoperPhys.all().containsKey(body)) { ATTACHED.remove(mark); continue; }
                live.add(mark);
                if (ATTACHED.contains(mark)) continue;
                attachEnd(tether, onOther);
            }
        }
        ATTACHED.retainAll(live);
    }

    static void pull(Tether tether, boolean onOther, KhysBodyState state, KhysPush push) {
        if (tether.snapped) return;
        Vector3d here = state.toWorld(onOther ? tether.at : tether.local);
        Vector3d there;
        if (tether.other == 0) {
            there = new Vector3d(tether.at);
        } else {
            there = worldPoint(onOther ? tether.body : tether.other, onOther ? tether.local : tether.at);
            if (there == null) return;
        }
        Vector3d out = new Vector3d(here).sub(there);
        double dist = out.length();
        double length = tether.length;
        if (dist <= length || dist < 1e-6) return;
        if (dist > Math.max(length, 1) * SNAP_STRETCH + 8) { tether.snapped = true; return; }
        out.div(dist);
        Vector3d arm = new Vector3d(here).sub(state.centerOfMass());
        Vector3d pointVel = new Vector3d(state.omega()).cross(arm).add(state.velocity());
        double ownMass = Math.max(0.01, state.mass());
        double effMass = ownMass;
        double outward;
        if (tether.other == 0) {
            outward = pointVel.dot(out);
        } else {
            double otherMass;
            Vector3d otherVel;
            if (onOther) {
                tether.otherMass = ownMass;
                tether.otherPointVel = new Vector3d(pointVel);
                otherMass = tether.bodyMass;
                otherVel = tether.bodyPointVel;
            } else {
                tether.bodyMass = ownMass;
                tether.bodyPointVel = new Vector3d(pointVel);
                otherMass = tether.otherMass;
                otherVel = tether.otherPointVel;
            }
            if (otherMass > 0) effMass = (ownMass * otherMass) / (ownMass + otherMass);
            outward = otherVel == null ? pointVel.dot(out) : new Vector3d(pointVel).sub(otherVel).dot(out);
        }
        double w = 2 * Math.PI * STIFF_HZ;
        double pull = effMass * w * w * (dist - length) + 2 * DAMPING * effMass * w * outward;
        if (!(pull > 0)) return;
        push.forceAt(out.mul(-pull), here);
    }
}

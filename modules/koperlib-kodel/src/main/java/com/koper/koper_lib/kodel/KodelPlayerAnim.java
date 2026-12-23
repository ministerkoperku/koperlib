package com.koper.koper_lib.kodel;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.mojang.blaze3d.vertex.PoseStack;
import net.minecraft.client.Minecraft;
import net.minecraft.client.model.HumanoidModel;
import net.minecraft.client.model.geom.ModelPart;
import net.minecraft.client.model.geom.PartPose;
import net.minecraft.client.renderer.SubmitNodeCollector;
import net.minecraft.client.renderer.entity.state.AvatarRenderState;
import net.minecraft.client.renderer.rendertype.RenderTypes;
import net.minecraft.client.renderer.texture.OverlayTexture;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.HumanoidArm;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import org.joml.Matrix4f;
import org.joml.Vector3f;

import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Player animations from a .kodel, played on the vanilla player model.
 *
 * <p>The .kodel is a humanoid skeleton with Bedrock's bone names: {@code body}, {@code head},
 * {@code rightArm}, {@code leftArm}, {@code rightLeg}, {@code leftLeg}, and optionally
 * {@code rightItem} / {@code leftItem} under the arms. A clip moves only the bones it keys (and
 * their children); every other part keeps vanilla's walk, look and swing. Nothing replaces the
 * player model, so mods that pose the player themselves keep working on the parts a clip leaves
 * alone.
 *
 * <p>A clip plays because the player holds an item whose json has {@code player_animation}
 * ({@code hold} while held, {@code use} while using it), or because the server or the
 * {@code /kodelanim} client command asked for it. While a clip runs and the animation has an item
 * bone, a held item with a .kodel model is drawn in that bone, its model origin on the bone's pivot,
 * exactly as the Blockbench preview shows it.
 */
public final class KodelPlayerAnim {
    private KodelPlayerAnim() {}

    /** What an item asks the player to do while it is held or used. */
    public record Binding(String model, String hold, String use, Set<String> followLook, boolean firstPerson,
                          String equip, String useStart, String useEnd) {
        public Binding(String model, String hold, String use, Set<String> followLook, boolean firstPerson) {
            this(model, hold, use, followLook, firstPerson, null, null, null);
        }
    }

    private static final Map<String, Binding> ITEMS = new ConcurrentHashMap<>();
    private static volatile java.util.function.Supplier<Map<String, JsonObject>> source;
    private static volatile boolean scanned;

    /** Fullpack hands its item jsons over here; read lazily, again after every reload. */
    public static void source(java.util.function.Supplier<Map<String, JsonObject>> from) {
        source = from;
        scanned = false;
    }

    /** One item's {@code player_animation} object, for packs read without fullpack. */
    public static void bind(String itemId, JsonElement json) {
        Binding b = parse(json);
        if (b != null) ITEMS.put(itemId, b);
    }

    public static Binding binding(String itemId) {
        if (!scanned) scan();
        return itemId == null ? null : ITEMS.get(itemId);
    }

    private static synchronized void scan() {
        if (scanned) return;
        var from = source;
        if (from != null) {
            ITEMS.clear();
            from.get().forEach(KodelPlayerAnim::bind);
        } else {
            // without fullpack the armour book reads the item jsons and binds while it reads
            KodelZbrojaBook.ids();
        }
        scanned = true;
    }

    static Binding parse(JsonElement json) {
        if (json == null || !json.isJsonObject()) return null;
        JsonObject o = json.getAsJsonObject();
        String model = str(o, "model");
        if (model == null) {
            com.koper.koper_lib.coremod.KoperCore.LOGGER.error("[Kodel] player_animation without a model: {}", o);
            return null;
        }
        Set<String> follow = new HashSet<>();
        if (o.has("follow_look") && o.get("follow_look").isJsonArray())
            o.getAsJsonArray("follow_look").forEach(e -> follow.add(e.getAsString()));
        boolean firstPerson = !o.has("first_person") || o.get("first_person").getAsBoolean();
        return new Binding(bare(model), str(o, "hold"), str(o, "use"), Set.copyOf(follow), firstPerson,
            str(o, "equip"), str(o, "use_start"), str(o, "use_end"));
    }

    // "mod:player_gun" names the same .kodel as "player_gun"; kodel books models by bare name
    private static String bare(String name) {
        return name.contains(":") ? name.substring(name.indexOf(':') + 1) : name;
    }

    private static String str(JsonObject o, String key) {
        if (!o.has(key) || o.get(key).isJsonNull()) return null;
        String s = o.get(key).getAsString();
        return s.isBlank() ? null : s;
    }

    /** Reload: models and clips may have changed, bindings are read again. */
    public static void clear() {
        scanned = false;
        DRIVEN.clear();
        TRACKS.clear();
    }

    // ── what plays ─────────────────────────────────────────────────────────

    private record Forced(String model, String clip, int mode, long start) {}

    private static final Map<Integer, Forced> FORCED = new ConcurrentHashMap<>();

    /** Play a clip on an entity by id; a blank model stops whatever was asked for. */
    public static void play(int entityId, String model, String clip, int mode) {
        if (model == null || model.isBlank()) FORCED.remove(entityId);
        else FORCED.put(entityId, new Forced(bare(model), clip, mode, System.nanoTime()));
    }

    public static void forgetAll() {
        FORCED.clear();
        TRACKS.clear();
        LAST.clear();
        PHASES.clear();
        REST.clear();
        LAST_JAVA.clear();
        LAST_DRIVEN.clear();
    }

    // mirror: the item is in the hand on the left, the clip (made for the right) plays mirrored
    private record Want(String model, String clip, int mode, long start, Set<String> follow, boolean firstPerson,
                        boolean mirror) {
        String key() { return model + '|' + clip + '|' + mode + '|' + start + '|' + mirror; }
    }

    private static final class Track {
        Want want;
        long started;          // when this track began: clip time of held clips
        long fadeFrom;         // when its fade in from vanilla began
        long endedAt = -1;     // when its source went away, for the fade out
        float lastT;
        Matrix4f[] from;       // the pose the previous clip left, blended away over BLEND
        boolean[] fromDriven;
    }

    private static final Map<Integer, Track> TRACKS = new ConcurrentHashMap<>();
    private static final float FADE = 0.12f;
    /** Suffix of a clip's first person version: hold_fp plays in first person while hold plays for others. */
    public static final String FP = "_fp";
    /** Suffix of a clip's third person version, the one everybody else sees. */
    public static final String TP = "_tp";
    private static final long HOLD_START = 0L; // held clips share one start per track, set below

    private static Want want(Player player, long now) {
        Want held = held(player, now); // always, so equip and use phases keep time under a played clip
        Forced f = FORCED.get(player.getId());
        if (f != null) {
            KodelAnimation anim = clip(f.model(), f.clip());
            if (anim == null) anim = clip(f.model(), f.clip() + TP);
            if (anim == null) anim = clip(f.model(), f.clip() + FP);
            float t = (now - f.start()) / 1e9f;
            if (anim == null || (f.mode() == KodelPlayerAnims.ONCE && t > anim.length)) FORCED.remove(player.getId());
            else {
                // a played clip (shoot) aims like the held clip of the same animation, or a shot snaps
                // the arms off the look and back
                Binding b = heldBinding(player, f.model());
                return new Want(f.model(), f.clip(), f.mode(), f.start(), b == null ? Set.of() : b.followLook(),
                    b == null || b.firstPerson(), forcedOnLeft(player, f.model()));
            }
        }
        if (held != null) return held;
        // a seat that poses its rider (driver seat: hands forward, legs bent its way)
        if (player.getVehicle() instanceof com.koper.koper_lib.api.core.KoperRiderPose seat) {
            String model = seat.koperRiderModel(), clip = seat.koperRiderClip();
            if (model != null && !model.isEmpty() && clip != null && !clip.isEmpty())
                return new Want(model, clip, -1, HOLD_START, Set.of(), false, false);
        }
        return null;
    }

    // what a held or used item plays: equip once when it comes out, hold while held; use_start once,
    // use while used, use_end once when the use stops, then hold again
    private static final class Phase {
        String key = "";   // what is held and how: mode|model
        int from;          // the mode before, 0 nothing, 1 held, 2 used
        long since;
    }

    private static final Map<Integer, Phase> PHASES = new ConcurrentHashMap<>();

    private static Want held(Player player, long now) {
        Binding b = null;
        InteractionHand hand = null;
        int mode = 0;
        if (player.isUsingItem()) {
            Binding u = binding(id(player.getUseItem()));
            if (u != null && u.use() != null) { b = u; hand = player.getUsedItemHand(); mode = 2; }
        }
        if (b == null) for (InteractionHand h : InteractionHand.values()) {
            Binding u = binding(id(player.getItemInHand(h)));
            if (u != null && u.hold() != null) { b = u; hand = h; mode = 1; break; }
        }
        Phase ph = PHASES.computeIfAbsent(player.getId(), k -> new Phase());
        String key = mode + "|" + (b == null ? "" : b.model());
        if (!key.equals(ph.key)) {
            ph.from = ph.key.isEmpty() ? 0 : ph.key.charAt(0) - '0';
            if (b != null && !ph.key.endsWith("|" + b.model())) ph.from = 0; // another item: it comes out anew
            ph.key = key;
            ph.since = now;
        }
        if (b == null) return null;
        float t = (now - ph.since) / 1e9f;
        String clip;
        if (mode == 2) clip = within(b.model(), b.useStart(), t) ? b.useStart() : b.use();
        else if (ph.from == 2 && within(b.model(), b.useEnd(), t)) clip = b.useEnd();
        else if (ph.from == 0 && within(b.model(), b.equip(), t)) clip = b.equip();
        else clip = b.hold();
        return new Want(b.model(), clip, -1, HOLD_START, b.followLook(), b.firstPerson(), onLeft(player, hand));
    }

    // is t still inside the clip (its longest view version)
    private static boolean within(String model, String clip, float t) {
        if (clip == null) return false;
        KodelBook.Entry entry = KodelBook.get(model);
        if (entry == null) return false;
        float length = 0f;
        for (String name : new String[] {clip, clip + FP, clip + TP}) {
            KodelAnimation a = entry.clip(name);
            if (a != null) length = Math.max(length, a.length);
        }
        return t < length;
    }

    private static Binding heldBinding(Player player, String model) {
        for (InteractionHand hand : InteractionHand.values()) {
            Binding b = binding(id(player.getItemInHand(hand)));
            if (b != null && b.model().equals(model)) return b;
        }
        return null;
    }

    // a played clip (shoot) mirrors like the held clip does when an item of that animation is held
    // only in the hand on the left; with none held it plays as made
    private static boolean forcedOnLeft(Player player, String model) {
        for (InteractionHand hand : InteractionHand.values()) {
            Binding b = binding(id(player.getItemInHand(hand)));
            if (b != null && b.model().equals(model)) return onLeft(player, hand);
        }
        return false;
    }

    private static boolean onLeft(Player player, InteractionHand hand) {
        HumanoidArm arm = hand == InteractionHand.MAIN_HAND ? player.getMainArm() : player.getMainArm().getOpposite();
        return arm == HumanoidArm.LEFT;
    }

    // rightArm <-> leftArm, right_item <-> left_item; bones without a side map to themselves
    static String otherSide(String bone) {
        String lower = bone.toLowerCase(Locale.ROOT);
        if (lower.startsWith("right")) return (Character.isUpperCase(bone.charAt(0)) ? "Left" : "left") + bone.substring(5);
        if (lower.startsWith("left")) return (Character.isUpperCase(bone.charAt(0)) ? "Right" : "right") + bone.substring(4);
        return bone;
    }

    // the clip as if made for the other hand: each side takes the other side's motion, mirrored
    // across the body's middle (java x = 0)
    private static boolean[] mirror(KodelModel model, Matrix4f[] java, boolean[] driven) {
        int n = model.bones.size();
        Matrix4f flip = new Matrix4f().scaling(-1f, 1f, 1f);
        Matrix4f[] src = java.clone();
        boolean[] out = new boolean[n];
        for (int b = 0; b < n; b++) {
            int other = b;
            String name = otherSide(model.bones.get(b).name);
            for (int o = 0; o < n; o++) if (model.bones.get(o).name.equals(name)) { other = o; break; }
            java[b] = new Matrix4f(flip).mul(src[other]).mul(flip);
            out[b] = driven[other];
        }
        return out;
    }

    private static String id(ItemStack stack) {
        return stack == null || stack.isEmpty() ? null : BuiltInRegistries.ITEM.getKey(stack.getItem()).toString();
    }

    private static KodelAnimation clip(String model, String clip) {
        KodelBook.Entry entry = KodelBook.get(model);
        return entry == null ? null : entry.clip(clip);
    }

    // ── the pose ───────────────────────────────────────────────────────────

    /** One frame of a player's animation, already in vanilla model space. */
    public static final class Pose {
        final KodelModel model;
        final String[] names;
        final boolean[] driven;
        final Matrix4f[] java;     // per bone, java model space (pixels, y down)
        final float weight;
        final boolean firstPerson;
        final String clip;         // the held item plays its own clip of this name in step
        final float time;
        final float fov;           // field of view multiplier from the camera bone, 1 without one
        int entityId;
        KodelAnimation anim;       // the clip actually drawn (its _fp / _tp version)
        boolean followsLook;       // the clip's arms turn with the look (follow_look)
        Pose(KodelModel model, boolean[] driven, Matrix4f[] java, float weight, boolean firstPerson, String clip, float time,
             float fov) {
            this.fov = fov;
            this.clip = clip;
            this.time = time;
            this.model = model;
            this.driven = driven;
            this.java = java;
            this.weight = weight;
            this.firstPerson = firstPerson;
            this.names = new String[model.bones.size()];
            for (int i = 0; i < names.length; i++) names[i] = model.bones.get(i).name;
        }

        int bone(String... names) {
            for (int i = 0; i < this.names.length; i++)
                for (String n : names) if (this.names[i].equalsIgnoreCase(n)) return i;
            return -1;
        }
    }

    // bedrock model space <-> java model space with kodel's render-space mirror folded in:
    // java = C * render, C = flip y around 24 px and mirror x back
    private static final Matrix4f C = new Matrix4f().translation(0f, 24f, 0f).scale(-1f, -1f, 1f);
    private static final Matrix4f C_INV = new Matrix4f(C).invert();

    /** The pose of this player this frame, or null when no clip plays. {@code pitch} in radians. */
    public static Pose pose(Player player, float pitch) {
        return pose(player, pitch, 0f, false);
    }

    public static Pose pose(Player player, float pitch, boolean firstPerson) {
        return pose(player, pitch, 0f, firstPerson);
    }

    /**
     * {@code firstPerson}: the clip named {@code <clip>_fp} when the .kodel has one, else the same clip
     * when the binding allows first person; null leaves first person to vanilla.
     */
    public static Pose pose(Player player, float pitch, float yaw, boolean firstPerson) {
        long now = System.nanoTime();
        int id = player.getId();
        Want want = want(player, now);
        Track track = TRACKS.get(id);
        if (want != null) {
            if (track == null || !sameClip(track.want, want) || track.endedAt >= 0) {
                // one clip into the next cuts straight over; only a start from vanilla fades in
                boolean wasPlaying = track != null && track.endedAt < 0;
                Matrix4f[] left = wasPlaying ? LAST_JAVA.get(viewKey(id, firstPerson)) : null;
                boolean[] leftDriven = wasPlaying ? LAST_DRIVEN.get(viewKey(id, firstPerson)) : null;
                track = new Track();
                track.from = left;
                track.fromDriven = leftDriven;
                track.started = now;
                track.fadeFrom = wasPlaying ? now - (long) (FADE * 1e9) : now;
                TRACKS.put(id, track);
            }
            track.want = want;
            track.endedAt = -1;
        } else {
            if (track == null) return null;
            if (track.endedAt < 0) track.endedAt = now;
            if ((now - track.endedAt) / 1e9f >= FADE) {
                TRACKS.remove(id);
                return null;
            }
        }
        Want w = track.want;
        KodelBook.Entry entry = KodelBook.get(w.model());
        // <clip> plays in both views; <clip>_fp only in first person, <clip>_tp only in third. a view
        // with neither its own version nor the plain clip is left to vanilla
        String clipName = w.clip();
        if (entry != null) {
            String own = w.clip() + (firstPerson ? FP : TP);
            if (entry.clip(own) != null) clipName = own;
            else if (entry.clip(w.clip()) == null && (entry.clip(w.clip() + FP) != null || entry.clip(w.clip() + TP) != null))
                return null;
            else if (firstPerson && !w.firstPerson()) return null;
        }
        KodelAnimation anim = entry == null ? null : entry.clip(clipName);
        PLAYING.put(viewKey(id, firstPerson), clipName);
        if (anim == null) {
            if (MISSING.add(w.model() + '|' + w.clip()))
                com.koper.koper_lib.coremod.KoperCore.LOGGER.error(
                    "[Kodel] player animation {} has no clip '{}' (or the .kodel is missing)", w.model(), w.clip());
            return null;
        }

        float t;
        if (track.endedAt >= 0) t = track.lastT;
        else {
            long start = w.start() == HOLD_START ? track.started : w.start();
            t = (now - start) / 1e9f;
            if (w.mode() == KodelPlayerAnims.LOOP && anim.length > 0) t %= anim.length;
            track.lastT = t;
        }
        float weight = track.endedAt >= 0
            ? 1f - (now - track.endedAt) / 1e9f / FADE
            : Math.min(1f, (now - track.fadeFrom) / 1e9f / FADE);
        weight = Math.max(0f, Math.min(1f, weight));

        KodelModel model = entry.model();
        float[] world = KodelBook.pose(w.model(), clipName, t, null);
        if (world == null) return null;
        boolean[] driven = DRIVEN.computeIfAbsent(w.model() + '|' + clipName, k -> driven(model, anim));
        int n = model.bones.size();
        Matrix4f[] java = new Matrix4f[n];
        Matrix4f wm = new Matrix4f();
        for (int b = 0; b < n; b++) {
            wm.set(world, b * KodelSampler.MAT4_FLOATS);
            java[b] = new Matrix4f(C).mul(wm).mul(C_INV);
        }
        // follow_look: those bones, and what hangs on them, turn with the head: up and down about their
        // own pivot, sideways (the head turned against the body) about the neck, so two hands on one
        // gun stay on it
        if ((pitch != 0f || yaw != 0f) && !w.follow().isEmpty()) {
            for (int b = 0; b < n; b++) {
                int root = lookRoot(model, b, w.follow());
                if (root < 0) continue;
                Vector3f p = pivot(model, root, java[root]);
                java[b] = new Matrix4f().rotateY(yaw)
                    .mul(new Matrix4f().translation(p).rotateX(pitch).translate(-p.x, -p.y, -p.z)).mul(java[b]);
            }
        }
        if (w.mirror()) driven = mirror(model, java, driven);
        // one clip into the next: the old pose eases into the new one instead of jumping
        if (track.from != null && track.from.length == n && track.endedAt < 0) {
            float k = (now - track.started) / 1e9f / BLEND;
            if (k >= 1f) {
                track.from = null;
                track.fromDriven = null;
            } else {
                k = k * k * (3f - 2f * k);
                boolean[] both = driven.clone();
                for (int b = 0; b < n; b++) {
                    if (track.fromDriven != null && track.fromDriven[b]) both[b] = true;
                    java[b] = lerp(track.from[b], java[b], k);
                }
                driven = both;
            }
        }
        LAST_JAVA.put(viewKey(id, firstPerson), java);
        LAST_DRIVEN.put(viewKey(id, firstPerson), driven);
        // the camera bone's scale is the field of view: 0.5 sees half as wide, a zoom in
        float fov = 1f;
        for (int b = 0; b < n; b++) if (model.bones.get(b).name.equalsIgnoreCase("camera") && driven[b]) {
            wm.set(world, b * KodelSampler.MAT4_FLOATS);
            float zoom = new Vector3f(wm.m00(), wm.m01(), wm.m02()).length();
            fov = 1f + (zoom - 1f) * weight;
        }
        Pose out = new Pose(model, driven, java, weight, w.firstPerson(), w.clip(), t, fov);
        out.followsLook = !w.follow().isEmpty();
        out.anim = anim;
        out.entityId = id;
        return out;
    }

    private static final float BLEND = 0.1f;
    private static final Map<Long, String> PLAYING = new ConcurrentHashMap<>();

    /** The clip a player's animation last drew in that view, for checks and debugging. */
    public static String playing(int entityId, boolean firstPerson) {
        return PLAYING.get(viewKey(entityId, firstPerson));
    }
    private static final Map<Long, Matrix4f[]> LAST_JAVA = new ConcurrentHashMap<>();
    private static final Map<Long, boolean[]> LAST_DRIVEN = new ConcurrentHashMap<>();

    private static long viewKey(int id, boolean firstPerson) {
        return ((long) id << 1) | (firstPerson ? 1L : 0L);
    }

    // element by element, the part decomposition takes the scale out again; close poses only
    private static Matrix4f lerp(Matrix4f a, Matrix4f b, float k) {
        float[] x = a.get(new float[16]), y = b.get(new float[16]);
        for (int i = 0; i < 16; i++) x[i] += (y[i] - x[i]) * k;
        return new Matrix4f().set(x);
    }

    private static boolean sameClip(Want a, Want b) {
        return a != null && a.key().equals(b.key());
    }

    private static final Set<String> MISSING = ConcurrentHashMap.newKeySet();
    private static final Map<String, boolean[]> DRIVEN = new ConcurrentHashMap<>();

    // a bone moves when its clip keys it or anything above it
    private static boolean[] driven(KodelModel model, KodelAnimation anim) {
        int n = model.bones.size();
        boolean[] keyed = new boolean[n];
        for (KodelAnimation.KodelTrack track : anim.tracks)
            for (int b = 0; b < n; b++)
                if (model.bones.get(b).name.equals(track.bone)
                        && (has(track.rotation) || has(track.position) || has(track.scale))) keyed[b] = true;
        boolean[] out = new boolean[n];
        for (int b = 0; b < n; b++) {
            for (int at = b; at >= 0; at = model.bones.get(at).parent)
                if (keyed[at]) { out[b] = true; break; }
        }
        return out;
    }

    private static boolean has(KodelAnimation.KodelChannel c) {
        return c != null && c.count > 0;
    }

    private static int lookRoot(KodelModel model, int bone, Set<String> follow) {
        for (int at = bone; at >= 0; at = model.bones.get(at).parent)
            if (follow.contains(model.bones.get(at).name)) return at;
        return -1;
    }

    // a bone's pivot where the pose put it, java space
    private static Vector3f pivot(KodelModel model, int bone, Matrix4f java) {
        float[] p = model.bones.get(bone).pivot; // render space
        Vector3f v = new Vector3f(p[0], p[1], p[2]);
        return new Matrix4f(java).mul(C).transformPosition(v);
    }

    // ── onto the vanilla model ─────────────────────────────────────────────

    /** Called at the end of HumanoidModel.setupAnim for players. */
    public static void apply(HumanoidModel<?> m, AvatarRenderState state) {
        var level = Minecraft.getInstance().level;
        if (level == null || !(level.getEntity(state.id) instanceof Player player)) return;
        // state.yRot is the head turned against the body
        Pose pose = pose(player, state.xRot * net.minecraft.util.Mth.DEG_TO_RAD, state.yRot * net.minecraft.util.Mth.DEG_TO_RAD, false);
        if (pose == null) {
            LAST.remove(state.id);
            return;
        }
        LAST.put(state.id, pose);
        applyParts(pose, m);
    }

    /**
     * Poses any humanoid model from a player animation's clip, for a mob that shares a player's
     * animations. {@code t} in seconds, wraps on the clip's length. False when the clip is missing.
     */
    public static boolean applyClip(HumanoidModel<?> m, String modelName, String clip, float t) {
        KodelBook.Entry entry = KodelBook.get(modelName);
        KodelAnimation anim = entry == null ? null : entry.clip(clip);
        if (anim == null) {
            if (MISSING.add(modelName + '|' + clip))
                com.koper.koper_lib.coremod.KoperCore.LOGGER.error(
                    "[Kodel] player animation {} has no clip '{}' (or the .kodel is missing)", modelName, clip);
            return false;
        }
        float at = anim.length > 0 ? t % anim.length : 0f;
        float[] world = KodelBook.pose(modelName, clip, at, null);
        if (world == null) return false;
        KodelModel model = entry.model();
        int n = model.bones.size();
        Matrix4f[] java = new Matrix4f[n];
        Matrix4f wm = new Matrix4f();
        for (int b = 0; b < n; b++) {
            wm.set(world, b * KodelSampler.MAT4_FLOATS);
            java[b] = new Matrix4f(C).mul(wm).mul(C_INV);
        }
        boolean[] driven = DRIVEN.computeIfAbsent(modelName + '|' + clip, k -> driven(model, anim));
        applyParts(new Pose(model, driven, java, 1f, false, clip, at, 1f), m);
        return true;
    }

    static void applyParts(Pose pose, HumanoidModel<?> m) {
        Matrix4f fin = new Matrix4f();
        Vector3f rot = new Vector3f(), scl = new Vector3f();
        for (int b = 0; b < pose.names.length; b++) {
            if (!pose.driven[b]) continue;
            ModelPart part = part(m, pose.names[b]);
            if (part == null) continue;
            PartPose p0 = part.getInitialPose();
            fin.set(pose.java[b]).translate(p0.x(), p0.y(), p0.z()).rotateZYX(p0.zRot(), p0.yRot(), p0.xRot())
                .scale(p0.xScale(), p0.yScale(), p0.zScale());
            fin.getScale(scl);
            new Matrix4f(fin).normalize3x3().getEulerAnglesZYX(rot);
            float w = pose.weight;
            // what vanilla moved the part by this frame (crouching drops arms and head with the
            // body) rides along, so a clip keeps up with a crouch
            float dx = part.x - p0.x(), dy = part.y - p0.y(), dz = part.z - p0.z();
            part.x = lerp(part.x, fin.m30() + dx, w);
            part.y = lerp(part.y, fin.m31() + dy, w);
            part.z = lerp(part.z, fin.m32() + dz, w);
            part.xRot = lerpAngle(part.xRot, rot.x, w);
            part.yRot = lerpAngle(part.yRot, rot.y, w);
            part.zRot = lerpAngle(part.zRot, rot.z, w);
            part.xScale = lerp(part.xScale, scl.x, w);
            part.yScale = lerp(part.yScale, scl.y, w);
            part.zScale = lerp(part.zScale, scl.z, w);
        }
    }

    private static float lerp(float a, float b, float w) {
        return a + (b - a) * w;
    }

    private static float lerpAngle(float a, float b, float w) {
        float d = net.minecraft.util.Mth.wrapDegrees((b - a) * net.minecraft.util.Mth.RAD_TO_DEG) * net.minecraft.util.Mth.DEG_TO_RAD;
        return a + d * w;
    }

    static ModelPart part(HumanoidModel<?> m, String bone) {
        return switch (bone.toLowerCase(Locale.ROOT)) {
            case "head" -> m.head;
            case "body" -> m.body;
            case "rightarm", "right_arm" -> m.rightArm;
            case "leftarm", "left_arm" -> m.leftArm;
            case "rightleg", "right_leg" -> m.rightLeg;
            case "leftleg", "left_leg" -> m.leftLeg;
            default -> null;
        };
    }

    // ── first person ───────────────────────────────────────────────────────

    private static volatile float fov = 1f;
    private static volatile boolean firstPersonDrawn;

    /** True while this frame's first person came from a clip (the off hand pass then draws nothing). */
    public static boolean firstPersonActive() {
        return firstPersonDrawn;
    }

    /** Field of view multiplier the first person clip asks for this frame (its camera bone's scale). */
    public static float fovMultiplier() {
        return fov;
    }

    /**
     * First person from the same skeleton: the camera sits at the eyes, the arms the clip moves and
     * the held .kodel items are drawn as the body holds them. False leaves first person to vanilla.
     */
    public static boolean drawFirstPerson(Player player, HumanoidModel<?> m, net.minecraft.resources.Identifier skin,
                                          float partial, PoseStack ps, SubmitNodeCollector tasks, int light) {
        float pitch = player.getViewXRot(partial) * net.minecraft.util.Mth.DEG_TO_RAD;
        // arms that follow the look stay put in the view at any pitch, exactly the Blockbench first
        // person preview; the clip is posed level and the view is not pitched for them
        Pose pose = pose(player, 0f, 0f, true);
        fov = pose == null ? 1f : pose.fov;
        firstPersonDrawn = pose != null;
        if (pose == null) return false;
        ps.pushPose();
        // view space -> the player's model space: the camera's pitch, down to the feet, then the flip
        // entity rendering uses. the model faces where the camera does: in first person the body
        // turns with the view, the way the Blockbench first person preview looks
        if (pose != null && !pose.followsLook) ps.rotate(com.mojang.math.Axis.XP.rotation(pitch));
        // the standing eye height: the model below is drawn standing (resetPose), a crouch's lower
        // eyes would lift the arms and the item into the view
        ps.translate(0f, -player.getEyeHeight(net.minecraft.world.entity.Pose.STANDING), 0f);
        ps.scale(-1f, -1f, 1f);
        ps.translate(0f, -1.501f, 0f);
        m.root().getAllParts().forEach(ModelPart::resetPose);
        applyParts(pose, m);
        var type = RenderTypes.entityTranslucent(skin);
        for (HumanoidArm arm : HumanoidArm.values()) {
            boolean right = arm == HumanoidArm.RIGHT;
            int bone = pose.bone(right ? "rightArm" : "leftArm", right ? "right_arm" : "left_arm");
            if (bone < 0 || !pose.driven[bone]) continue; // an arm the clip leaves alone hangs out of view
            ps.pushPose();
            m.root().translateAndRotate(ps);
            tasks.submitModelPart(right ? m.rightArm : m.leftArm, ps, type, light, OverlayTexture.NO_OVERLAY, null);
            ps.popPose();
            ItemStack stack = player.getMainArm() == arm ? player.getMainHandItem() : player.getOffhandItem();
            firstPersonItem(pose, player, m, arm, stack, ps, tasks, light);
        }
        ps.popPose();
        return true;
    }

    // ── the held item ──────────────────────────────────────────────────────

    // the pose setupAnim used for each player this frame, so the item layer reads the same one
    private static final Map<Integer, Pose> LAST = new ConcurrentHashMap<>();

    /** The clip a held .kodel item plays along with while it is drawn, null when none. */
    public record HeldClip(String clip, float time) {}

    private static final ThreadLocal<HeldClip> HELD = new ThreadLocal<>();

    public static HeldClip heldClip() {
        return HELD.get();
    }

    /**
     * The item bone's own motion, in its arm's space (pixels): identity unless the clip keys the item
     * bone itself, so the item sits where its display placement puts it and the clip only moves it
     * from there. Null when nothing plays or the skeleton has no item bone.
     */
    static Matrix4f itemMotion(Pose pose, HumanoidModel<?> m, HumanoidArm arm) {
        if (pose == null) return null;
        boolean right = arm == HumanoidArm.RIGHT;
        int item = itemBone(pose, right);
        int armBone = pose.bone(right ? "rightArm" : "leftArm", right ? "right_arm" : "left_arm");
        if (item < 0 || armBone < 0 || !pose.driven[item]) return null;
        PartPose p0 = (right ? m.rightArm : m.leftArm).getInitialPose();
        Matrix4f armRest = new Matrix4f().translation(p0.x(), p0.y(), p0.z()).rotateZYX(p0.zRot(), p0.yRot(), p0.xRot());
        Matrix4f armAnim = new Matrix4f(pose.java[armBone]).mul(armRest);
        return armAnim.invert().mul(pose.java[item]).mul(armRest);
    }

    /**
     * Called in the held item layer right after the vanilla hand transform: adds the item bone's
     * motion and lets a .kodel item play the clip of the same name. {@link #heldDone} undoes the clip.
     */
    public static void heldItem(AvatarRenderState state, HumanoidModel<?> m, HumanoidArm arm, PoseStack ps) {
        Pose pose = LAST.get(state.id);
        if (pose == null) return;
        Matrix4f motion = itemMotion(pose, m, arm);
        if (motion != null) {
            ps.scale(1f / 16f, 1f / 16f, 1f / 16f);
            ps.mulPose(motion);
            ps.scale(16f, 16f, 16f);
        }
        HELD.set(new HeldClip(pose.clip, pose.time));
    }

    public static void heldDone() {
        HELD.remove();
    }

    /**
     * A held .kodel item drawn in the animation's item bone exactly as the Blockbench preview shows
     * it: centred on the bone's pivot, its biggest side item_scale blocks, then moved by the bone.
     * False leaves the item to vanilla (no clip, no item bone, or not a .kodel item).
     */
    public static boolean drawHeld(AvatarRenderState state, HumanoidModel<?> m, HumanoidArm arm, ItemStack stack,
                                   PoseStack ps, SubmitNodeCollector tasks, int light) {
        return drawInBone(LAST.get(state.id), m, arm, stack, ps, tasks, light);
    }

    private static final Map<KodelBook.Entry, float[]> REST = java.util.Collections.synchronizedMap(new java.util.WeakHashMap<>());

    // the bone the item rides: rightItem, or the bone under it that carries the clip's motion
    // (rightItem_motion, written by the exporter with the pivot the Blockbench preview turned about)
    static int itemBone(Pose pose, boolean right) {
        int bone = pose.bone(right ? "rightItem" : "leftItem", right ? "right_item" : "left_item");
        if (bone < 0) return -1;
        for (boolean deeper = true; deeper; ) {
            deeper = false;
            for (int b = 0; b < pose.model.bones.size(); b++)
                if (pose.model.bones.get(b).parent == bone) { bone = b; deeper = true; break; }
        }
        return bone;
    }

    static boolean drawInBone(Pose pose, HumanoidModel<?> m, HumanoidArm arm, ItemStack stack,
                              PoseStack ps, SubmitNodeCollector tasks, int light) {
        if (pose == null || stack.isEmpty()) return false;
        boolean right = arm == HumanoidArm.RIGHT;
        int item = itemBone(pose, right);
        int armBone = pose.bone(right ? "rightArm" : "leftArm", right ? "right_arm" : "left_arm");
        if (item < 0 || armBone < 0) return false;
        int hand = pose.bone(right ? "rightItem" : "leftItem", right ? "right_item" : "left_item");
        KodelZbrojaBook.Zbroja z = KodelZbrojaBook.of(id(stack));
        KodelBook.Entry entry = z == null ? null : KodelBook.get(z.model());
        if (entry == null) return false;
        ModelPart armPart = right ? m.rightArm : m.leftArm;
        PartPose p0 = armPart.getInitialPose();

        // the item bone relative to its arm as animated, put on the arm as it is drawn now
        Matrix4f armAnim = new Matrix4f(pose.java[armBone]).translate(p0.x(), p0.y(), p0.z()).rotateZYX(p0.zRot(), p0.yRot(), p0.xRot());
        Matrix4f rel = armAnim.invert().mul(pose.java[item]);
        Matrix4f armNow = new Matrix4f().translation(armPart.x, armPart.y, armPart.z)
            .rotateZYX(armPart.zRot, armPart.yRot, armPart.xRot).scale(armPart.xScale, armPart.yScale, armPart.zScale);
        float[] pv = pose.model.bones.get(hand).pivot; // render space pixels: the preview sits centred on the hand
        float[] rest = REST.computeIfAbsent(entry, e -> KodelModelRender.bake(e.model(), e.restPose(), new Matrix4f(), null));
        float[] box = cubeBounds(entry.model()); // blocks, the way the Blockbench preview measures it
        float side = Math.max(box[3] - box[0], Math.max(box[4] - box[1], box[5] - box[2]));
        float fit = side <= 1e-4f ? 1f : (z.itemScale() <= 0f ? 0.9f : z.itemScale()) / side;
        Matrix4f place = armNow.mul(rel).mul(C).translate(pv[0], pv[1], pv[2]).scale(16f * fit)
            .translate(-(box[0] + box[3]) / 2f, -(box[1] + box[4]) / 2f, -(box[2] + box[5]) / 2f);

        float[] mesh = rest;
        float[] world = null;
        KodelSampler.ResolvedTracks parts = itemTracks(entry, pose.anim, fit);
        if (parts != null) {
            // the clip moves the item's own parts (a pump, a drum): item.<bone> tracks
            world = new float[entry.model().bones.size() * KodelSampler.MAT4_FLOATS];
            KodelSampler.samplePose(entry.model(), parts, KodelBook.fold(pose.anim, pose.time),
                new float[3], new float[3], new float[3], world);
        } else if (pose.clip != null && entry.clip(pose.clip) != null) {
            world = KodelBook.pose(z.model(), pose.clip, pose.time, null);
        }
        List<Spin> spins = SPINS.get(z.model());
        if (spins != null) {
            if (world == null) world = entry.restPose().clone();
            for (Spin spin : spins) spin(entry.model(), world, spin.bone(), (float) spin.angle().applyAsDouble(pose.entityId));
        }
        if (world != null) mesh = KodelModelRender.bake(entry.model(), world, new Matrix4f(), null);
        final float[] drawn = mesh;
        ps.pushPose();
        m.root().translateAndRotate(ps);
        ps.scale(1f / 16f, 1f / 16f, 1f / 16f);
        ps.mulPose(place);
        // the held item in first person may be faded by its mod (KodelItemRenderer.fadeInFirstPerson)
        float opacity = drawingFirstPersonItem() ? KodelItemRenderer.firstPersonOpacity(z.model()) : 1f;
        int tint = opacity < 0.999f ? (z.tint() & 0xFFFFFF) | (Math.round(opacity * 255f) << 24) : z.tint();
        var type = opacity < 0.999f ? RenderTypes.entityTranslucent(KodelTextures.of(z.model(), z.texture()))
            : RenderTypes.entityCutout(KodelTextures.of(z.model(), z.texture()));
        tasks.submitCustomGeometry(ps, type, (snap, consumer) -> {
            Matrix4f mat = snap.pose();
            Vector3f p = new Vector3f(), nrm = new Vector3f();
            for (int i = 0; i + KodelModelRender.STRIDE <= drawn.length; i += KodelModelRender.STRIDE) {
                mat.transformPosition(drawn[i], drawn[i + 1], drawn[i + 2], p);
                snap.transformNormal(drawn[i + 5], drawn[i + 6], drawn[i + 7], nrm);
                consumer.addVertex(p.x, p.y, p.z, tint, drawn[i + 3], drawn[i + 4], OverlayTexture.NO_OVERLAY, light,
                    nrm.x, nrm.y, nrm.z);
            }
        });
        ps.popPose();
        return true;
    }

    /** Tracks named item.&lt;bone&gt; in a player clip move that bone of the held item's own model. */
    public static final String ITEM_TRACK = "item.";

    private record PartsKey(KodelAnimation anim, KodelBook.Entry item, float fit) {}

    private static final Map<PartsKey, java.util.Optional<KodelSampler.ResolvedTracks>> PARTS =
        java.util.Collections.synchronizedMap(new java.util.WeakHashMap<>());

    // the player clip's item.<bone> tracks resolved against the item model. their positions are in
    // the player model's pixels (the Blockbench preview is the item scaled into the hand), the item
    // model's own pixels are those over the fit scale
    static KodelSampler.ResolvedTracks itemTracks(KodelBook.Entry item, KodelAnimation anim, float fit) {
        if (anim == null) return null;
        return PARTS.computeIfAbsent(new PartsKey(anim, item, fit), key -> {
            KodelModel model = item.model();
            KodelAnimation local = new KodelAnimation();
            for (KodelAnimation.KodelTrack track : anim.tracks) {
                if (!track.bone.startsWith(ITEM_TRACK)) continue;
                String bone = track.bone.substring(ITEM_TRACK.length());
                if (model.boneIndex(bone) < 0) {
                    if (MISSING.add("item|" + bone))
                        com.koper.koper_lib.coremod.KoperCore.LOGGER.error(
                            "[Kodel] player clip {} moves item bone '{}', the held item's model has none", anim.name, bone);
                    continue;
                }
                KodelAnimation.KodelTrack t = new KodelAnimation.KodelTrack();
                t.bone = bone;
                t.rotation = track.rotation;
                t.scale = track.scale;
                t.position = scaled(track.position, fit <= 0f ? 1f : 1f / fit);
                local.tracks.add(t);
            }
            return local.tracks.isEmpty() ? java.util.Optional.empty()
                : java.util.Optional.of(KodelSampler.ResolvedTracks.of(model, local));
        }).orElse(null);
    }

    private static KodelAnimation.KodelChannel scaled(KodelAnimation.KodelChannel c, float k) {
        if (c == null || k == 1f) return c;
        return new KodelAnimation.KodelChannel().set(c.times, times(c.values, k), c.easing, times(c.ctrlA, k), times(c.ctrlB, k));
    }

    private static float[] times(float[] v, float k) {
        if (v == null) return null;
        float[] out = v.clone();
        for (int i = 0; i < out.length; i++) out[i] *= k;
        return out;
    }

    // ── spinning parts ─────────────────────────────────────────────────────

    private record Spin(String bone, java.util.function.IntToDoubleFunction angle) {}

    private static final Map<String, List<Spin>> SPINS = new ConcurrentHashMap<>();

    /**
     * Turns one bone of a held .kodel item (a minigun's barrels) by {@code angle} radians, asked per
     * player entity id every frame, about the bone's own z axis through the middle of its cubes. The
     * mod keeps the speed; this only draws it. Applies while a player animation draws the item.
     */
    public static void spin(String itemModel, String bone, java.util.function.IntToDoubleFunction angle) {
        SPINS.computeIfAbsent(itemModel, k -> new java.util.concurrent.CopyOnWriteArrayList<>()).add(new Spin(bone, angle));
    }

    // world matrices of the bone and everything under it, turned about the bone's cube middle
    private static void spin(KodelModel model, float[] world, String boneName, float angle) {
        if (angle == 0f) return;
        int bone = model.boneIndex(boneName);
        if (bone < 0) {
            if (MISSING.add("spin|" + boneName))
                com.koper.koper_lib.coremod.KoperCore.LOGGER.error("[Kodel] spin: the item model has no bone '{}'", boneName);
            return;
        }
        KodelModel.KodelBone b = model.bones.get(bone);
        float cx = 0f, cy = 0f;
        if (!b.cubes.isEmpty()) {
            float x0 = Float.MAX_VALUE, x1 = -Float.MAX_VALUE, y0 = Float.MAX_VALUE, y1 = -Float.MAX_VALUE;
            for (KodelModel.KodelCube c : b.cubes) {
                x0 = Math.min(x0, c.origin[0]); x1 = Math.max(x1, c.origin[0] + c.size[0]);
                y0 = Math.min(y0, c.origin[1]); y1 = Math.max(y1, c.origin[1] + c.size[1]);
            }
            cx = (x0 + x1) / 2f;
            cy = (y0 + y1) / 2f;
        } else {
            cx = b.pivot[0];
            cy = b.pivot[1];
        }
        Matrix4f wb = new Matrix4f().set(world, bone * KodelSampler.MAT4_FLOATS);
        Matrix4f delta = new Matrix4f(wb).translate(cx, cy, b.pivot[2]).rotateZ(angle).translate(-cx, -cy, -b.pivot[2])
            .mul(new Matrix4f(wb).invert());
        Matrix4f w = new Matrix4f();
        for (int i = 0; i < model.bones.size(); i++) {
            boolean under = false;
            for (int at = i; at >= 0; at = model.bones.get(at).parent) if (at == bone) { under = true; break; }
            if (!under) continue;
            w.set(world, i * KodelSampler.MAT4_FLOATS);
            new Matrix4f(delta).mul(w).get(world, i * KodelSampler.MAT4_FLOATS);
        }
    }

    // every cube's own box, rotations left out: what Hold Item in the Blockbench plugin centres and
    // sizes the preview by, so the game puts the item exactly where the preview was
    static float[] cubeBounds(KodelModel model) {
        float[] b = {Float.MAX_VALUE, Float.MAX_VALUE, Float.MAX_VALUE, -Float.MAX_VALUE, -Float.MAX_VALUE, -Float.MAX_VALUE};
        for (KodelModel.KodelBone bone : model.bones)
            for (KodelModel.KodelCube c : bone.cubes)
                for (int a = 0; a < 3; a++) {
                    b[a] = Math.min(b[a], c.origin[a] / 16f);
                    b[a + 3] = Math.max(b[a + 3], (c.origin[a] + c.size[a]) / 16f);
                }
        return b[0] == Float.MAX_VALUE ? new float[] {-0.5f, 0f, -0.5f, 0.5f, 1f, 0.5f} : b;
    }

    static float[] bounds(float[] mesh) {
        float[] b = {Float.MAX_VALUE, Float.MAX_VALUE, Float.MAX_VALUE, -Float.MAX_VALUE, -Float.MAX_VALUE, -Float.MAX_VALUE};
        for (int i = 0; i + 2 < mesh.length; i += KodelModelRender.STRIDE)
            for (int a = 0; a < 3; a++) {
                b[a] = Math.min(b[a], mesh[i + a]);
                b[a + 3] = Math.max(b[a + 3], mesh[i + a]);
            }
        return b;
    }

    // first person holds the item the way the third person layer does: hand, vanilla's hand offset,
    // the item's thirdperson display placement, then the clip's item motion
    private static void firstPersonItem(Pose pose, Player player, HumanoidModel<?> m, HumanoidArm arm, ItemStack stack,
                                        PoseStack ps, SubmitNodeCollector tasks, int light) {
        if (stack.isEmpty()) return;
        FIRST_PERSON_ITEM.set(Boolean.TRUE);
        try {
            firstPersonItem0(pose, player, m, arm, stack, ps, tasks, light);
        } finally {
            FIRST_PERSON_ITEM.remove();
        }
    }

    // set while the local player's own held item is drawn in first person, so an item renderer can
    // treat that one differently (KodelItemRenderer.fadeInFirstPerson)
    private static final ThreadLocal<Boolean> FIRST_PERSON_ITEM = new ThreadLocal<>();

    public static boolean drawingFirstPersonItem() {
        return FIRST_PERSON_ITEM.get() != null;
    }

    private static void firstPersonItem0(Pose pose, Player player, HumanoidModel<?> m, HumanoidArm arm, ItemStack stack,
                                         PoseStack ps, SubmitNodeCollector tasks, int light) {
        if (drawInBone(pose, m, arm, stack, ps, tasks, light)) return;
        boolean left = arm == HumanoidArm.LEFT;
        ps.pushPose();
        m.root().translateAndRotate(ps);
        (left ? m.leftArm : m.rightArm).translateAndRotate(ps);
        Matrix4f motion = itemMotion(pose, m, arm);
        if (motion != null) {
            ps.scale(1f / 16f, 1f / 16f, 1f / 16f);
            ps.mulPose(motion);
            ps.scale(16f, 16f, 16f);
        }
        ps.rotate(com.mojang.math.Axis.XP.rotationDegrees(-90f));
        ps.rotate(com.mojang.math.Axis.YP.rotationDegrees(180f));
        ps.translate((left ? -1 : 1) / 16f, 2f / 16f, -10f / 16f);
        var state = new net.minecraft.client.renderer.item.ItemStackRenderState();
        Minecraft.getInstance().getItemModelResolver().updateForLiving(state, stack,
            left ? net.minecraft.world.item.ItemDisplayContext.THIRD_PERSON_LEFT_HAND
                 : net.minecraft.world.item.ItemDisplayContext.THIRD_PERSON_RIGHT_HAND, player);
        HELD.set(new HeldClip(pose.clip, pose.time));
        try {
            state.submit(ps, tasks, light, OverlayTexture.NO_OVERLAY, 0);
        } finally {
            HELD.remove();
        }
        ps.popPose();
    }
}

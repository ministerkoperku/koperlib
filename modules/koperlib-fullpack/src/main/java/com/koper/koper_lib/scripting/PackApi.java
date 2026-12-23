package com.koper.koper_lib.scripting;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.koper.koper_lib.KoperLib;
import com.koper.koper_lib.api.KoperApi;
import com.koper.koper_lib.fullpack.config.FullpackConfig;
import com.koper.koper_lib.loader.FullPackLoader;
import com.koper.koper_lib.loader.KoperMeta;
import com.koper.koper_lib.panama.RustBridge;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Pack side of the API versions: K format and apiver checks, the per pack Lua policy, and the
 * sandbox decision for noapiver packs. Everything an operator should know ends up in one chat
 * notice per pack, sent on join and when the pack's VM starts.
 */
public final class PackApi {
    public enum Sandbox { INSIDE, OUTSIDE, REFUSED }

    // pack folder → operator notice. rebuilt on every reload
    private static final Map<String, String> NOTICES = new LinkedHashMap<>();
    // notices already broadcast to online operators since the last reload; joiners still get all
    private static final java.util.Set<String> BROADCAST = new java.util.HashSet<>();
    private static Set<String> engineFeatures;
    private static boolean engineChecked;

    private PackApi() {}

    public static synchronized void clear() {
        NOTICES.clear();
        BROADCAST.clear();
    }

    /** Runs once per pack at registration. Mismatches are loud but never stop the pack. */
    public static void check(String folder, KoperMeta meta) {
        if (meta == null || meta.isLegacy) return;
        checkEngine();
        StringBuilder notice = new StringBuilder();

        int packK = kNumber(meta.packFormat);
        int ourK = kNumber(KoperApi.K_FORMAT);
        if (packK > ourK) {
            KoperLib.LOGGER.error("[Fullpack] {} targets pack format {}, this KoperLib reads {}. It loads, but parts of it may not work.",
                folder, meta.packFormat, KoperApi.K_FORMAT);
            notice.append("§cmade for a newer KoperLib (").append(meta.packFormat).append(") ");
        } else if (packK > 0 && packK < ourK) {
            KoperLib.LOGGER.warn("[Fullpack] {} uses the older pack format {}; `koperlib migrate` converts it to {}.",
                folder, meta.packFormat, KoperApi.K_FORMAT);
        }

        String wanted = meta.api.version();
        if (!wanted.isBlank() && !meta.api.none()) {
            int[] pack = semver(wanted);
            int[] ours = semver(KoperApi.API_VERSION);
            if (pack[0] > ours[0]) {
                KoperLib.LOGGER.error("[Fullpack] {} needs apiver {}, this KoperLib has {}. Stable calls may be missing or mean something else.",
                    folder, wanted, KoperApi.API_VERSION);
                notice.append("§cneeds apiver ").append(wanted).append(" (have ").append(KoperApi.API_VERSION).append(") ");
            } else if (pack[0] < ours[0]) {
                KoperLib.LOGGER.error("[Fullpack] {} was written for apiver {}, this KoperLib has {}. Run `koperlib migrate` on it.",
                    folder, wanted, KoperApi.API_VERSION);
                notice.append("§cwritten for old apiver ").append(wanted).append(" ");
            } else if (pack[1] > ours[1]) {
                KoperLib.LOGGER.warn("[Fullpack] {} uses apiver {}, newer than {}. Functions added after {} are missing.",
                    folder, wanted, KoperApi.API_VERSION, KoperApi.API_VERSION);
            }
        }

        if (!meta.api.experimental().isEmpty() && engineFeatures != null) {
            List<String> unknown = meta.api.experimental().stream().filter(f -> !engineFeatures.contains(f)).toList();
            if (!unknown.isEmpty())
                KoperLib.LOGGER.warn("[Fullpack] {} opts into unknown experimental features {} (known: {})",
                    folder, unknown, engineFeatures);
        }

        if (meta.api.none()) {
            notice.append("§6noapiver: works only on the exact KoperLib it was made for ");
            if (meta.api.wantsOutsideSandbox()) notice.append(trusted()
                ? "§c§lruns Lua outside the sandbox (files, os) "
                : "§cwants Lua outside the sandbox; its scripts are OFF until trustFullpacks is true in config/koperlib/fullpack.json ");
        } else if (meta.api.allExperimental()) {
            notice.append("§eexperimental pack: its API may change in any KoperLib update ");
        } else if (!meta.api.experimental().isEmpty()) {
            notice.append("§euses experimental ").append(String.join(", ", meta.api.experimental())).append(" ");
        }

        if (notice.length() > 0) {
            String line = "§8[KoperLib] §f" + meta.name + " §8(" + folder + ")§r " + notice.toString().trim();
            synchronized (PackApi.class) { NOTICES.put(folder, line); }
            KoperLib.LOGGER.warn("[Fullpack] {}: {}", folder, line.replaceAll("§.", ""));
        }
    }

    public static boolean trusted() {
        return FullpackConfig.get().trustFullpacks;
    }

    public static Sandbox sandboxFor(KoperMeta meta) {
        if (meta == null || !meta.api.wantsOutsideSandbox()) return Sandbox.INSIDE;
        return trusted() ? Sandbox.OUTSIDE : Sandbox.REFUSED;
    }

    /** True when this side actually runs the pack outside the sandbox, which is what clients must trust. */
    public static boolean runsOutsideSandbox(KoperMeta meta) {
        return sandboxFor(meta) == Sandbox.OUTSIDE;
    }

    public static String policyJson(KoperMeta meta, String namespace) {
        JsonObject o = new JsonObject();
        o.addProperty("pack", namespace);
        if (meta == null) return o.toString();
        if (meta.api.none()) o.addProperty("api", "none");
        // packs sharing a namespace share one vm, so it gets what any of them opted into. reading just the
        // first one found made an opt-in work or silently not, by the order of a hash map
        boolean all = meta.api.allExperimental();
        java.util.Set<String> wanted = new java.util.TreeSet<>(meta.api.experimental());
        for (var e : FullPackLoader.getAllPacks().entrySet()) {
            KoperMeta other = e.getValue();
            if (other == null || !other.getEffectiveNamespace(e.getKey()).equals(namespace)) continue;
            all |= other.api.allExperimental();
            wanted.addAll(other.api.experimental());
        }
        if (all) {
            o.addProperty("experimental", true);
        } else {
            JsonArray features = new JsonArray();
            wanted.forEach(features::add);
            o.add("experimental", features);
        }
        return o.toString();
    }

    /** The pack that owns a script namespace: an explicit "namespace" in its meta, or its folder. */
    public static KoperMeta metaFor(String namespace) {
        for (var e : FullPackLoader.getAllPacks().entrySet()) {
            KoperMeta meta = e.getValue();
            if (meta != null && meta.getEffectiveNamespace(e.getKey()).equals(namespace)) return meta;
        }
        return null;
    }

    public static void tellOperators(MinecraftServer server) {
        if (server == null) return;
        List<String> fresh;
        synchronized (PackApi.class) {
            fresh = NOTICES.values().stream().filter(BROADCAST::add).toList();
        }
        for (ServerPlayer p : server.getPlayerList().getPlayers()) tell(p, server, fresh);
    }

    public static void tellIfOperator(ServerPlayer player, MinecraftServer server) {
        List<String> lines;
        synchronized (PackApi.class) { lines = List.copyOf(NOTICES.values()); }
        tell(player, server, lines);
    }

    private static void tell(ServerPlayer player, MinecraftServer server, List<String> lines) {
        if (lines.isEmpty()) return;
        if (!server.isSingleplayer() && !server.getPlayerList().isOp(player.nameAndId())) return;
        for (String line : lines) player.sendSystemMessage(Component.literal(line));
    }

    private static void checkEngine() {
        if (engineChecked) return;
        engineChecked = true;
        String info = RustBridge.isLoaded() ? RustBridge.scriptApiInfo() : null;
        if (info == null) return;
        String[] parts = info.split(" ", 3);
        if (!parts[0].equals(KoperApi.API_VERSION) || !parts[1].equals(KoperApi.K_FORMAT))
            KoperLib.LOGGER.error("[Fullpack] native engine speaks apiver {} / {}, Java speaks {} / {}. The jar and its natives are from different builds.",
                parts[0], parts[1], KoperApi.API_VERSION, KoperApi.K_FORMAT);
        engineFeatures = parts.length > 2 && !parts[2].isBlank() ? Set.of(parts[2].split(",")) : Set.of();
    }

    // "K1" → 1, anything else (legacy, typo) → 0 so it never counts as newer
    static int kNumber(String format) {
        if (format == null || format.length() < 2 || Character.toUpperCase(format.charAt(0)) != 'K') return 0;
        try { return Integer.parseInt(format.substring(1)); } catch (NumberFormatException e) { return 0; }
    }

    static int[] semver(String v) {
        int[] out = new int[3];
        String[] parts = v.trim().split("[.-]");
        for (int i = 0; i < 3 && i < parts.length; i++) {
            try { out[i] = Integer.parseInt(parts[i]); } catch (NumberFormatException e) { break; }
        }
        return out;
    }
}

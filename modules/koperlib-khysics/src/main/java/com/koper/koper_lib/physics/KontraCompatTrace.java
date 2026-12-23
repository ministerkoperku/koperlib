package com.koper.koper_lib.physics;

import com.koper.koper_lib.api.core.KoperCommands;
import net.minecraft.ChatFormatting;
import net.minecraft.commands.Commands;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.fabricmc.loader.api.FabricLoader;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Compat tracer for mods on kontraptions. Anything positional that reaches the world at a grid
 * address (z <= -19M) after Khysics' own redirects had its chance is a leak: a sound nobody hears,
 * an item dropped into the void, a chunk generated in the anchor region, an entity living at the
 * address instead of on the body. Each hit is counted per (what, first non-Minecraft caller), so a
 * run with a mod pack installed tells which mod calls what we do not map yet.
 *
 * Off by default; costs one boolean read per hooked call. `/koperlib trace on|off|dump|clear` or
 * `-Dkoperlib.khysics.trace=true`. Dump goes to `koperlib/khysics-trace.tsv`.
 */
public final class KontraCompatTrace {
    public static volatile boolean on = Boolean.getBoolean("koperlib.khysics.trace");

    private record Hit(long[] count, String sample) {}
    private static final Map<String, Hit> HITS = new ConcurrentHashMap<>();
    private static int tick;

    private KontraCompatTrace() {}

    public static boolean inRegion(double z) {
        return z <= KontraGrid.REGION_MAX_Z;
    }

    public static void hit(String what, double x, double y, double z) {
        String caller = caller();
        String key = what + "\t" + caller;
        Hit h = HITS.computeIfAbsent(key, k -> new Hit(new long[1],
            String.format("%.1f %.1f %.1f", x, y, z)));
        synchronized (h) { h.count[0]++; }
    }

    // first frame that is not Minecraft, the JDK, Mixin glue or this tracer
    private static String caller() {
        return StackWalker.getInstance().walk(s -> s
            .filter(f -> !skip(f.getClassName()))
            .findFirst()
            .map(f -> f.getClassName() + "#" + f.getMethodName() + ":" + f.getLineNumber())
            .orElse("minecraft"));
    }

    private static boolean skip(String c) {
        return c.startsWith("java.") || c.startsWith("jdk.") || c.startsWith("sun.")
            || c.startsWith("net.minecraft.") || c.startsWith("com.mojang.") || c.startsWith("it.unimi.")
            || c.startsWith("org.spongepowered.") || c.startsWith("net.fabricmc.")
            || c.startsWith("com.koper.koper_lib.mixin.") || c.equals(KontraCompatTrace.class.getName());
    }

    /** Entities that live at a grid address instead of on the body. Once a second while tracing. */
    public static void tick(MinecraftServer server) {
        if (!on || ++tick % 20 != 0) return;
        for (ServerLevel level : server.getAllLevels()) {
            for (Entity e : level.getAllEntities()) {
                if (e != null && inRegion(e.getZ())) {
                    String key = "entity-lives-at-address\t" + BuiltInRegistries.ENTITY_TYPE.getKey(e.getType());
                    Hit h = HITS.computeIfAbsent(key, k -> new Hit(new long[1],
                        String.format("%.1f %.1f %.1f", e.getX(), e.getY(), e.getZ())));
                    synchronized (h) { h.count[0]++; }
                }
            }
        }
    }

    public static List<String> lines() {
        List<String> out = new ArrayList<>();
        HITS.forEach((k, h) -> out.add(h.count[0] + "\t" + k + "\t" + h.sample));
        out.sort((a, b) -> Long.compare(Long.parseLong(b.split("\t", 2)[0]), Long.parseLong(a.split("\t", 2)[0])));
        return out;
    }

    public static Path dump() throws IOException {
        Path file = FabricLoader.getInstance().getGameDir().resolve("koperlib").resolve("khysics-trace.tsv");
        Files.createDirectories(file.getParent());
        List<String> rows = new ArrayList<>();
        rows.add("count\twhat\tcaller\tsample_pos");
        rows.addAll(lines());
        Files.write(file, rows);
        return file;
    }

    public static void clear() {
        HITS.clear();
    }

    public static void install() {
        KoperCommands.register("trace", root -> root.then(Commands.literal("trace")
            .requires(src -> src.permissions().hasPermission(net.minecraft.server.permissions.Permissions.COMMANDS_GAMEMASTER))
            .then(Commands.literal("on").executes(c -> { on = true; return say(c.getSource(), "kontra compat trace on"); }))
            .then(Commands.literal("off").executes(c -> { on = false; return say(c.getSource(), "kontra compat trace off"); }))
            .then(Commands.literal("clear").executes(c -> { clear(); return say(c.getSource(), "kontra compat trace cleared"); }))
            .then(Commands.literal("dump").executes(c -> {
                try {
                    Path file = dump();
                    List<String> top = lines();
                    say(c.getSource(), top.size() + " distinct leaks, written to " + file);
                    for (int i = 0; i < Math.min(8, top.size()); i++) say(c.getSource(), top.get(i).replace('\t', ' '));
                } catch (IOException e) {
                    say(c.getSource(), "dump failed: " + e.getMessage());
                }
                return 1;
            }))));
    }

    private static int say(net.minecraft.commands.CommandSourceStack src, String msg) {
        src.sendSystemMessage(Component.literal(msg).withStyle(ChatFormatting.AQUA));
        return 1;
    }
}

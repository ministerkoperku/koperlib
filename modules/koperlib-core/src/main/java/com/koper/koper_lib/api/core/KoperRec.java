package com.koper.koper_lib.api.core;

import com.koper.koper_lib.coremod.KoperCore;
import com.mojang.brigadier.arguments.StringArgumentType;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.ChatFormatting;
import net.minecraft.commands.Commands;
import net.minecraft.network.chat.Component;

import java.io.BufferedWriter;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Locale;
import java.util.function.Supplier;

/**
 * A recorder for bug reports made by playing. `/koperlib rec start [name]`, play the bug,
 * `/koperlib rec note <text>` to say what just happened, `/koperlib rec stop`. Everything goes to
 * `koperlib/rec/<time>-<name>.log` in the game directory, one line per event, flushed at once so a
 * crash keeps what was written.
 *
 * Code that wants to be seen in a recording calls {@link #log}. Off, a probe costs one boolean read
 * and the supplier never runs. Probes on the client only record in singleplayer, where client and
 * server share this class.
 */
public final class KoperRec {
    private static volatile BufferedWriter out;
    private static Path file;
    private static volatile Path reproFrames;
    private static long started;

    private KoperRec() {}

    public static boolean on() { return out != null; }

    /** Folder for the active reproduction's client frames, if the reproduction command started it. */
    public static Path reproFrames() { return on() ? reproFrames : null; }

    /** who = the probe's short name ("glue", "input"), text is only built while recording. */
    public static void log(String who, Supplier<String> text) {
        BufferedWriter writer = out;
        if (writer == null) return;
        String line;
        try { line = text.get(); } catch (Throwable error) { line = "probe threw " + error; }
        write(writer, who, line);
    }

    private static synchronized void write(BufferedWriter writer, String who, String line) {
        if (writer == null || writer != out) return;
        try {
            writer.write(String.format(Locale.ROOT, "%8.3f  %-14s %-10s %s%n", (System.nanoTime() - started) / 1e9,
                Thread.currentThread().getName().replace(" thread", ""), who, line));
            writer.flush();
        } catch (IOException error) {
            out = null;
            try { writer.close(); } catch (IOException closeError) { error.addSuppressed(closeError); }
            KoperCore.LOGGER.error("[KoperRec] recording to {} failed, recording stops", file, error);
        }
    }

    public static synchronized Path start(String name) throws IOException {
        return start(name, false);
    }

    private static synchronized Path start(String name, boolean withFrames) throws IOException {
        stop();
        Path dir = FabricLoader.getInstance().getGameDir().resolve("koperlib").resolve("rec");
        Files.createDirectories(dir);
        file = dir.resolve(LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss-SSS")) + "-"
            + name.replaceAll("[^A-Za-z0-9_-]", "_") + ".log");
        started = System.nanoTime();
        if (withFrames) {
            String stem = file.getFileName().toString().replaceFirst("\\.log$", "");
            reproFrames = Files.createDirectories(dir.resolve(stem));
        }
        out = Files.newBufferedWriter(file, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
        write(out, "rec", "start " + name);
        return file;
    }

    public static synchronized Path stop() {
        BufferedWriter writer = out;
        reproFrames = null;
        if (writer == null) return null;
        write(writer, "rec", "stop");
        out = null;
        try { writer.close(); } catch (IOException error) {
            KoperCore.LOGGER.error("[KoperRec] closing {} failed, its tail may be missing", file, error);
        }
        return file;
    }

    public static void install() {
        ServerLifecycleEvents.SERVER_STOPPED.register(server -> stop());
        KoperCommands.register("rec", root -> root.then(Commands.literal("rec")
            .then(Commands.literal("repro").executes(c -> on()
                ? finish(c.getSource()) : begin(c.getSource(), "repro", true)))
            .then(Commands.literal("start").executes(c -> begin(c.getSource(), "rec", false))
                .then(Commands.argument("name", StringArgumentType.word())
                    .executes(c -> begin(c.getSource(), StringArgumentType.getString(c, "name"), false))))
            .then(Commands.literal("stop").executes(c -> finish(c.getSource())))
            .then(Commands.literal("note").then(Commands.argument("text", StringArgumentType.greedyString()).executes(c -> {
                if (!on()) return say(c.getSource(), "not recording, /koperlib rec start first");
                write(out, "NOTE", StringArgumentType.getString(c, "text"));
                return say(c.getSource(), "noted");
            })))));
    }

    private static int begin(net.minecraft.commands.CommandSourceStack source, String name, boolean withFrames) {
        try {
            Path to = start(name, withFrames);
            var player = source.getPlayer();
            if (player != null) write(out, "rec", "player " + player.getScoreboardName() + " at " + player.position()
                + " in " + player.level().dimension().identifier() + " creative=" + player.isCreative());
            String stop = withFrames ? "/koperlib rec repro" : "/koperlib rec stop";
            return say(source, "Recording gameplay. Run " + stop + " to save. File: " + to);
        } catch (IOException error) {
            KoperCore.LOGGER.error("[KoperRec] could not start a recording", error);
            return say(source, "recording did not start: " + error.getMessage());
        }
    }

    private static int finish(net.minecraft.commands.CommandSourceStack source) {
        Path done = stop();
        return say(source, done == null ? "nothing was recording" : "recording saved: " + done);
    }

    private static int say(net.minecraft.commands.CommandSourceStack source, String message) {
        source.sendSystemMessage(Component.literal(message).withStyle(ChatFormatting.AQUA));
        return 1;
    }
}

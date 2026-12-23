package com.koper.koper_lib.fullpack.download;

import com.koper.koper_lib.KoperLib;
import com.koper.koper_lib.loader.FullPackLoader;
import com.koper.koper_lib.loader.FullpackManifest;
import com.koper.koper_lib.loader.FullpackReloader;
import com.koper.koper_lib.loader.FullpackTombstones;
import com.koper.koper_lib.loader.KoperLibDirectories;
import com.koper.koper_lib.loader.KoperMeta;
import com.koper.koper_lib.network.FullPackSyncPayload.PackEntry;
import com.koper.koper_lib.network.FullpackDownloadPayloads.Chunk;
import com.koper.koper_lib.network.FullpackDownloadPayloads.Offer;
import com.koper.koper_lib.network.FullpackDownloadPayloads.Ready;
import com.koper.koper_lib.network.FullpackDownloadPayloads.Want;
import net.fabricmc.fabric.api.client.networking.v1.ClientConfigurationConnectionEvents;
import net.fabricmc.fabric.api.client.networking.v1.ClientConfigurationNetworking;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayConnectionEvents;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.Minecraft;
import net.fabricmc.fabric.api.networking.v1.PacketSender;
import net.minecraft.network.chat.Component;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

// the client half of FullpackDownloads. a server's packs this client lacks are offered on a screen
// with a warning; taken, they are fetched, checked against the server's hash, loaded without a
// restart and dropped again when the client leaves. nothing the server says about a pack is trusted:
// the downloaded files are hashed, scanned for Java and their sandbox setting read here
public final class FullpackDownloadsClient {
    private FullpackDownloadsClient() {}

    public static final Path CACHE = KoperLibDirectories.ROOT.resolve("server-packs");
    // a pack may unpack a little larger than the server counted (zip slack), never far larger
    private static final long UNZIP_SLACK = 1024L * 1024L;
    private static final int MAX_FILES = 50_000;

    private static PacketSender connection;
    private static final Map<String, PackEntry> FETCHING = new LinkedHashMap<>();
    private static final Map<String, ByteArrayOutputStream> PARTS = new LinkedHashMap<>();
    private static final Map<String, File> READY = new LinkedHashMap<>();
    private static boolean reloadOnJoin;
    // between a server's offer and the world: no play connection yet, and that is not leaving
    private static boolean joining;
    private static FullpackDownloadScreen progress;

    public static void init() {
        ClientConfigurationNetworking.registerGlobalReceiver(Offer.TYPE, (offer, context) -> {
            PacketSender link = context.responseSender();
            context.client().execute(() -> offer(context.client(), link, offer));
        });
        ClientConfigurationNetworking.registerGlobalReceiver(Chunk.TYPE,
            (chunk, context) -> context.client().execute(() -> chunk(context.client(), chunk)));
        ClientPlayConnectionEvents.JOIN.register((handler, sender, client) -> {
            joining = false;
            if (!reloadOnJoin) return;
            reloadOnJoin = false;
            // textures, models and lang of the downloaded packs
            client.reloadResourcePacks();
        });
        ClientConfigurationConnectionEvents.DISCONNECT.register((handler, client) -> client.execute(() -> { joining = false; leave(); }));
        // leaving a world did not always fire Fabric's play disconnect: no connection and not on the
        // way in means the server's packs go
        net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents.END_CLIENT_TICK.register(client -> {
            if (!joining && client.getConnection() == null && !FullPackLoader.sessionPacks().isEmpty()) leave();
        });
    }

    private static void offer(Minecraft client, PacketSender link, Offer offer) {
        connection = link;
        joining = true;
        FETCHING.clear();
        PARTS.clear();
        READY.clear();
        Map<String, PackEntry> local = new LinkedHashMap<>();
        for (PackEntry pack : FullpackManifest.loaded()) local.put(pack.id(), pack);
        List<PackEntry> needed = new ArrayList<>();
        for (PackEntry pack : offer.packs()) {
            PackEntry mine = local.get(pack.id());
            if (mine == null || !pack.sha256().isBlank() && !pack.sha256().equalsIgnoreCase(mine.sha256())) needed.add(pack);
        }
        if (needed.isEmpty()) {
            ClientConfigurationNetworking.send(new Want(List.of()));
            return;
        }
        List<String> refused = new ArrayList<>();
        for (PackEntry pack : needed) {
            String why = refusal(pack, offer.shared().contains(pack.id()), local.containsKey(pack.id()));
            if (why != null) refused.add("§e" + pack.name() + " §7(" + pack.id() + "): " + why + links(pack));
        }
        if (!refused.isEmpty()) {
            link.disconnect(Component.literal("§c[KoperLib] This server needs Fullpacks to install by hand:\n"
                + String.join("\n", refused) + "\n§7Put them in koperlib/fullpacks/."));
            return;
        }
        List<PackEntry> download = new ArrayList<>();
        for (PackEntry pack : needed) {
            // taken before: the same files (same hash) load again without asking
            File cached = cached(pack);
            if (cached != null) READY.put(pack.id(), cached);
            else download.add(pack);
        }
        if (download.isEmpty()) {
            loadAndGo(client, () -> ClientConfigurationNetworking.send(new Want(List.of())));
            return;
        }
        client.gui.setScreen(new FullpackDownloadScreen(download, () -> {
            for (PackEntry pack : download) FETCHING.put(pack.id(), pack);
            progress = FullpackDownloadScreen.progress(download);
            client.gui.setScreen(progress);
            ClientConfigurationNetworking.send(new Want(download.stream().map(PackEntry::id).toList()));
        }, () -> link.disconnect(Component.literal("[KoperLib] Fullpack download declined"))));
    }

    private static String refusal(PackEntry pack, boolean shared, boolean haveOne) {
        // both become folder names here, and the old folder of that name is deleted
        if (!folderName(pack.id()) || !pack.sha256().matches("[0-9a-fA-F]{64}")) return "the server sent a broken name or hash for it";
        if (pack.executableContent()) return "it has Java code";
        if (pack.outsideSandbox()) return "its Lua runs outside the sandbox";
        for (String mod : pack.requiredMods())
            if (!FabricLoader.getInstance().isModLoaded(mod)) return "it needs the mod " + mod;
        if (haveOne && FullPackLoader.isFromMod(pack.id())) return "yours comes with a mod in a different version: update that mod";
        if (!shared) return "the server does not share it";
        return null;
    }

    static boolean folderName(String id) {
        return !id.isBlank() && id.length() <= 128 && !id.startsWith(".")
            && id.chars().noneMatch(c -> c < ' ' || "/\\:*?\"<>|".indexOf(c) >= 0);
    }

    private static String links(PackEntry pack) {
        return pack.links().isEmpty() ? "" : "\n§7  " + String.join("\n§7  ", pack.links());
    }

    private static File cached(PackEntry pack) {
        Path dir = CACHE.resolve(pack.sha256().toLowerCase()).resolve(pack.id());
        if (!Files.isDirectory(dir)) return null;
        return check(pack, dir) == null ? dir.toFile() : null;
    }

    private static void chunk(Minecraft client, Chunk chunk) {
        PackEntry pack = FETCHING.get(chunk.id());
        if (pack == null || connection == null) return;
        ByteArrayOutputStream parts = PARTS.computeIfAbsent(chunk.id(), id -> new ByteArrayOutputStream());
        if (parts.size() + chunk.data().length > pack.bytes() + UNZIP_SLACK + chunk.total() * 1024L) {
            connection.disconnect(Component.literal("[KoperLib] " + pack.id() + " came bigger than the server said"));
            return;
        }
        parts.writeBytes(chunk.data());
        if (progress != null) progress.received(chunk.id(), chunk.index() + 1, chunk.total());
        if (chunk.index() + 1 < chunk.total()) return;
        byte[] zip = PARTS.remove(chunk.id()).toByteArray();
        FETCHING.remove(chunk.id());
        String failed = unpack(pack, zip);
        if (failed != null) {
            connection.disconnect(Component.literal("§c[KoperLib] " + pack.name() + " was not loaded: " + failed));
            return;
        }
        READY.put(pack.id(), CACHE.resolve(pack.sha256().toLowerCase()).resolve(pack.id()).toFile());
        if (FETCHING.isEmpty()) loadAndGo(client, () -> ClientConfigurationNetworking.send(new Ready()));
    }

    // into a fresh folder, then checked, then moved into the cache: a bad download never sits there
    private static String unpack(PackEntry pack, byte[] zip) {
        Path finalDir = CACHE.resolve(pack.sha256().toLowerCase()).resolve(pack.id());
        Path temp = CACHE.resolve(".incoming-" + pack.id() + "-" + System.nanoTime());
        try {
            Files.createDirectories(temp);
            long total = 0;
            int files = 0;
            try (ZipInputStream in = new ZipInputStream(new ByteArrayInputStream(zip))) {
                for (ZipEntry entry; (entry = in.getNextEntry()) != null; ) {
                    if (entry.isDirectory()) continue;
                    if (++files > MAX_FILES) return "too many files";
                    Path target = temp.resolve(entry.getName()).normalize();
                    if (!target.startsWith(temp) || entry.getName().contains("\\")) return "a file path leaves the pack folder";
                    Files.createDirectories(target.getParent());
                    try (OutputStream out = Files.newOutputStream(target)) {
                        byte[] buffer = new byte[64 * 1024];
                        for (int read; (read = in.read(buffer)) > 0; ) {
                            total += read;
                            if (total > pack.bytes() + UNZIP_SLACK) return "it unpacks larger than the server said";
                            out.write(buffer, 0, read);
                        }
                    }
                }
            }
            String why = check(pack, temp);
            if (why != null) return why;
            deleteTree(finalDir);
            Files.createDirectories(finalDir.getParent());
            Files.move(temp, finalDir);
            return null;
        } catch (IOException | RuntimeException failed) {
            KoperLib.LOGGER.error("[Fullpack] could not unpack {}", pack.id(), failed);
            return "the download could not be unpacked (" + failed.getMessage() + ")";
        } finally {
            deleteTree(temp);
        }
    }

    private static String check(PackEntry pack, Path dir) {
        if (!pack.sha256().equalsIgnoreCase(FullpackManifest.sha256(dir))) return "its files do not match the server's hash";
        if (FullpackManifest.executable(dir)) return "it has Java code";
        KoperMeta meta = KoperMeta.load(dir.toFile());
        if (com.koper.koper_lib.scripting.PackApi.runsOutsideSandbox(meta)) return "its Lua runs outside the sandbox";
        return null;
    }

    private static void loadAndGo(Minecraft client, Runnable then) {
        FullPackLoader.setSessionPacks(READY);
        READY.forEach((id, dir) -> {
            KoperMeta meta = KoperMeta.load(dir);
            FullpackTombstones.sessionOnly(meta != null ? meta.getEffectiveNamespace(id) : id);
        });
        try {
            FullpackReloader.prepareCaches(false);
        } catch (Throwable failed) {
            KoperLib.LOGGER.error("[Fullpack] loading the downloaded packs failed", failed);
            if (connection != null) connection.disconnect(Component.literal("§c[KoperLib] The downloaded Fullpacks failed to load: " + failed));
            return;
        }
        KoperLib.LOGGER.info("[Fullpack] loaded {} pack(s) from the server: {}", READY.size(), READY.keySet());
        reloadOnJoin = true;
        progress = null;
        then.run();
    }

    // the server's packs leave with the server: their content is missing again, as with a removed pack
    private static void leave() {
        KoperLib.LOGGER.info("[Fullpack] left the server; {} downloaded pack(s) to unload", FullPackLoader.sessionPacks().size());
        connection = null;
        FETCHING.clear();
        PARTS.clear();
        progress = null;
        if (FullPackLoader.sessionPacks().isEmpty()) return;
        FullPackLoader.setSessionPacks(Map.of());
        try {
            FullpackReloader.prepareCaches(false);
        } catch (Throwable failed) {
            KoperLib.LOGGER.error("[Fullpack] unloading the server's packs failed", failed);
        }
    }

    private static void deleteTree(Path root) {
        if (!Files.exists(root)) return;
        try (var walk = Files.walk(root)) {
            walk.sorted(java.util.Comparator.reverseOrder()).forEach(path -> {
                try { Files.deleteIfExists(path); } catch (IOException ignored) {}
            });
        } catch (IOException ignored) {}
    }
}

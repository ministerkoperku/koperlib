package com.koper.koper_lib.loader;

import com.koper.koper_lib.KoperLib;
import com.koper.koper_lib.fullpack.config.FullpackConfig;
import com.koper.koper_lib.network.FullPackSyncPayload;
import com.koper.koper_lib.network.FullpackDownloadPayloads.Chunk;
import com.koper.koper_lib.network.FullpackDownloadPayloads.Offer;
import com.koper.koper_lib.network.FullpackDownloadPayloads.Ready;
import com.koper.koper_lib.network.FullpackDownloadPayloads.Want;
import net.fabricmc.fabric.api.event.Event;
import net.fabricmc.fabric.api.networking.v1.PayloadTypeRegistry;
import net.fabricmc.fabric.api.networking.v1.ServerConfigurationConnectionEvents;
import net.fabricmc.fabric.api.networking.v1.ServerConfigurationNetworking;
import net.minecraft.network.chat.Component;
import net.minecraft.network.protocol.Packet;
import net.minecraft.resources.Identifier;
import net.minecraft.server.network.ConfigurationTask;
import net.minecraft.server.network.ServerConfigurationPacketListenerImpl;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Consumer;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

// a joining client can fetch the server's Fullpacks instead of being sent away to install them by hand.
// it runs as a configuration task ahead of Fabric's registry sync, so the client has the content
// registered by the time the server's item and block ids are checked. packs with Java, packs whose
// Lua leaves the sandbox and packs that come with a mod are never sent: those stay a manual install
public final class FullpackDownloads {
    private FullpackDownloads() {}

    public static final ConfigurationTask.Type TASK = new ConfigurationTask.Type("koper_lib:fullpack_download");
    private static final ExecutorService ZIPPER = Executors.newSingleThreadExecutor(run -> {
        Thread thread = new Thread(run, "KoperLib fullpack zipper");
        thread.setDaemon(true);
        return thread;
    });
    private static final int CHUNK = com.koper.koper_lib.network.FullpackDownloadPayloads.CHUNK_BYTES;
    // zips by content hash: a pack is zipped once however many players fetch it
    private static final Map<String, byte[]> ZIPS = new ConcurrentHashMap<>();

    private static final java.util.Set<ServerConfigurationPacketListenerImpl> ASKED = java.util.Collections.synchronizedSet(
        java.util.Collections.newSetFromMap(new java.util.WeakHashMap<>()));

    public static void init() {
        PayloadTypeRegistry.clientboundConfiguration().register(Offer.TYPE, Offer.CODEC);
        PayloadTypeRegistry.clientboundConfiguration().register(Chunk.TYPE, Chunk.CODEC);
        PayloadTypeRegistry.serverboundConfiguration().register(Want.TYPE, Want.CODEC);
        PayloadTypeRegistry.serverboundConfiguration().register(Ready.TYPE, Ready.CODEC);

        // Fabric queues its registry sync in the default phase of this event; ours goes in first
        Identifier early = Identifier.fromNamespaceAndPath("koper_lib", "fullpack_download");
        ServerConfigurationConnectionEvents.BEFORE_CONFIGURE.addPhaseOrdering(early, Event.DEFAULT_PHASE);
        ServerConfigurationConnectionEvents.BEFORE_CONFIGURE.register(early, (handler, server) -> {
            // an old or vanilla client: the join check in play tells it what is missing, as before
            if (!ServerConfigurationNetworking.canSend(handler, Offer.TYPE)) return;
            handler.addTask(new OfferTask(handler));
        });
        ServerConfigurationNetworking.registerGlobalReceiver(Want.TYPE, (want, context) -> {
            if (want.ids().isEmpty()) { context.packetListener().completeTask(TASK); return; }
            // one request a join: asking again and again made the server send its packs forever
            if (!ASKED.add(context.packetListener())) {
                context.packetListener().disconnect(Component.literal("[KoperLib] Fullpacks were already requested"));
                return;
            }
            send(context.packetListener(), List.copyOf(new java.util.LinkedHashSet<>(want.ids())));
        });
        ServerConfigurationNetworking.registerGlobalReceiver(Ready.TYPE,
            (ready, context) -> context.packetListener().completeTask(TASK));
    }

    private record OfferTask(ServerConfigurationPacketListenerImpl handler) implements ConfigurationTask {
        @Override
        public void start(Consumer<Packet<?>> sender) {
            List<FullPackSyncPayload.PackEntry> packs = FullpackManifest.loaded();
            sender.accept(ServerConfigurationNetworking.createClientboundPacket(new Offer(packs, shared(packs))));
        }

        @Override public Type type() { return TASK; }
    }

    static List<String> shared(List<FullPackSyncPayload.PackEntry> packs) {
        FullpackConfig config = FullpackConfig.get();
        List<String> out = new ArrayList<>();
        if (!config.serveFullpacks) return out;
        long cap = Math.max(1, config.maxServedPackMb) * 1024L * 1024L;
        for (var pack : packs) {
            if (pack.executableContent() || pack.outsideSandbox() || pack.bytes() > cap) continue;
            // a mod's own pack goes with that mod's Java: the client needs the same mod, not the files
            if (FullPackLoader.isFromMod(pack.id())) continue;
            out.add(pack.id());
        }
        return out;
    }

    private static void send(ServerConfigurationPacketListenerImpl handler, List<String> ids) {
        List<FullPackSyncPayload.PackEntry> packs = FullpackManifest.loaded();
        List<String> shared = shared(packs);
        for (String id : ids) {
            if (!shared.contains(id)) {
                handler.disconnect(Component.literal("[KoperLib] This server does not share the Fullpack " + id));
                return;
            }
        }
        ZIPPER.execute(() -> {
            for (String id : ids) {
                var pack = packs.stream().filter(p -> p.id().equals(id)).findFirst().orElseThrow();
                byte[] zip;
                try {
                    zip = ZIPS.computeIfAbsent(pack.sha256(), sha -> zip(root(id)));
                } catch (RuntimeException failed) {
                    KoperLib.LOGGER.error("[Fullpack] could not pack {} for a download", id, failed);
                    handler.disconnect(Component.literal("[KoperLib] The server could not pack " + id));
                    return;
                }
                int total = Math.max(1, (zip.length + CHUNK - 1) / CHUNK);
                for (int i = 0; i < total; i++) {
                    if (!handler.isAcceptingMessages()) return;
                    int from = i * CHUNK, to = Math.min(zip.length, from + CHUNK);
                    ServerConfigurationNetworking.send(handler, new Chunk(id, i, total, java.util.Arrays.copyOfRange(zip, from, to)));
                }
                KoperLib.LOGGER.info("[Fullpack] sent {} ({} kB) to a joining player", id, zip.length / 1024);
            }
        });
    }

    private static Path root(String id) {
        KoperMeta meta = FullPackLoader.getMeta(id);
        return meta != null && meta.sourcePath != null ? meta.sourcePath : KoperLibDirectories.FULLPACKS.resolve(id);
    }

    private static byte[] zip(Path root) {
        try (var bytes = new ByteArrayOutputStream(); var zip = new ZipOutputStream(bytes)) {
            List<Path> files;
            try (var walk = Files.walk(root)) {
                files = walk.filter(Files::isRegularFile).sorted().toList();
            }
            for (Path file : files) {
                zip.putNextEntry(new ZipEntry(root.relativize(file).toString().replace('\\', '/')));
                Files.copy(file, zip);
                zip.closeEntry();
            }
            zip.finish();
            return bytes.toByteArray();
        } catch (IOException failed) {
            throw new java.io.UncheckedIOException(failed);
        }
    }

    // the zip cache is by hash: a pack edited and reloaded gets a new hash and a new zip
    public static void forgetZips() {
        ZIPS.clear();
    }

}

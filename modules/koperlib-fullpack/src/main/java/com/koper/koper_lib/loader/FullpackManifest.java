package com.koper.koper_lib.loader;

import com.koper.koper_lib.KoperLib;
import com.koper.koper_lib.network.FullPackSyncPayload;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;

// deterministic manifests of the loaded packs: what the server offers and what a client compares
// (and checks a download against, FullpackDownloads)
public final class FullpackManifest {
    private FullpackManifest() {}

    public static List<FullPackSyncPayload.PackEntry> loaded() {
        List<FullPackSyncPayload.PackEntry> entries = new ArrayList<>();
        FullPackLoader.getAllPacks().forEach((folder, meta) -> {
            if (!FullPackLoader.isEnabled(folder)) return;
            Path root = meta != null ? meta.sourcePath : KoperLibDirectories.FULLPACKS.resolve(folder);
            Scan scan = scan(root);
            Fingerprint fingerprint = scan.fingerprint();
            entries.add(new FullPackSyncPayload.PackEntry(
                safe(folder, 128), safe(meta == null ? folder : meta.name, 256),
                safe(meta == null ? "" : meta.version, 64), fingerprint.sha256(), fingerprint.bytes(),
                meta == null ? List.of() : safeList(meta.requiresMods, 128, 128),
                meta == null ? List.of() : safeList(meta.requiresPacks, 128, 128),
                meta == null ? List.of() : safeHttps(meta.downloadLinks),
                scan.executable(),
                com.koper.koper_lib.scripting.PackApi.runsOutsideSandbox(meta)));
        });
        entries.sort(Comparator.comparing(FullPackSyncPayload.PackEntry::id));
        return List.copyOf(entries);
    }

    // a downloaded pack's own hash and whether it carries Java, read the same way the server read them
    public static String sha256(Path root) {
        return scan(root).fingerprint().sha256();
    }

    public static boolean executable(Path root) {
        return scan(root).executable();
    }

    // every player join asked for the manifest, and every ask read and hashed every pack file on the
    // server thread (5 MB for mechanics dream alone). the hash is kept now and redone only when a cheap
    // walk (names, sizes, mtimes: no file contents) says something changed
    private record Scan(String stamp, Fingerprint fingerprint, boolean executable) {}
    private static final java.util.Map<Path, Scan> SCANS = new java.util.concurrent.ConcurrentHashMap<>();

    /** {@code sortKey} is the platform relative path (the old sort order, so hashes don't change). */
    private record FileEntry(Path path, String sortKey, String relative, long size, long modified) {}

    private static Scan scan(Path root) {
        if (root == null || !Files.isDirectory(root)) return new Scan("", new Fingerprint("", 0L), false);
        List<FileEntry> files = new ArrayList<>();
        String stamp;
        boolean executable;
        try {
            // one walk that hands us the attributes too. the old one sorted with a comparator that ran
            // relativize().toString() on every single compare, on the server thread, every join
            Files.walkFileTree(root, new java.nio.file.SimpleFileVisitor<>() {
                @Override
                public java.nio.file.FileVisitResult visitFile(Path file, java.nio.file.attribute.BasicFileAttributes attrs) throws java.io.IOException {
                    // Files.isRegularFile followed links, so a linked file still counts
                    if (attrs.isSymbolicLink() && Files.isRegularFile(file))
                        attrs = Files.readAttributes(file, java.nio.file.attribute.BasicFileAttributes.class);
                    if (attrs.isRegularFile()) {
                        String key = root.relativize(file).toString();
                        files.add(new FileEntry(file, key, key.replace('\\', '/'), attrs.size(), attrs.lastModifiedTime().toMillis()));
                    }
                    return java.nio.file.FileVisitResult.CONTINUE;
                }
            });
            // a gui's <name>.regions.json is baked from its <name>.layout.json on every client reload
            // (KuiBaker), so the same pack hashed differently on a client that had reloaded and the
            // server sent it away as a "different" pack. the layout it comes from is hashed
            java.util.Set<String> names = new java.util.HashSet<>();
            for (FileEntry file : files) names.add(file.relative());
            files.removeIf(file -> file.relative().endsWith(".regions.json")
                && names.contains(file.relative().substring(0, file.relative().length() - ".regions.json".length()) + ".layout.json"));
            files.sort(Comparator.comparing(FileEntry::sortKey));
            StringBuilder key = new StringBuilder(files.size() * 24);
            boolean exec = false;
            for (FileEntry file : files) {
                String relative = file.relative();
                key.append(relative).append('\0').append(file.size()).append('\0')
                    .append(file.modified()).append('\n');
                String lower = relative.toLowerCase();
                exec |= lower.endsWith(".java") || lower.endsWith(".class") || lower.endsWith(".jar")
                    || lower.startsWith("java/") || lower.contains("/java/");
            }
            stamp = key.toString();
            executable = exec;
        } catch (Throwable error) {
            KoperLib.LOGGER.warn("[Fullpack manifest] cannot list {}: {}", root, error.toString());
            // unknown contents count as executable, as before
            return new Scan("", new Fingerprint("", 0L), true);
        }
        Scan cached = SCANS.get(root);
        if (cached != null && cached.stamp().equals(stamp)) return cached;
        Scan fresh = new Scan(stamp, fingerprint(root, files), executable);
        SCANS.put(root, fresh);
        return fresh;
    }

    private static Fingerprint fingerprint(Path root, List<FileEntry> files) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            long bytes = 0L;
            byte[] buffer = new byte[64 * 1024];
            for (FileEntry file : files) {
                digest.update(file.relative().getBytes(StandardCharsets.UTF_8));
                digest.update((byte) 0);
                try (InputStream in = Files.newInputStream(file.path())) {
                    for (int read; (read = in.read(buffer)) >= 0;) {
                        if (read == 0) continue;
                        digest.update(buffer, 0, read);
                        bytes += read;
                    }
                }
            }
            return new Fingerprint(HexFormat.of().formatHex(digest.digest()), bytes);
        } catch (Throwable error) {
            KoperLib.LOGGER.warn("[Fullpack manifest] cannot hash {}: {}", root, error.toString());
            return new Fingerprint("", 0L);
        }
    }

    private static List<String> safeHttps(List<String> values) {
        if (values == null) return List.of();
        return values.stream().map(value -> safe(value, 512))
            .filter(value -> value.startsWith("https://"))
            .distinct().limit(8).toList();
    }

    private static List<String> safeList(List<String> values, int maxItems, int maxChars) {
        if (values == null) return List.of();
        return values.stream().map(value -> safe(value, maxChars)).filter(value -> !value.isBlank())
            .distinct().limit(maxItems).toList();
    }

    public static String safe(String value, int maxChars) {
        if (value == null) return "";
        String clean = value.replaceAll("[\\p{Cntrl}§]", "").trim();
        return clean.length() <= maxChars ? clean : clean.substring(0, maxChars);
    }

    private record Fingerprint(String sha256, long bytes) {}
}

package com.koper.koper_lib.loader;

import net.fabricmc.loader.api.FabricLoader;
import java.io.File;
import java.nio.file.Path;

public class KoperLibDirectories {
    public static final Path ROOT = FabricLoader.getInstance().getGameDir().resolve("koperlib");
    public static final Path JSONS = ROOT.resolve("jsons");
    public static final Path FULLPACKS = ROOT.resolve("fullpacks");

    public static void init() {
        createDir(ROOT.toFile());
        createDir(JSONS.toFile());
        createDir(FULLPACKS.toFile());
    }

    // a file under dir, or null when the typed name would land anywhere else
    public static Path inside(Path dir, String name) {
        try {
            Path base = dir.toAbsolutePath().normalize();
            Path file = base.resolve(name).normalize();
            return file.startsWith(base) && !file.equals(base) ? file : null;
        } catch (java.nio.file.InvalidPathException bad) {
            return null;
        }
    }

    private static void createDir(File file) {
        if (!file.exists()) {
            file.mkdirs();
        }
    }
}

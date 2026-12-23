package com.koper.koper_lib.state;

import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtIo;

import java.io.IOException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;

/** Compressed NBT written next to the target and moved over it, so a crash mid-save leaves the old file whole. */
public final class KoperSafeNbt {
    private KoperSafeNbt() {}

    public static void writeCompressed(CompoundTag tag, Path target) throws IOException {
        Files.createDirectories(target.getParent());
        Path tmp = target.resolveSibling(target.getFileName() + ".tmp");
        NbtIo.writeCompressed(tag, tmp);
        try {
            Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException e) {
            // some filesystems just say no. still better than writing over the only copy
            Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
        }
    }
}

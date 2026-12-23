package com.koper.koper_lib.kodel;

import com.koper.koper_lib.api.core.KenderModelScene;
import net.minecraft.core.BlockPos;

import java.util.HashMap;
import java.util.Map;
import java.util.Objects;

/** Triggered clips belong to an exact assembly lifetime and local cell. */
final class KodelSceneClocks {
    private record Clip(String name, double started) {}
    private final Map<KenderModelScene.Owner, Map<BlockPos, Clip>> owners = new HashMap<>();

    synchronized double time(KenderModelScene.Owner owner, BlockPos local, String clip,
                             String defaultClip, double now) {
        if (Objects.equals(clip, defaultClip)) {
            var cells = owners.get(owner);
            if (cells != null) {
                cells.remove(local);
                if (cells.isEmpty()) owners.remove(owner);
            }
            return now;
        }
        var cells = owners.computeIfAbsent(owner, ignored -> new HashMap<>());
        Clip previous = cells.get(local);
        if (previous == null || !Objects.equals(previous.name(), clip)) {
            previous = new Clip(clip, now);
            cells.put(local.immutable(), previous);
        }
        return now - previous.started();
    }

    synchronized void dispose(KenderModelScene.Owner owner) { owners.remove(owner); }
    synchronized void clear() { owners.clear(); }
}

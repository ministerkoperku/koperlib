package com.koper.koper_lib.api.attachment;

import net.fabricmc.api.EnvType;
import net.fabricmc.api.Environment;
import net.minecraft.world.phys.Vec3;

import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

@Environment(EnvType.CLIENT)
public final class KoperAttachmentOverlayClient {

    /** a drawn wire; width is the half thickness of its box in blocks (0.025 = a normal connector wire) */
    public record Link(Vec3 from, Vec3 to, int color, int direction, double width) {
        public Link(Vec3 from, Vec3 to, int color, int direction) {
            this(from, to, color, direction, 0.025);
        }
    }

    /**
     * A connection point that belongs to no block's registered points: a mod works out where it is
     * (a piece on a block's surface) and hands it over every tick. radius 0.105 = a normal point.
     */
    public record Point(Vec3 position, Vec3 normal, int color, float radius) {}

    private static final Map<String, List<Link>> LINKS = new ConcurrentHashMap<>();
    private static final Map<String, List<Point>> POINTS = new ConcurrentHashMap<>();

    private KoperAttachmentOverlayClient() {}

    public static void setLinks(String owner, List<Link> links) {
        if (links == null || links.isEmpty()) LINKS.remove(owner);
        else LINKS.put(owner, List.copyOf(links));
    }

    /** the free points this owner draws while a connector tool is held; empty or null clears them */
    public static void setPoints(String owner, List<Point> points) {
        if (points == null || points.isEmpty()) POINTS.remove(owner);
        else POINTS.put(owner, List.copyOf(points));
    }

    public static void clear(String owner) {
        LINKS.remove(owner);
        POINTS.remove(owner);
    }

    static Iterable<List<Link>> all() {
        return LINKS.values();
    }

    static Iterable<List<Point>> allPoints() {
        return POINTS.values();
    }
}

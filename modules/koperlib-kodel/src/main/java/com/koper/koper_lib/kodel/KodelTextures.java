package com.koper.koper_lib.kodel;

import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import com.mojang.blaze3d.platform.NativeImage;

import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.texture.DynamicTexture;
import net.minecraft.resources.Identifier;

/**
 * The texture a .kodel draws with. Every kodel render path (blocks, items, armour, mobs) asks here.
 *
 * <p>A binding that names the model's own skin ({@code foo}, {@code entity/foo},
 * {@code item/foo_model} for model {@code foo}) draws with the png packed inside the .kodel when
 * it carries one. The .kodel is what the modeler exports, so its png is the one that matches its
 * UVs; a loose pack png of the same name is usually an older copy left behind. A binding that names
 * a different texture is a variant skin on a shared model and the pack png wins. A .kodel without
 * a png falls back to the pack png in both cases. {@code textureSource: "pack"} in kodel.json turns the
 * first rule round: the pack png wins whenever it exists.
 */
public final class KodelTextures {
    private KodelTextures() {}

    private static final Map<String, Identifier> CHOSEN = new ConcurrentHashMap<>();
    // the texture registered for a model's own png
    private static final Map<String, Identifier> OWN = new ConcurrentHashMap<>();

    /** Forget every choice; resource reload calls this so a re-exported .kodel shows its new png. */
    public static void clear() {
        CHOSEN.clear();
        VARIANTS.clear();
        OWN.clear();
    }

    public static Identifier of(String model, Identifier named) {
        if (model == null) return named;
        return CHOSEN.computeIfAbsent(model + '|' + named, key -> choose(model, named));
    }

    private static final Map<String, java.util.Optional<Identifier>> VARIANTS = new ConcurrentHashMap<>();

    /**
     * A state skin for {@code model}: the png of the .kodel called {@code skin}, else the pack png
     * {@code named}. Null when neither exists; the caller draws the model's normal texture and the
     * log says once which skin is missing.
     */
    public static Identifier variant(String model, String skin, Identifier named) {
        return VARIANTS.computeIfAbsent(skin + '|' + named, key -> {
            KodelBook.Entry entry = KodelBook.get(skin);
            boolean carries = entry != null && entry.texture() != null && entry.texture().length > 0;
            boolean packShips = named != null
                && Minecraft.getInstance().getResourceManager().getResource(named).isPresent();
            if (!carries && !packShips) {
                com.koper.koper_lib.coremod.KoperCore.LOGGER.warn(
                    "[Kodel] state skin '{}' for {} is missing: no {}.kodel and no {}; drawing the normal texture",
                    skin, model, skin, named);
                return java.util.Optional.empty();
            }
            return java.util.Optional.of(of(skin, named));
        }).orElse(null);
    }

    /** True when {@code named} is the model's own skin rather than a variant painted for it. */
    static boolean ownSkin(String model, Identifier named) {
        if (named == null) return true;
        String stem = named.getPath();
        stem = stem.substring(stem.lastIndexOf('/') + 1);
        if (stem.endsWith(".png")) stem = stem.substring(0, stem.length() - 4);
        if (stem.endsWith("_model")) stem = stem.substring(0, stem.length() - 6);
        String bare = model.substring(model.lastIndexOf('/') + 1);
        return stem.equalsIgnoreCase(bare);
    }

    // where a resource pack puts its own png for a model that carries one inside the .kodel
    private static Identifier replaced(String model) {
        String path = "textures/kodel/" + model.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9/._-]", "_") + ".png";
        return Identifier.fromNamespaceAndPath("koperlib", path);
    }

    private static Identifier choose(String model, Identifier named) {
        Minecraft mc = Minecraft.getInstance();
        Identifier replaced = replaced(model);
        if (mc.getResourceManager().getResource(replaced).isPresent()) return replaced;
        boolean packShips = named != null && mc.getResourceManager().getResource(named).isPresent();
        KodelBook.Entry entry = KodelBook.get(model);
        byte[] png = entry == null ? null : entry.texture();
        boolean carries = png != null && png.length > 0;

        // kodel.json textureSource "pack": the loose pack png wins over the one inside the .kodel
        if (packShips && (!carries || !ownSkin(model, named) || KodelConfig.get().texturesFromPack())) return named;
        if (!carries) {
            com.koper.koper_lib.coremod.KoperCore.LOGGER.error(
                "[Kodel] {} has no texture: {} is not in any pack and the .kodel carries none", model, named);
            return named;
        }
        // once per model, however many names its bindings use (an entity's texture, an item's _model).
        // registering again closes the texture before it, and the GPU paths keep the image view they
        // were given: they went on reading freed memory, the model drew other textures or black and
        // the driver could lose the device
        Identifier own = OWN.get(model);
        if (own != null) return own;
        try {
            Identifier id = Identifier.fromNamespaceAndPath("koperlib", "kodel_texture/" + model.toLowerCase(Locale.ROOT)
                .replaceAll("[^a-z0-9/._-]", "_"));
            mc.getTextureManager().register(id, new DynamicTexture(id::toString, NativeImage.read(png)));
            OWN.put(model, id);
            return id;
        } catch (java.io.IOException broken) {
            com.koper.koper_lib.coremod.KoperCore.LOGGER.error(
                "[Kodel] {} carries an unreadable texture, drawing with {} instead", model, named, broken);
            return named;
        }
    }
}

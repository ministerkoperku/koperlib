package com.koper.koper_lib.kfx.deep;

import com.google.gson.JsonObject;
import com.koper.koper_lib.kfx.KfxPaint;
import com.koper.koper_lib.kfx.fx.KfxFx;
import com.koper.koper_lib.kfx.fx.KfxFxFrame;
import com.koper.koper_lib.kfx.fx.KfxFxSpec;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

// An effect written as a resource pack file, assets/<ns>/kfx_effects/<name>.json: a stack of
// layers with a timeline in seconds. It is played like a Java fx, by its id in a render/fx node.
public final class KfxDeepAsset implements KfxFx.Factory {
    private static final int MAX_LAYERS = 40;
    private final List<KfxLayer> layers;

    private KfxDeepAsset(List<KfxLayer> layers) {
        this.layers = List.copyOf(layers);
    }

    // Reads one file. Errors name the offending path inside it.
    public static KfxDeepAsset parse(JsonObject json) {
        KfxJson root = new KfxJson(json, "$");
        var array = root.list("layers");
        root.finish();
        if (array.isEmpty() || array.size() > MAX_LAYERS) throw KfxJson.bad("$.layers", "needs 1 to " + MAX_LAYERS + " layers");
        List<KfxLayer> out = new ArrayList<>();
        for (int i = 0; i < array.size(); i++) {
            KfxJson o = new KfxJson(array.get(i), "$.layers[" + i + "]");
            out.add(layer(o));
            o.finish();
        }
        return new KfxDeepAsset(out);
    }

    private static KfxLayer layer(KfxJson o) {
        String kind = o.text("kind", null);
        if ((kind != null) == o.has("shader")) throw o.bad("needs either a built-in \"kind\" or a \"shader\" of its own");
        if (kind == null) return KfxVolumeLayer.read(o, KfxVolume.Kind.CUSTOM);
        return switch (kind) {
            case "particles" -> KfxEmitterLayer.read(o);
            case "beam" -> KfxBeamLayer.read(o);
            case "trail" -> KfxTrailLayer.read(o);
            case "mesh" -> KfxMeshLayer.read(o);
            case "screen" -> KfxScreenLayer.read(o);
            default -> {
                for (KfxVolume.Kind k : KfxVolume.Kind.values())
                    if (k != KfxVolume.Kind.CUSTOM && k.name().toLowerCase(Locale.ROOT).equals(kind)) yield KfxVolumeLayer.read(o, k);
                throw KfxJson.bad(o.path + ".kind", "does not know '" + kind + "'");
            }
        };
    }

    @Override
    public KfxFx create(KfxFxSpec spec) {
        KfxLayer.Live[] live = new KfxLayer.Live[layers.size()];
        for (int i = 0; i < live.length; i++) live[i] = layers.get(i).create(spec, spec.seed() * 31 + i * 7919L);
        return new KfxFx() {
            @Override public void update(KfxFxFrame f) { for (var l : live) l.update(f); }
            @Override public void draw(KfxFxFrame f, KfxPaint paint) {}
            @Override public void volumes(KfxFxFrame f, KfxVolumeSink out) { for (var l : live) l.volumes(f, out); }
            @Override public void stage(KfxFxFrame f, KfxStage stage) { for (var l : live) l.stage(f, stage); }
        };
    }
}

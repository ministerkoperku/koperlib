package com.koper.koper_lib.kfx.deep;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import net.minecraft.resources.Identifier;

import java.util.HashSet;
import java.util.Locale;
import java.util.Set;
import java.util.TreeSet;

// one object of an effect file. every read remembers its key, finish() then rejects the ones nobody asked for:
// a typo must not turn into a silent default
final class KfxJson {
    final String path;
    private final JsonObject o;
    private final Set<String> asked = new HashSet<>();

    KfxJson(JsonElement element, String path) {
        this.path = path;
        if (!element.isJsonObject()) throw bad("must be an object");
        o = element.getAsJsonObject();
    }

    static IllegalArgumentException bad(String at, String why) { return new IllegalArgumentException(at + " " + why); }
    IllegalArgumentException bad(String why) { return bad(path, why); }

    boolean has(String key) { asked.add(key); return o.has(key); }

    void finish() {
        for (String key : o.keySet()) if (!asked.contains(key))
            throw bad(path + "." + key, "is not a known field, have " + new TreeSet<>(asked));
    }

    JsonArray list(String key) {
        if (!has(key) || !o.get(key).isJsonArray()) throw bad(path + "." + key, "must be a list");
        return o.getAsJsonArray(key);
    }

    KfxJson child(String key) { return has(key) ? new KfxJson(o.get(key), path + "." + key) : null; }

    boolean flag(String key, boolean fallback) {
        if (!has(key)) return fallback;
        JsonElement e = o.get(key);
        if (!e.isJsonPrimitive() || !e.getAsJsonPrimitive().isBoolean()) throw bad(path + "." + key, "must be true or false");
        return e.getAsBoolean();
    }

    String text(String key, String fallback) {
        if (!has(key)) return fallback;
        JsonElement e = o.get(key);
        if (!e.isJsonPrimitive() || !e.getAsJsonPrimitive().isString()) throw bad(path + "." + key, "must be text");
        return e.getAsString();
    }

    <T extends Enum<T>> T pick(String key, Class<T> type, T fallback) {
        String value = text(key, null);
        if (value == null) return fallback;
        for (T t : type.getEnumConstants()) if (t.name().toLowerCase(Locale.ROOT).equals(value)) return t;
        throw bad(path + "." + key, "does not know '" + value + "'");
    }

    // "glow" is KFX's own, "mymod:rune" is assets/mymod/textures/kfx/rune.png
    Identifier texture(String key, String fallback) {
        String value = text(key, fallback);
        Identifier id = value.indexOf(':') < 0 ? Identifier.tryBuild("koper_lib", value) : Identifier.tryParse(value);
        if (id == null) throw bad(path + "." + key, "is not a valid texture id");
        return id.withPath(p -> "textures/kfx/" + p + ".png");
    }

    static float number(JsonElement e, String at) {
        if (!e.isJsonPrimitive() || !e.getAsJsonPrimitive().isNumber()) throw bad(at, "must be a number");
        float value = e.getAsFloat();
        if (!Float.isFinite(value)) throw bad(at, "must be a finite number");
        return value;
    }

    float number(String key, float fallback, float min, float max) {
        if (!has(key)) return fallback;
        float value = number(o.get(key), path + "." + key);
        if (value < min || value > max) throw bad(path + "." + key, "must be between " + min + " and " + max);
        return value;
    }

    float[] numbers(String key, int count) { return numbers(key, new float[count]); }

    float[] numbers(String key, float... fallback) {
        if (!has(key)) return fallback;
        JsonElement e = o.get(key);
        if (!e.isJsonArray() || e.getAsJsonArray().size() != fallback.length)
            throw bad(path + "." + key, "must be a list of " + fallback.length + " numbers");
        float[] out = new float[fallback.length];
        for (int i = 0; i < out.length; i++) out[i] = number(e.getAsJsonArray().get(i), path + "." + key + "[" + i + "]");
        return out;
    }

    // A single number or [least, most].
    float[] range(String key, float least, float most) {
        if (has(key) && o.get(key).isJsonPrimitive()) {
            float value = number(o.get(key), path + "." + key);
            return new float[] {value, value};
        }
        return numbers(key, new float[] {least, most});
    }

    // A single number or keys of [time, value] or [time, value, spread], time 0..1.
    KfxCurve curve(String key, float fallback) {
        if (!has(key)) return KfxCurve.of(fallback);
        String at = path + "." + key;
        JsonElement e = o.get(key);
        if (e.isJsonPrimitive()) return KfxCurve.of(number(e, at));
        if (!e.isJsonArray() || e.getAsJsonArray().isEmpty()) throw bad(at, "must be a number or a list of [time, value]");
        JsonArray keys = e.getAsJsonArray();
        float[] t = new float[keys.size()], v = new float[t.length], s = new float[t.length];
        for (int i = 0; i < t.length; i++) {
            String here = at + "[" + i + "]";
            if (!keys.get(i).isJsonArray() || keys.get(i).getAsJsonArray().size() < 2 || keys.get(i).getAsJsonArray().size() > 3)
                throw bad(here, "must be [time, value] or [time, value, spread]");
            JsonArray k = keys.get(i).getAsJsonArray();
            t[i] = number(k.get(0), here + "[0]"); v[i] = number(k.get(1), here + "[1]");
            if (k.size() == 3) s[i] = number(k.get(2), here + "[2]");
            if (t[i] < 0 || t[i] > 1 || i > 0 && t[i] < t[i - 1]) throw bad(here, "times go up from 0 to 1");
        }
        return new KfxCurve(t, v, s);
    }

    private static int color(JsonElement e, String at) {
        String value = e.isJsonPrimitive() ? e.getAsString() : "";
        if (value.equals("main")) return KfxPalette.MAIN;
        if (value.equals("hot")) return KfxPalette.HOT;
        if (!value.matches("#[0-9a-fA-F]{6}")) throw bad(at, "must look like #RRGGBB, or be main or hot");
        return 0xFF000000 | Integer.parseInt(value.substring(1), 16);
    }

    Integer color(String key) { return has(key) ? color(o.get(key), path + "." + key) : null; }

    // One colour or keys of [time, colour].
    KfxPalette palette(String key, KfxPalette fallback) {
        if (!has(key)) return fallback;
        String at = path + "." + key;
        JsonElement e = o.get(key);
        if (!e.isJsonArray()) return new KfxPalette(new float[] {0}, new int[] {color(e, at)});
        JsonArray keys = e.getAsJsonArray();
        if (keys.isEmpty()) throw bad(at, "needs at least one colour");
        float[] t = new float[keys.size()];
        int[] c = new int[t.length];
        for (int i = 0; i < t.length; i++) {
            String here = at + "[" + i + "]";
            if (!keys.get(i).isJsonArray() || keys.get(i).getAsJsonArray().size() != 2) throw bad(here, "must be [time, colour]");
            t[i] = number(keys.get(i).getAsJsonArray().get(0), here + "[0]");
            c[i] = color(keys.get(i).getAsJsonArray().get(1), here + "[1]");
            if (t[i] < 0 || t[i] > 1 || i > 0 && t[i] < t[i - 1]) throw bad(here, "times go up from 0 to 1");
        }
        return new KfxPalette(t, c);
    }
}

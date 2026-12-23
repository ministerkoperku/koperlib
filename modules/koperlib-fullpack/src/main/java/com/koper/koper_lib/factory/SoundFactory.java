package com.koper.koper_lib.factory;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.koper.koper_lib.KoperLib;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.Registry;
import net.minecraft.sounds.SoundEvent;
import net.minecraft.resources.Identifier;

// creates and registers custom sounds from JSON; writes sounds.json into the virtual resource pack
public class SoundFactory {

    // sound files a JSON already claims as one of its variants. the .ogg auto-detect skips these, or
    // every variant of "impact.metal" also turned up as an event of its own
    private static final java.util.Set<String> CLAIMED = java.util.concurrent.ConcurrentHashMap.newKeySet();

    /** Forgets the claimed variants; the content scan calls this before it reads packs again. */
    public static void beginScan() {
        CLAIMED.clear();
    }

    /** Whether a sound JSON lists {@code namespace:path} as one of its files. */
    public static boolean claimed(String soundName) {
        return CLAIMED.contains(soundName);
    }

    public static void createAndRegister(JsonObject json) {
        if (!json.has("id")) return;
        String idStr = json.get("id").getAsString();
        Identifier id = Identifier.tryParse(idStr);
        if (id == null) return;

        boolean alreadyRegistered = BuiltInRegistries.SOUND_EVENT.containsKey(id);

        if (!alreadyRegistered) {
            SoundEvent event = SoundEvent.createVariableRangeEvent(id);
            Registry.register(BuiltInRegistries.SOUND_EVENT, id, event);
            com.koper.koper_lib.core.KoperLog.detail(KoperLib.LOGGER, "SoundFactory: Registered sound event: {}", idStr);
        }

        String soundKey = id.getPath(); 

        JsonObject soundEntry = new JsonObject();

        if (json.has("sounds") && json.get("sounds").isJsonArray()) {
            JsonArray soundsArray = json.getAsJsonArray("sounds");
            // Rebuild with normalized names
            JsonArray normalized = new JsonArray();
            for (var elem : soundsArray) {
                JsonObject entry = null;
                if (elem.isJsonObject()) {
                    entry = elem.getAsJsonObject();
                } else if (elem.isJsonPrimitive()) {
                    // bare string: just the name
                    entry = new JsonObject();
                    entry.addProperty("name", elem.getAsString());
                }
                if (entry == null) continue;
                normalized.add(entry);
                // an "event" entry points at another sound event, not at a file
                if (entry.has("name") && !(entry.has("type") && "event".equals(entry.get("type").getAsString()))) {
                    Identifier file = Identifier.tryParse(entry.get("name").getAsString());
                    if (file != null) CLAIMED.add(file.toString());
                }
            }
            soundEntry.add("sounds", normalized);
        } else {
            JsonArray defaultSounds = new JsonArray();
            JsonObject defaultEntry = new JsonObject();
            // sounds.json names are already relative to assets/<ns>/sounds/. "ns:sounds/x" sent
            // minecraft looking for sounds/sounds/x.ogg, so no auto-detected pack sound ever played
            defaultEntry.addProperty("name", id.getNamespace() + ":" + soundKey);
            defaultEntry.addProperty("stream", false);
            defaultSounds.add(defaultEntry);
            soundEntry.add("sounds", defaultSounds);
        }

        if (json.has("subtitle")) {
            soundEntry.addProperty("subtitle", json.get("subtitle").getAsString());
            // Register subtitle translation
            KoperLib.VIRTUAL_PACK.addTranslation(
                "subtitles." + id.getNamespace() + "." + soundKey,
                json.get("subtitle").getAsString()
            );
        }

        KoperLib.VIRTUAL_PACK.mergeSoundsJson(id.getNamespace(), soundKey, soundEntry);
    }
}

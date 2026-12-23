package com.koper.koper_lib.text;

import java.util.regex.Matcher;

import net.fabricmc.api.EnvType;
import net.fabricmc.api.Environment;
import net.minecraft.client.KeyMapping;

/** Client half of {@link KoperKeyText}: swaps {@code {key:...}} in a plain string for the bound key's name. */
@Environment(EnvType.CLIENT)
public final class KoperKeysClient {
    private KoperKeysClient() {}

    public static String resolve(String raw) {
        if (raw == null || raw.indexOf("{key:") < 0) return raw;
        Matcher m = KoperKeyText.KEY.matcher(raw);
        StringBuilder out = new StringBuilder();
        while (m.find()) {
            KeyMapping mapping = KeyMapping.get(m.group(1));
            // an id nobody registered stays visible as-is, so a typo in a pack is obvious instead of blank
            String name = mapping == null ? m.group() : mapping.getTranslatedKeyMessage().getString();
            m.appendReplacement(out, Matcher.quoteReplacement(name));
        }
        m.appendTail(out);
        return out.toString();
    }
}

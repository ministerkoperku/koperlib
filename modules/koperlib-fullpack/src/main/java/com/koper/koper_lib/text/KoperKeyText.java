package com.koper.koper_lib.text;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

import net.minecraft.ChatFormatting;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.MutableComponent;

/**
 * {@code {key:<key mapping id>}} in pack text names the key the player actually has bound, not the
 * default somebody typed into a quest a month ago. "Press {key:key.koper_mod_fabric.army_view}" reads
 * "Press G" for one player and "Press V" for the one who rebound it.
 *
 * <p>Chat lines become a vanilla keybind component, which the client fills in itself. Text that goes
 * out as a plain string (KUI labels, the quest book) is resolved on the client by {@code KoperKeysClient}.
 */
public final class KoperKeyText {
    public static final Pattern KEY = Pattern.compile("\\{key:([a-z0-9_.\\-]+)}");

    private KoperKeyText() {}

    public static MutableComponent component(String raw) {
        MutableComponent out = Component.empty();
        if (raw == null || raw.isEmpty()) return out;
        Matcher m = KEY.matcher(raw);
        int at = 0;
        while (m.find()) {
            if (m.start() > at) out.append(Component.literal(raw.substring(at, m.start())));
            out.append(Component.keybind(m.group(1)).withStyle(ChatFormatting.WHITE));
            at = m.end();
        }
        if (at < raw.length()) out.append(Component.literal(raw.substring(at)));
        return out;
    }
}

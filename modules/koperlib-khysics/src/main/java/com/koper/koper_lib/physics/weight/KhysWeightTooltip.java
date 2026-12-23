package com.koper.koper_lib.physics.weight;

import net.minecraft.network.chat.Component;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.state.BlockState;

import java.util.List;
import java.util.Locale;

// advanced tooltips (F3+H): what a block weighs on a body and what water does with it. words first,
// numbers after, because "mass 3.00, displaces 5.00" means nothing to anyone at a glance.
// reads this side's weight book: on a dedicated server the client shows what its own packs say
public final class KhysWeightTooltip {

    private KhysWeightTooltip() {}

    public static void add(ItemStack stack, List<Component> lines) {
        if (stack.getItem() instanceof BlockItem item) add(item.getBlock().defaultBlockState(), 1f, lines);
    }

    /** For an item that stands for part of a block (a micro piece): share is its part of the full block. */
    public static void add(BlockState state, float share, List<Component> lines) {
        KhysBlockProps props = KhysWeightBook.get(state);
        float mass = props.mass() * share, displaced = props.buoyancyVolume() * share;
        lines.add(Component.literal(String.format(Locale.ROOT, "§8Khysics: §7%s§8, mass §7%s",
            weightWord(mass), number(mass))));
        lines.add(Component.literal(String.format(Locale.ROOT, "§8In water: %s§8, displaces §7%s",
            waterWord(mass, displaced), number(displaced))));
        String role = role(props);
        if (role != null) lines.add(Component.literal("§8Acts as: §7" + role));
    }

    // a 4 px piece weighs hundredths; two decimals would print 0.05 for everything small
    private static String number(float value) {
        return String.format(Locale.ROOT, Math.abs(value) < 0.1f ? "%.3f" : "%.2f", value);
    }

    public static String weightWord(float mass) {
        if (mass <= 0.35f) return "very light";
        if (mass <= 1.0f) return "light";
        if (mass <= 5.0f) return "medium";
        if (mass <= 20.0f) return "heavy";
        return "very heavy";
    }

    // displaced water against the block's own mass, at the default water density of 1
    public static String waterWord(float mass, float displaced) {
        float carried = displaced - mass;
        if (displaced >= mass * 1.05f)
            return "§bfloats§8, carries §7" + number(carried) + "§8 more";
        if (displaced <= mass * 0.95f)
            return "§csinks§8, pulls down §7" + number(-carried);
        return "§eneutral";
    }

    private static String role(KhysBlockProps props) {
        if (props.wheel()) return "wheel";
        if (props.balloonLift() > 0f) return "balloon";
        if (props.propellerCoefficient() > 0f && props.propellerCoefficient() != props.liftCoeff()) return "propeller blade";
        if (props.liftCoeff() > 0f) return "wing";
        if (props.aero()) return "streamlined part";
        return null;
    }
}

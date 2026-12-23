package com.koper.koper_lib.compat.create;

import com.zurrtum.create.content.contraptions.glue.SuperGlueItem;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.player.Player;

/** Preview and consumption share one inventory allocation; previews never damage a stack. */
public final class CreateGlueInventory {
    private CreateGlueInventory() {}

    public static boolean collect(Player player, int cost, boolean simulate) {
        if (cost < 0) return false;
        if (player.isCreative() || cost == 0) return true;
        var items = player.getInventory().getNonEquipmentItems();
        int size = Math.min(36, items.size());
        int[] available = new int[size];
        for (int i = 0; i < size; i++) {
            var stack = items.get(i);
            if (!stack.isEmpty() && stack.getItem() instanceof SuperGlueItem)
                available[i] = Math.max(0, stack.getMaxDamage() - stack.getDamageValue());
        }
        int[] allocation = plan(cost, player.getInventory().getSelectedSlot(), available);
        if (allocation == null) return false;
        if (!simulate) for (int i = 0; i < size; i++) if (allocation[i] > 0)
            items.get(i).hurtAndBreak(allocation[i], player, EquipmentSlot.MAINHAND);
        return true;
    }

    static int[] plan(int cost, int selected, int[] available) {
        if (cost < 0) return null;
        int[] allocation = new int[available.length];
        if (selected >= 0 && selected < available.length) {
            allocation[selected] = Math.min(cost, Math.max(0, available[selected]));
            cost -= allocation[selected];
        }
        for (int i = 0; i < available.length && cost > 0; i++) {
            if (i == selected) continue;
            allocation[i] = Math.min(cost, Math.max(0, available[i]));
            cost -= allocation[i];
        }
        return cost == 0 ? allocation : null;
    }
}

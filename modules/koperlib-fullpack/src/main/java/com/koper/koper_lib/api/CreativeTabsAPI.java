package com.koper.koper_lib.api;

import com.koper.koper_lib.loader.CreativeTabRegistry;
import net.minecraft.world.item.CreativeModeTab;
import net.minecraft.world.item.ItemStack;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Predicate;
import java.util.function.Supplier;

/**
 * Hooks into the creative inventory for Java mods. A pack does the same with a creative_tab json
 * that has a "parent"; this is the code side, and it survives fullpack reloads.
 *
 * <pre>{@code
 * // a sub-tab inside another mod's tab, taking these items out of wherever they were
 * CreativeTabsAPI.subTab("mechanics_dream:mechanics", "my_mod:rockets")
 *     .name("Rockets").icon("my_mod:rocket").order(10)
 *     .items("my_mod:rocket", "my_mod:fuel_tank")
 *     .register();
 *
 * // a sub-tab inside a vanilla tab, showing only the items of that tab that match
 * CreativeTabsAPI.subTab("minecraft:redstone_blocks", "my_mod:redstone")
 *     .name("My Mod").icon("my_mod:relay")
 *     .filter(stack -> CreativeTabsAPI.namespace(stack).equals("my_mod"))
 *     .register();
 *
 * // extra words the search box finds an item by
 * CreativeTabsAPI.searchTerms(stack -> stack.is(MyItems.ROCKET) ? List.of("missile", "space") : List.of());
 * }</pre>
 *
 * A sub-tab with {@code items} works in pack tabs (tabs from a creative_tab json or another mod's
 * call): the items move into it and the tab's "All" still lists them. {@code filter} and
 * {@code stacks} work in any tab, vanilla ones too, and only add a view: the items stay where
 * they were.
 */
public final class CreativeTabsAPI {

    private static final List<SearchTerms> SEARCH_TERMS = new CopyOnWriteArrayList<>();
    private static final List<PickListener> PICK_LISTENERS = new CopyOnWriteArrayList<>();

    private CreativeTabsAPI() {}

    /** Starts a sub-tab of {@code parentTab} (a tab id such as "mechanics_dream:mechanics" or "minecraft:combat"). */
    public static SubTabBuilder subTab(String parentTab, String id) {
        return new SubTabBuilder(parentTab, id);
    }

    /** Takes a sub-tab registered from code out again. */
    public static void removeSubTab(String id) {
        CreativeTabRegistry.removeCodeSubTab(id);
    }

    /** Adds words the creative sub-tab search matches an item by, beside its name, id, mod and tags. */
    public static void searchTerms(SearchTerms provider) {
        SEARCH_TERMS.add(Objects.requireNonNull(provider, "provider"));
    }

    /** Called on the client when the player picks a sub-tab; {@code subTabId} is null for "All". */
    public static void onSubTabPicked(PickListener listener) {
        PICK_LISTENERS.add(Objects.requireNonNull(listener, "listener"));
    }

    /** The namespace of a stack's item id, handy in filters. */
    public static String namespace(ItemStack stack) {
        return stack.typeHolder().unwrapKey().map(key -> key.identifier().getNamespace()).orElse("");
    }

    // ---- read by koperlib itself ----

    public static List<SearchTerms> searchTermProviders() {
        return SEARCH_TERMS;
    }

    public static void firePicked(CreativeModeTab tab, String subTabId) {
        for (PickListener listener : PICK_LISTENERS) {
            try {
                listener.picked(tab, subTabId);
            } catch (RuntimeException error) {
                com.koper.koper_lib.KoperLib.LOGGER.error("[CreativeTabsAPI] a sub-tab pick listener threw", error);
            }
        }
    }

    @FunctionalInterface
    public interface SearchTerms {
        Collection<String> terms(ItemStack stack);
    }

    @FunctionalInterface
    public interface PickListener {
        void picked(CreativeModeTab tab, String subTabId);
    }

    public static final class SubTabBuilder {
        private final String parent;
        private final String id;
        private String name;
        private String icon;
        private int order = 500;
        private final List<String> items = new ArrayList<>();
        private Predicate<ItemStack> filter;
        private Supplier<? extends Collection<ItemStack>> stacks;

        private SubTabBuilder(String parent, String id) {
            this.parent = Objects.requireNonNull(parent, "parent");
            this.id = Objects.requireNonNull(id, "id");
        }

        public SubTabBuilder name(String name) { this.name = name; return this; }

        /** Item id drawn beside the name; the first shown item when absent. */
        public SubTabBuilder icon(String itemId) { this.icon = itemId; return this; }

        /** Lower comes first; pack sub-tabs use small numbers, the default is 500. */
        public SubTabBuilder order(int order) { this.order = order; return this; }

        /** Item ids this sub-tab claims; "?id" for an item that only exists with another mod. */
        public SubTabBuilder items(String... ids) { items.addAll(List.of(ids)); return this; }

        public SubTabBuilder items(Collection<String> ids) { items.addAll(ids); return this; }

        /** Shows the parent tab's items that pass, without moving them. */
        public SubTabBuilder filter(Predicate<ItemStack> filter) { this.filter = filter; return this; }

        /** Shows exactly these stacks (variants with components, for instance), asked again on each open. */
        public SubTabBuilder stacks(Supplier<? extends Collection<ItemStack>> stacks) { this.stacks = stacks; return this; }

        public void register() {
            CreativeTabRegistry.registerCodeSubTab(new CreativeTabRegistry.CodeSubTab(
                id, parent, name, icon, order, List.copyOf(items), filter, stacks));
        }
    }
}

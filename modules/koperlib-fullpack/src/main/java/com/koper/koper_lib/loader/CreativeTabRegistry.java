package com.koper.koper_lib.loader;

import com.koper.koper_lib.KoperLib;
import net.fabricmc.fabric.api.creativetab.v1.FabricCreativeModeTab;
import net.fabricmc.fabric.api.creativetab.v1.CreativeModeTabEvents;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.CreativeModeTab;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.Registry;
import net.minecraft.resources.ResourceKey;
import net.minecraft.core.registries.Registries;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;

import java.util.*;

public class CreativeTabRegistry {
    // one broken item in a pack used to take the whole creative inventory, and the game, down with it.
    // it gets one loud error naming it and stays out of the tab; everything else still shows
    private static final Set<Item> UNSHOWABLE = java.util.Collections.newSetFromMap(new java.util.concurrent.ConcurrentHashMap<>());

    private static ItemStack showable(Item item) {
        try {
            return new ItemStack(item);
        } catch (RuntimeException error) {
            if (UNSHOWABLE.add(item))
                // an item that never made it into the registry has no key of its own (getKey says air)
                KoperLib.LOGGER.error("[CreativeTab] item {} ({}) cannot be shown in the creative inventory and was left out: {}",
                    item.getDescriptionId(), BuiltInRegistries.ITEM.getKey(item), error.toString());
            return null;
        }
    }

    private static final Map<String, ResourceKey<CreativeModeTab>> CUSTOM_TABS      = new HashMap<>();
    private static final Map<String, CreativeModeTab>              CUSTOM_INSTANCES = new HashMap<>();
    private static final Map<String, List<Item>>                   DEFERRED_ITEMS   = new HashMap<>();
    private static final Map<String, String>                       TAB_ICONS        = new HashMap<>();
    private static final Map<String, Integer>                      TAB_ORDERS       = new HashMap<>();
    private static final Map<String, String>                       TAB_NAMES        = new HashMap<>();
    // sub-tab -> its parent tab. a sub-tab is no creative tab of its own: its items show inside the
    // parent, and the creative screen draws a button per sub-tab that narrows the parent's grid
    private static final Map<String, String>                       TAB_PARENTS      = new HashMap<>();
    // items a sub-tab claims by id, wherever they were registered: one list instead of editing every
    // item json and every java registration
    private static final Map<String, List<String>>                 TAB_MEMBERS      = new HashMap<>();
    // tabs that have a stable event listener registered — never cleared across reloads
    private static final Set<String>                               LISTENERS_REGISTERED = new HashSet<>();

    public static void defineTabIcon(String tabName, String iconItemId) {
        TAB_ICONS.put(tabName, iconItemId);
    }

    public static void defineTab(String tabName, String displayName, String iconItemId, int order) {
        defineTab(tabName, displayName, iconItemId, order, null);
    }

    public static void defineTab(String tabName, String displayName, String iconItemId, int order, String parent,
                                 List<String> members) {
        defineTab(tabName, displayName, iconItemId, order, parent);
        if (members == null || members.isEmpty()) TAB_MEMBERS.remove(tabName);
        else TAB_MEMBERS.put(tabName, List.copyOf(members));
    }

    // move every claimed item into its sub-tab. runs before each build, so it does not matter which
    // was loaded first. an id nothing registered is a typo in the pack and gets said once
    private static final Set<String> UNKNOWN_MEMBERS = new HashSet<>();
    // mods register their java items after the first build, during startup nothing is unknown yet
    private static boolean started;

    public static void started() { started = true; }

    private static void claimMembers() {
        for (var entry : TAB_MEMBERS.entrySet()) {
            String sub = entry.getKey();
            for (String listed : entry.getValue()) {
                // "?id": an item that only exists with some other mod installed, no error when absent
                boolean optional = listed.startsWith("?");
                String id = optional ? listed.substring(1) : listed;
                Identifier key = Identifier.tryParse(id);
                Item item = key == null ? Items.AIR : BuiltInRegistries.ITEM.getValue(key);
                if (item == null || item == Items.AIR) {
                    if (!optional && started && UNKNOWN_MEMBERS.add(sub + " " + id))
                        KoperLib.LOGGER.error("[CreativeTab] sub-tab {} lists {}, which is not a registered item, it is left out", sub, id);
                    continue;
                }
                for (var list : DEFERRED_ITEMS.entrySet())
                    if (!list.getKey().equals(sub)) list.getValue().remove(item);
                List<Item> own = DEFERRED_ITEMS.computeIfAbsent(sub, k -> new ArrayList<>());
                if (!own.contains(item)) own.add(item);
            }
        }
    }

    public static void defineTab(String tabName, String displayName, String iconItemId, int order, String parent) {
        TAB_ICONS.put(tabName, iconItemId);
        TAB_ORDERS.put(tabName, order);
        if (displayName != null && !displayName.isEmpty()) TAB_NAMES.put(tabName, displayName);
        if (parent == null || parent.isEmpty()) { TAB_PARENTS.remove(tabName); return; }
        if (parent.equals(tabName) || parent.startsWith("minecraft:")) {
            KoperLib.LOGGER.error("[CreativeTab] sub-tab {} does not work: its parent {} must be another pack tab, it shows as a tab of its own", tabName, parent);
            TAB_PARENTS.remove(tabName);
            return;
        }
        TAB_PARENTS.put(tabName, parent);
    }

    // the tab whose button the player clicks: the parent of a sub-tab, the tab itself otherwise. one
    // level only, a sub-tab of a sub-tab lands in the top tab
    private static String root(String tabName) {
        String at = tabName;
        for (int depth = 0; depth < 8 && TAB_PARENTS.containsKey(at); depth++) at = TAB_PARENTS.get(at);
        return at;
    }

    /** One sub-tab as the creative screen shows it, in its order. */
    public record SubTab(String id, String name, ItemStack icon, List<ItemStack> items) {}

    /** A sub-tab registered from Java through CreativeTabsAPI. Kept across fullpack reloads. */
    public record CodeSubTab(String id, String parent, String name, String icon, int order, List<String> items,
                             java.util.function.Predicate<ItemStack> filter,
                             java.util.function.Supplier<? extends Collection<ItemStack>> stacks) {
        boolean claims() { return !items.isEmpty(); }
        boolean views() { return filter != null || stacks != null; }
    }

    private static final Map<String, CodeSubTab> CODE_SUBTABS = new LinkedHashMap<>();
    private static final Set<String> BROKEN_VIEWS = new HashSet<>();
    // bumped whenever sub-tab contents may have changed, so the screen knows to ask again
    private static volatile int generation;

    public static int generation() {
        return generation;
    }

    public static synchronized void registerCodeSubTab(CodeSubTab sub) {
        if (!sub.claims() && !sub.views())
            KoperLib.LOGGER.warn("[CreativeTab] sub-tab {} has no items, filter or stacks, it will never show", sub.id());
        CODE_SUBTABS.put(sub.id(), sub);
        generation++;
    }

    public static synchronized void removeCodeSubTab(String id) {
        if (CODE_SUBTABS.remove(id) != null) {
            TAB_PARENTS.remove(id);
            TAB_MEMBERS.remove(id);
            generation++;
        }
    }

    // code sub-tabs that claim items go through the same path as a pack json, again after every
    // reload wiped the pack definitions
    private static synchronized void applyCodeSubTabs() {
        for (CodeSubTab sub : CODE_SUBTABS.values())
            if (sub.claims()) defineTab(sub.id(), sub.name(), sub.icon(), sub.order(), sub.parent(), sub.items());
    }

    /** The id a tab is known by here: a pack tab's own name, the registry id otherwise. */
    public static String tabId(CreativeModeTab tab) {
        for (var entry : CUSTOM_INSTANCES.entrySet()) if (entry.getValue() == tab) return entry.getKey();
        Identifier key = BuiltInRegistries.CREATIVE_MODE_TAB.getKey(tab);
        return key == null ? null : key.toString();
    }

    /** The sub-tabs shown inside a tab, ordered, empty for a tab without any. */
    public static synchronized List<SubTab> subTabsOf(CreativeModeTab tab) {
        String parent = tabId(tab);
        if (parent == null) return List.of();
        record Ordered(int order, String id, SubTab sub) {}
        List<Ordered> out = new ArrayList<>();
        Set<String> done = new HashSet<>();
        for (String child : children(parent)) {
            done.add(child);
            CodeSubTab code = CODE_SUBTABS.get(child);
            List<ItemStack> stacks = new ArrayList<>();
            for (Item item : DEFERRED_ITEMS.getOrDefault(child, List.of())) {
                ItemStack stack = showable(item);
                if (stack != null) stacks.add(stack);
            }
            if (code != null && code.views()) addMissing(stacks, view(code, tab));
            if (stacks.isEmpty()) continue;
            out.add(new Ordered(TAB_ORDERS.getOrDefault(child, 999), child, subTab(child, code, stacks)));
        }
        for (CodeSubTab code : CODE_SUBTABS.values()) {
            if (!code.parent().equals(parent) || done.contains(code.id()) || !code.views()) continue;
            List<ItemStack> stacks = view(code, tab);
            if (stacks.isEmpty()) continue;
            out.add(new Ordered(code.order(), code.id(), subTab(code.id(), code, stacks)));
        }
        out.sort(Comparator.comparingInt(Ordered::order).thenComparing(Ordered::id));
        return out.stream().map(Ordered::sub).toList();
    }

    private static SubTab subTab(String id, CodeSubTab code, List<ItemStack> stacks) {
        Identifier key = Identifier.tryParse(id);
        String name = code != null && code.name() != null ? code.name()
            : key == null ? id : resolveDisplayName(id, key);
        String iconId = TAB_ICONS.get(id);
        if (iconId == null && code != null) iconId = code.icon();
        ItemStack icon = null;
        if (iconId != null) {
            Identifier iconKey = Identifier.tryParse(iconId);
            Item item = iconKey == null ? null : BuiltInRegistries.ITEM.getValue(iconKey);
            if (item != null && item != Items.AIR) icon = showable(item);
        }
        if (icon == null) icon = stacks.getFirst().copy();
        return new SubTab(id, name, icon, List.copyOf(stacks));
    }

    // a mod's filter or supplier runs every time the screen asks, so one that throws is said once
    // and shows nothing instead of closing the inventory
    private static List<ItemStack> view(CodeSubTab code, CreativeModeTab tab) {
        try {
            List<ItemStack> base = new ArrayList<>();
            if (code.stacks() != null) {
                Collection<ItemStack> given = code.stacks().get();
                if (given != null) for (ItemStack stack : given) if (stack != null && !stack.isEmpty()) base.add(stack.copy());
            } else {
                base.addAll(tab.getDisplayItems());
            }
            if (code.filter() != null) base.removeIf(stack -> !code.filter().test(stack));
            return base;
        } catch (RuntimeException error) {
            if (BROKEN_VIEWS.add(code.id()))
                KoperLib.LOGGER.error("[CreativeTab] sub-tab {} threw while listing its items, it shows empty", code.id(), error);
            return List.of();
        }
    }

    private static void addMissing(List<ItemStack> into, List<ItemStack> more) {
        outer:
        for (ItemStack stack : more) {
            for (ItemStack have : into) if (ItemStack.isSameItemSameComponents(have, stack)) continue outer;
            into.add(stack);
        }
    }

    private static List<String> children(String parent) {
        List<String> out = new ArrayList<>();
        for (var entry : TAB_PARENTS.entrySet()) if (root(entry.getKey()).equals(parent)) out.add(entry.getKey());
        out.sort(Comparator.comparingInt((String name) -> TAB_ORDERS.getOrDefault(name, 999)).thenComparing(name -> name));
        return out;
    }

    // everything a tab shows: its own items, then each sub-tab's in order
    private static List<Item> shownIn(String tabName) {
        List<Item> out = new ArrayList<>(DEFERRED_ITEMS.getOrDefault(tabName, List.of()));
        for (String child : children(tabName))
            for (Item item : DEFERRED_ITEMS.getOrDefault(child, List.of()))
                if (!out.contains(item)) out.add(item);
        return out;
    }

    public static void addToTab(String tabName, Item item) {
        // a block with no item (technical ones, registered from java) resolves to air here, and one air
        // stack in a tab kills the creative screen with "Stack size must be exactly 1"
        if (item == null || item == Items.AIR) return;
        // "none": registered and usable, but kept out of every tab
        if ("none".equals(tabName)) return;
        if (tabName == null || tabName.isEmpty()) tabName = "koper_lib:main";
        List<Item> items = DEFERRED_ITEMS.computeIfAbsent(tabName, k -> new ArrayList<>());
        if (!items.contains(item)) items.add(item);
    }

    // clears item lists for reload — registry entries and listeners are managed separately
    public static void clearDeferredItems() {
        DEFERRED_ITEMS.clear();
        TAB_ICONS.clear();
        TAB_ORDERS.clear();
        TAB_NAMES.clear();
        TAB_PARENTS.clear();
        TAB_MEMBERS.clear();
    }

    // called AFTER loadExternalContent() so DEFERRED_ITEMS reflects enabled packs only.
    // removes from MC registry only the tabs whose packs are disabled (no items after reload).
    // enabled-pack tabs stay in registry — their stale item cache is rebuilt on next creative open.
    public static void removeDisabledPackTabs() {
        if (CUSTOM_TABS.isEmpty()) return;
        if (!(BuiltInRegistries.CREATIVE_MODE_TAB instanceof IKoperRegistry reg)) return;

        int removed = 0;
        java.util.Iterator<Map.Entry<String, ResourceKey<CreativeModeTab>>> it =
            CUSTOM_TABS.entrySet().iterator();
        while (it.hasNext()) {
            Map.Entry<String, ResourceKey<CreativeModeTab>> entry = it.next();
            if (shownIn(entry.getKey()).isEmpty()) {
                reg.koperlib$removeEntry(entry.getValue());
                LISTENERS_REGISTERED.remove(entry.getKey());
                CUSTOM_INSTANCES.remove(entry.getKey());
                it.remove();
                removed++;
                KoperLib.LOGGER.info("[CreativeTabRegistry] Removed disabled tab: {}", entry.getKey());
            }
        }
        if (removed > 0)
            KoperLib.LOGGER.info("[CreativeTabRegistry] Removed {} disabled pack tab(s) from registry.", removed);
    }

    public static void processTabs(String modId) {
        applyCodeSubTabs();
        claimMembers();
        generation++;
        // a sub-tab registers nothing itself, its items make its parent exist
        Set<String> tops = new LinkedHashSet<>();
        for (String name : DEFERRED_ITEMS.keySet()) tops.add(root(name));
        List<String> sorted = new ArrayList<>(tops);
        sorted.sort(Comparator.comparingInt(name -> TAB_ORDERS.getOrDefault(name, 999)));

        for (String tabName : sorted) {

            if (tabName.startsWith("minecraft:")) {
                // register stable listener once per vanilla tab
                if (!LISTENERS_REGISTERED.contains(tabName)) {
                    Identifier vanillaId = Identifier.tryParse(tabName);
                    if (vanillaId != null) {
                        ResourceKey<CreativeModeTab> key = ResourceKey.create(Registries.CREATIVE_MODE_TAB, vanillaId);
                        LISTENERS_REGISTERED.add(tabName);
                        CreativeModeTabEvents.modifyOutputEvent(key).register(content -> {
                            for (Item item : DEFERRED_ITEMS.getOrDefault(tabName, List.of())) {
                                if (item == Items.AIR) continue;
                                ItemStack stack = showable(item);
                                if (stack != null) content.accept(stack);
                            }
                        });
                    }
                }
                continue;
            }

            Identifier tabId = Identifier.tryParse(tabName);
            if (tabId == null) tabId = Identifier.fromNamespaceAndPath(modId, tabName.replace(":", "_"));
            final String finalTabName = tabName;

            ResourceKey<CreativeModeTab> customKey = ResourceKey.create(Registries.CREATIVE_MODE_TAB, tabId);

            if (!BuiltInRegistries.CREATIVE_MODE_TAB.containsKey(tabId)) {
                String displayName = resolveDisplayName(tabName, tabId);
                // displayItems reads DEFERRED_ITEMS live on every rebuildTabContents()
                // this survives reloadResourcePacks() because it's a closure, not a Fabric event listener
                // Fabric wipes modifyOutputEvent listeners on client resource reload — so we DON'T use that here
                CreativeModeTab tab = FabricCreativeModeTab.builder()
                    .title(Component.literal(displayName))
                    .icon(() -> {
                        String iconId = TAB_ICONS.get(finalTabName);
                        if (iconId != null) {
                            Item iconItem = BuiltInRegistries.ITEM.getValue(Identifier.tryParse(iconId));
                            if (iconItem != null && iconItem != Items.AIR) return new ItemStack(iconItem);
                        }
                        List<Item> cur = shownIn(finalTabName);
                        return cur.isEmpty() ? new ItemStack(Items.STONE) : new ItemStack(cur.get(0));
                    })
                    .displayItems((params, output) -> {
                        shownIn(finalTabName)
                                      .stream().filter(item -> item != Items.AIR)
                                      .forEach(item -> {
                                          ItemStack stack = showable(item);
                                          if (stack != null) output.accept(stack);
                                      });
                    })
                    .build();
                Registry.register(BuiltInRegistries.CREATIVE_MODE_TAB, customKey, tab);
                CUSTOM_TABS.put(tabName, customKey);
                CUSTOM_INSTANCES.put(tabName, tab);
            }
        }
    }

    // Fabric assigns page numbers inside buildAllTabContents() (called by tryRebuildTabContents).
    // Direct buildContents() bypasses that → fabric_getPage throws → crash.
    // So: null CACHED_PARAMETERS to force needsUpdate() true, then call tryRebuildTabContents immediately.
    // The full Fabric pipeline runs, pages get assigned, screen renders clean.
    public static void forceFullTabRebuild(
            net.minecraft.world.flag.FeatureFlagSet features,
            boolean perms,
            net.minecraft.core.HolderLookup.Provider registry) {
        try {
            var f = net.minecraft.world.item.CreativeModeTabs.class.getDeclaredField("CACHED_PARAMETERS");
            f.setAccessible(true);
            f.set(null, null);
        } catch (Exception e) {
            KoperLib.LOGGER.warn("[CreativeTabRegistry] CACHED_PARAMETERS reset blew up: {}", e.getMessage());
        }
        // Fabric page assignment happens inside here — must call this, not buildContents directly
        net.minecraft.world.item.CreativeModeTabs.tryRebuildTabContents(features, perms, registry);
    }

    private static String resolveDisplayName(String tabName, Identifier tabId) {
        String name = TAB_NAMES.getOrDefault(tabName, null);
        if (name != null) return name;
        String raw = tabId.getPath().replace("_", " ");
        if ("main".equalsIgnoreCase(tabId.getPath())) raw = tabId.getNamespace().replace("_", " ");
        return Arrays.stream(raw.split(" "))
            .map(w -> w.isEmpty() ? w : Character.toUpperCase(w.charAt(0)) + w.substring(1).toLowerCase())
            .collect(java.util.stream.Collectors.joining(" "));
    }
}

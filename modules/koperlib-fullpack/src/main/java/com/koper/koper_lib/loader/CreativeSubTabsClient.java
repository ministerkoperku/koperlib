package com.koper.koper_lib.loader;

import com.koper.koper_lib.api.CreativeTabsAPI;
import com.koper.koper_lib.mixin.CreativeScrollAccessor;
import com.mojang.blaze3d.platform.InputConstants;
import net.fabricmc.fabric.api.client.creativetab.v1.FabricCreativeModeInventoryScreen;
import net.fabricmc.fabric.api.client.screen.v1.ScreenEvents;
import net.fabricmc.fabric.api.client.screen.v1.ScreenKeyboardEvents;
import net.fabricmc.fabric.api.client.screen.v1.ScreenMouseEvents;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.AbstractWidget;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.screens.inventory.CreativeModeInventoryScreen;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.chat.Component;
import net.minecraft.world.item.CreativeModeTab;
import net.minecraft.world.item.ItemStack;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;

/**
 * Tabs inside a tab. A tab with sub-tabs (a creative_tab json with "parent", or CreativeTabsAPI)
 * gets a panel left of the creative window: a search box, then "All" and one row per sub-tab with
 * its icon and item count. A row narrows the grid to that sub-tab, the search box narrows it
 * further. The vanilla search tab still finds everything, because the parent tab lists it all.
 *
 * The wheel button left of the light/dark switch (or a middle click on the panel) opens a radial
 * wheel over the screen with every sub-tab around it; one click picks. Sub-tabs added by another mod
 * (a compat sub-tab) carry that mod's name. Escape or a click in the middle or outside closes it.
 *
 * Search: words match the name, the item id and words mods add; "@mod" matches the mod, "#tag" an
 * item tag. Ctrl+F jumps into the box, right click empties it.
 */
public final class CreativeSubTabsClient {

    private static final int ROW = 18;
    private static final int PAD = 4;
    private static final int SEARCH_H = 14;
    private static final int GAP = 3;
    private static final int MIN_WIDE = 92;
    private static final int MAX_WIDE = 150;
    private static final int COMPACT = 26;

    private static final int ACCENT = 0xFFE8A33D;
    private static final int TOGGLE = 12;

    /** Panel colours. Light copies the creative window, dark is for people who value their eyes. */
    private record Theme(int panel, int edgeLight, int edgeDark, int outline, int pickedFill, int pickedDark,
                         int pickedLight, int hover, int text, int textPicked, int textEmpty, int count,
                         int countPicked, int track, int thumb, boolean shadowPicked) {}

    private static final Theme LIGHT = new Theme(0xFFC6C6C6, 0xFFFFFFFF, 0xFF555555, 0xFF000000, 0xFF8B8B8B,
        0xFF373737, 0xFFFFFFFF, 0x40FFFFFF, 0xFF404040, 0xFFFFFFFF, 0xFF8A8A8A, 0xFF6E6E6E, 0xFFE0E0E0,
        0xFF8B8B8B, 0xFFFFFFFF, true);
    private static final Theme DARK = new Theme(0xFF2A2A2E, 0xFF45454B, 0xFF151517, 0xFF000000, 0xFF19191C,
        0xFF0A0A0B, 0xFF4A4A50, 0x24FFFFFF, 0xFFDCDCDC, 0xFFFFFFFF, 0xFF6A6A70, 0xFF9A9AA0, 0xFFE8A33D,
        0xFF19191C, 0xFF6A6A72, false);

    private static boolean dark() {
        return com.koper.koper_lib.fullpack.config.FullpackConfig.get().creativePanelDark;
    }

    private static Theme theme() {
        return dark() ? DARK : LIGHT;
    }

    // picked sub-tab and search text per tab, kept while the game runs. absent = All / no search
    private static final Map<CreativeModeTab, String> PICKED = new HashMap<>();
    private static final Map<CreativeModeTab, String> QUERY = new HashMap<>();
    private static final Map<String, String> MOD_NAMES = new HashMap<>();
    private static State current;

    private CreativeSubTabsClient() {}

    /** One visible panel row, in GUI coordinates; for tests and tools that click through the panel. */
    public record Row(String id, String name, int count, double centerX, double centerY) {}

    /** The rows of the open creative screen's panel, empty when it shows none. */
    public static List<Row> visibleRows() {
        State state = current;
        return state == null ? List.of() : state.rows();
    }

    /** The search box of the open panel, null when it shows none. */
    public static EditBox searchBox() {
        State state = current;
        return state == null || !state.shown() || state.compact ? null : state.box;
    }

    /** Centre of the light/dark button in GUI coordinates, null when the panel shows none. */
    public static double[] themeToggleCenter() {
        State state = current;
        if (state == null || !state.shown() || state.compact) return null;
        return new double[] {state.toggleX() + TOGGLE / 2.0, state.y + PAD + SEARCH_H / 2.0};
    }

    /** Centre of the wheel button in GUI coordinates, null when the panel shows none. */
    public static double[] wheelButtonCenter() {
        State state = current;
        if (state == null || !state.shown() || state.compact) return null;
        return new double[] {state.wheelX() + TOGGLE / 2.0, state.y + PAD + SEARCH_H / 2.0};
    }

    /** One slice of the open wheel, in GUI coordinates; empty when the wheel is closed. */
    public record Slice(String id, String name, String mod, double centerX, double centerY) {}

    public static List<Slice> wheelSlices() {
        State state = current;
        return state == null || !state.wheel ? List.of() : state.slices();
    }

    public static boolean darkPanel() {
        return dark();
    }

    public static void register() {
        ScreenEvents.AFTER_INIT.register((client, screen, width, height) -> {
            if (!(screen instanceof CreativeModeInventoryScreen creative)) return;
            State state = new State(creative);
            current = state;
            ScreenEvents.afterTick(screen).register(ticked -> state.tick());
            ScreenEvents.afterBackground(screen).register((drawn, graphics, mouseX, mouseY, delta) -> state.render(graphics, mouseX, mouseY, delta));
            ScreenEvents.afterExtract(screen).register((drawn, graphics, mouseX, mouseY, delta) -> state.renderWheel(graphics, mouseX, mouseY));
            ScreenMouseEvents.allowMouseClick(screen).register((clicked, event) -> !state.click(event));
            ScreenMouseEvents.allowMouseRelease(screen).register((released, event) -> !state.swallowRelease());
            ScreenMouseEvents.allowMouseScroll(screen).register((scrolled, x, y, h, v) -> !state.scroll(x, y, v));
            ScreenKeyboardEvents.allowKeyPress(screen).register((pressed, event) -> !state.key(event));
            ScreenKeyboardEvents.allowCharType(screen).register((typed, event) -> !state.typed(event));
            ScreenEvents.remove(screen).register(removed -> { if (current == state) current = null; });
        });
    }

    private static final class State {
        private final CreativeModeInventoryScreen screen;
        private final EditBox box;

        private CreativeModeTab tab;
        private int generation = -1;
        private int tabSize = -1;
        private List<String> ids = List.of();
        private List<String> names = List.of();
        private List<ItemStack> icons = List.of();
        private List<List<ItemStack>> contents = List.of();
        private final Map<ItemStack, String> searchText = new IdentityHashMap<>();

        private String filteredFor;
        private List<ItemStack> wanted = List.of();
        private int[] counts = new int[0];

        private boolean compact;
        private int x, y, w, h, listTop, visibleRows, scroll;
        private boolean releaseSwallowed;
        // the radial picker is open
        private boolean wheel;

        State(CreativeModeInventoryScreen screen) {
            this.screen = screen;
            Font font = Minecraft.getInstance().font;
            this.box = new EditBox(font, 0, 0, 80, SEARCH_H, Component.literal("Search"));
            box.setMaxLength(64);
            box.setHint(Component.literal("Search...").withStyle(EditBox.SEARCH_HINT_STYLE));
            box.setCanLoseFocus(true);
            box.setResponder(text -> {
                if (tab == null) return;
                if (text.isEmpty()) QUERY.remove(tab); else QUERY.put(tab, text);
                scroll = 0;
            });
        }

        boolean shown() {
            return !ids.isEmpty();
        }

        // ---- model ----

        void tick() {
            CreativeModeTab selected = ((FabricCreativeModeInventoryScreen)(Object)screen).getSelectedTab();
            if (selected != null && selected.getType() != CreativeModeTab.Type.CATEGORY) selected = null;
            int size = selected == null ? -1 : selected.getDisplayItems().size();
            if (selected != tab || generation != CreativeTabRegistry.generation() || size != tabSize) rebuild(selected, size);
            if (!shown()) return;
            refilter();
            // the screen refills the grid with the whole tab whenever it rebuilds tab contents
            var items = screen.getMenu().items;
            if (!sameItems(items, wanted)) {
                items.clear();
                items.addAll(wanted);
                screen.getMenu().scrollTo(0f);
                ((CreativeScrollAccessor)screen).koperlib$setScrollOffs(0f);
            }
        }

        private void rebuild(CreativeModeTab selected, int size) {
            boolean sameTab = selected == tab;
            tab = selected;
            tabSize = size;
            generation = CreativeTabRegistry.generation();
            searchText.clear();
            filteredFor = null;
            ids = List.of();
            wheel = false;
            if (!sameTab) { scroll = 0; box.setFocused(false); }
            if (tab == null) return;
            List<CreativeTabRegistry.SubTab> subs = CreativeTabRegistry.subTabsOf(tab);
            if (subs.isEmpty()) return;
            List<String> newIds = new ArrayList<>();
            List<String> newNames = new ArrayList<>();
            List<ItemStack> newIcons = new ArrayList<>();
            List<List<ItemStack>> newContents = new ArrayList<>();
            newIds.add(null);
            newNames.add("All");
            newIcons.add(tab.getIconItem());
            newContents.add(List.copyOf(tab.getDisplayItems()));
            for (CreativeTabRegistry.SubTab sub : subs) {
                newIds.add(sub.id());
                newNames.add(sub.name());
                newIcons.add(sub.icon());
                newContents.add(sub.items());
            }
            String picked = PICKED.get(tab);
            if (picked != null && !newIds.contains(picked)) PICKED.remove(tab);
            ids = newIds;
            names = newNames;
            icons = newIcons;
            contents = newContents;
            String query = QUERY.getOrDefault(tab, "");
            if (!box.getValue().equals(query)) box.setValue(query);
            layout();
        }

        private void layout() {
            Font font = Minecraft.getInstance().font;
            int widest = 0;
            for (int i = 0; i < names.size(); i++)
                widest = Math.max(widest, font.width(names.get(i)) + font.width(String.valueOf(contents.get(i).size())));
            int wide = Math.clamp(PAD * 2 + 18 + widest + 10, MIN_WIDE, MAX_WIDE);
            int left = (screen.width - 195) / 2;
            // squeeze before giving up on names: long ones get cut and show whole as a tooltip
            wide = Math.min(wide, left - GAP - 2);
            compact = wide < MIN_WIDE;
            w = compact ? COMPACT : wide;
            x = Math.max(2, left - GAP - w);
            int header = compact ? 0 : SEARCH_H + PAD;
            int room = screen.height - 8 - PAD * 2 - header;
            visibleRows = Math.max(1, Math.min(ids.size(), room / ROW));
            h = PAD * 2 + header + visibleRows * ROW;
            int windowTop = (screen.height - 136) / 2;
            y = Math.max(4, Math.min(windowTop, screen.height - 4 - h));
            listTop = y + PAD + header;
            box.setX(x + PAD);
            box.setY(y + PAD);
            box.setWidth(w - PAD * 2 - (compact ? 0 : (TOGGLE + 2) * 2));
            scroll = Math.clamp(scroll, 0, Math.max(0, ids.size() - visibleRows));
        }

        private void refilter() {
            String query = compact ? "" : QUERY.getOrDefault(tab, "").trim().toLowerCase(Locale.ROOT);
            String picked = PICKED.get(tab);
            String key = picked + "\n" + query;
            if (key.equals(filteredFor)) return;
            filteredFor = key;
            String[] tokens = query.isEmpty() ? new String[0] : query.split("\\s+");
            counts = new int[ids.size()];
            wanted = List.of();
            for (int i = 0; i < ids.size(); i++) {
                List<ItemStack> passed = new ArrayList<>();
                for (ItemStack stack : contents.get(i)) if (matches(stack, tokens)) passed.add(stack);
                counts[i] = passed.size();
                if (Objects.equals(ids.get(i), picked)) wanted = passed;
            }
        }

        private boolean matches(ItemStack stack, String[] tokens) {
            for (String token : tokens) {
                if (token.startsWith("@") && token.length() > 1) {
                    String mod = CreativeTabsAPI.namespace(stack);
                    String rest = token.substring(1);
                    if (!mod.startsWith(rest) && !modName(mod).contains(rest)) return false;
                } else if (token.startsWith("#") && token.length() > 1) {
                    String rest = token.substring(1);
                    if (stack.typeHolder().tags().noneMatch(tag -> tag.location().toString().contains(rest))) return false;
                } else if (!text(stack).contains(token)) {
                    return false;
                }
            }
            return true;
        }

        private String text(ItemStack stack) {
            return searchText.computeIfAbsent(stack, s -> {
                StringBuilder out = new StringBuilder(s.getHoverName().getString()).append(' ')
                    .append(BuiltInRegistries.ITEM.getKey(s.getItem()));
                for (CreativeTabsAPI.SearchTerms provider : CreativeTabsAPI.searchTermProviders()) {
                    try {
                        var terms = provider.terms(s);
                        if (terms != null) for (String term : terms) out.append(' ').append(term);
                    } catch (RuntimeException ignored) {
                        // somebody's search hook exploded mid-keystroke. not my item, not my problem
                    }
                }
                return out.toString().toLowerCase(Locale.ROOT);
            });
        }

        // ---- drawing ----

        void render(GuiGraphicsExtractor g, int mouseX, int mouseY, float delta) {
            if (!shown()) return;
            Font font = Minecraft.getInstance().font;
            Theme t = theme();
            panel(g, t, x, y, w, h);
            if (!compact) {
                box.extractRenderState(g, mouseX, mouseY, delta);
                toggle(g, t, font, mouseX, mouseY);
                wheelButton(g, t, font, mouseX, mouseY);
            }
            String picked = PICKED.get(tab);
            boolean searching = !compact && !QUERY.getOrDefault(tab, "").isBlank();
            int end = Math.min(ids.size(), scroll + visibleRows);
            int rowW = w - PAD * 2 - (ids.size() > visibleRows ? 4 : 0);
            for (int i = scroll; i < end; i++) {
                int rx = x + PAD, ry = listTop + (i - scroll) * ROW;
                boolean on = Objects.equals(ids.get(i), picked);
                boolean hover = mouseX >= rx && mouseX < rx + rowW && mouseY >= ry && mouseY < ry + ROW;
                if (on) {
                    g.fill(rx, ry, rx + rowW, ry + ROW, t.pickedFill());
                    g.horizontalLine(rx, rx + rowW - 1, ry, t.pickedDark());
                    g.verticalLine(rx, ry, ry + ROW - 1, t.pickedDark());
                    g.horizontalLine(rx, rx + rowW - 1, ry + ROW - 1, t.pickedLight());
                    g.verticalLine(rx + rowW - 1, ry, ry + ROW - 1, t.pickedLight());
                    if (t == DARK) g.fill(rx + 1, ry + 1, rx + 3, ry + ROW - 1, ACCENT);
                } else if (hover) {
                    g.fill(rx, ry, rx + rowW, ry + ROW, t.hover());
                }
                g.item(icons.get(i), rx + 1, ry + 1);
                if (compact) {
                    if (hover) g.setTooltipForNextFrame(font, Component.literal(names.get(i) + " (" + counts[i] + ")"), mouseX, mouseY);
                    continue;
                }
                String count = String.valueOf(counts[i]);
                int countX = rx + rowW - 3 - font.width(count);
                int nameRoom = countX - (rx + 20) - 4;
                String name = names.get(i);
                String shownName = font.width(name) <= nameRoom ? name : font.plainSubstrByWidth(name, nameRoom - font.width("..")) + "..";
                boolean empty = searching && counts[i] == 0;
                int textY = ry + (ROW - 8) / 2;
                boolean shadow = on && t.shadowPicked();
                g.text(font, shownName, rx + 20, textY, on ? t.textPicked() : empty ? t.textEmpty() : t.text(), shadow);
                g.text(font, count, countX, textY, on ? t.countPicked() : t.count(), shadow);
                if (hover && !shownName.equals(name)) g.setTooltipForNextFrame(font, Component.literal(name), mouseX, mouseY);
            }
            if (ids.size() > visibleRows) {
                int trackX = x + w - PAD - 3, trackH = visibleRows * ROW;
                g.fill(trackX, listTop, trackX + 3, listTop + trackH, t.track());
                int thumbH = Math.max(8, trackH * visibleRows / ids.size());
                int thumbY = listTop + (trackH - thumbH) * scroll / Math.max(1, ids.size() - visibleRows);
                g.fill(trackX, thumbY, trackX + 3, thumbY + thumbH, t.thumb());
            }
        }

        // the same raised grey slab as the creative window, so the panel reads as part of it
        private static void panel(GuiGraphicsExtractor g, Theme t, int x, int y, int w, int h) {
            g.fill(x + 1, y, x + w - 1, y + h, t.outline());
            g.fill(x, y + 1, x + w, y + h - 1, t.outline());
            g.fill(x + 1, y + 1, x + w - 1, y + h - 1, t.panel());
            g.horizontalLine(x + 1, x + w - 3, y + 1, t.edgeLight());
            g.verticalLine(x + 1, y + 1, y + h - 3, t.edgeLight());
            g.horizontalLine(x + 2, x + w - 2, y + h - 2, t.edgeDark());
            g.verticalLine(x + w - 2, y + 2, y + h - 2, t.edgeDark());
        }

        private int toggleX() {
            return x + w - PAD - TOGGLE;
        }

        private boolean overToggle(double mx, double my) {
            return !compact && mx >= toggleX() && mx < toggleX() + TOGGLE && my >= y + PAD && my < y + PAD + SEARCH_H;
        }

        // moon in light mode, sun in dark: the button shows where it takes you
        private void toggle(GuiGraphicsExtractor g, Theme t, Font font, int mouseX, int mouseY) {
            int bx = toggleX(), by = y + PAD;
            boolean hover = overToggle(mouseX, mouseY);
            g.fill(bx, by, bx + TOGGLE, by + SEARCH_H, t == DARK ? 0xFF000000 : 0xFFA0A0A0);
            g.outline(bx, by, TOGGLE, SEARCH_H, hover ? 0xFFFFFFFF : t == DARK ? 0xFF4A4A50 : 0xFF555555);
            String glyph = t == DARK ? "\u2600" : "\u263D";
            g.text(font, glyph, bx + (TOGGLE - font.width(glyph) + 1) / 2, by + (SEARCH_H - 8) / 2,
                t == DARK ? ACCENT : 0xFF2A2A2E, false);
            if (hover) g.setTooltipForNextFrame(font, Component.literal(t == DARK ? "Light panel" : "Dark panel"), mouseX, mouseY);
        }

        private int wheelX() {
            return toggleX() - 2 - TOGGLE;
        }

        private boolean overWheelButton(double mx, double my) {
            return !compact && mx >= wheelX() && mx < wheelX() + TOGGLE && my >= y + PAD && my < y + PAD + SEARCH_H;
        }

        private void wheelButton(GuiGraphicsExtractor g, Theme t, Font font, int mouseX, int mouseY) {
            int bx = wheelX(), by = y + PAD;
            boolean hover = overWheelButton(mouseX, mouseY);
            g.fill(bx, by, bx + TOGGLE, by + SEARCH_H, t == DARK ? 0xFF000000 : 0xFFA0A0A0);
            g.outline(bx, by, TOGGLE, SEARCH_H, hover || wheel ? 0xFFFFFFFF : t == DARK ? 0xFF4A4A50 : 0xFF555555);
            String glyph = "\u2741";
            g.text(font, glyph, bx + (TOGGLE - font.width(glyph) + 1) / 2, by + (SEARCH_H - 8) / 2, ACCENT, false);
            if (hover) g.setTooltipForNextFrame(font, Component.literal("Sub-tab wheel"), mouseX, mouseY);
        }

        // ---- wheel ----

        private static final int WHEEL_TILE = 24;
        private static final int WHEEL_HOLE = 22;

        private double wheelCx() { return screen.width / 2.0; }
        private double wheelCy() { return screen.height / 2.0; }

        // ring radius: wide enough that the tiles do not touch, small enough to stay on screen
        private double wheelRadius() {
            double spread = ids.size() * (WHEEL_TILE + 10) / (2 * Math.PI);
            double room = Math.min(screen.width, screen.height) / 2.0 - WHEEL_TILE - 12;
            return Math.clamp(Math.max(spread, 56), 40, Math.max(40, room));
        }

        private double sliceAngle(int i) {
            return -Math.PI / 2 + i * 2 * Math.PI / ids.size();
        }

        // the slice under the mouse: by angle, anywhere past the hole in the middle
        private int wheelHover(double mx, double my) {
            double dx = mx - wheelCx(), dy = my - wheelCy();
            double dist = Math.sqrt(dx * dx + dy * dy);
            if (dist < WHEEL_HOLE || dist > wheelRadius() + WHEEL_TILE * 1.5 || ids.isEmpty()) return -1;
            double step = 2 * Math.PI / ids.size();
            double angle = Math.atan2(dy, dx) + Math.PI / 2;
            return Math.floorMod((int) Math.round(angle / step), ids.size());
        }

        // a sub-tab from another mod than the tab's: that mod's name, else null
        private String compatMod(int i) {
            String id = ids.get(i);
            if (id == null || tab == null) return null;
            var key = BuiltInRegistries.CREATIVE_MODE_TAB.getKey(tab);
            int colon = id.indexOf(':');
            String ns = colon < 0 ? id : id.substring(0, colon);
            if (key == null || ns.equals(key.getNamespace())) return null;
            String name = FabricLoader.getInstance().getModContainer(ns).map(mod -> mod.getMetadata().getName()).orElse(ns);
            return name;
        }

        List<Slice> slices() {
            List<Slice> out = new ArrayList<>();
            double r = wheelRadius();
            for (int i = 0; i < ids.size(); i++) {
                double a = sliceAngle(i);
                out.add(new Slice(ids.get(i), names.get(i), compatMod(i), wheelCx() + Math.cos(a) * r, wheelCy() + Math.sin(a) * r));
            }
            return out;
        }

        void renderWheel(GuiGraphicsExtractor g, int mouseX, int mouseY) {
            if (!wheel || !shown()) return;
            Font font = Minecraft.getInstance().font;
            Theme t = theme();
            // a stratum of its own, or the grid's items draw over the dimmed screen
            g.nextStratum();
            g.fill(0, 0, screen.width, screen.height, 0xA0000000);
            double cx = wheelCx(), cy = wheelCy(), r = wheelRadius();
            int hovered = wheelHover(mouseX, mouseY);
            String picked = PICKED.get(tab);
            // the ring: dots, lit along the hovered slice
            double step = 2 * Math.PI / ids.size();
            for (int d = 0; d < 120; d++) {
                double a = -Math.PI / 2 + d * 2 * Math.PI / 120;
                int owner = Math.floorMod((int) Math.round((a + Math.PI / 2) / step), ids.size());
                int px = (int) Math.round(cx + Math.cos(a) * r), py = (int) Math.round(cy + Math.sin(a) * r);
                g.fill(px - 1, py - 1, px + 1, py + 1, owner == hovered ? ACCENT : 0x80FFFFFF);
            }
            for (int i = 0; i < ids.size(); i++) {
                double a = sliceAngle(i);
                int tx = (int) Math.round(cx + Math.cos(a) * r) - WHEEL_TILE / 2;
                int ty = (int) Math.round(cy + Math.sin(a) * r) - WHEEL_TILE / 2;
                boolean on = Objects.equals(ids.get(i), picked);
                panel(g, t, tx, ty, WHEEL_TILE, WHEEL_TILE);
                if (on) g.fill(tx + 2, ty + 2, tx + WHEEL_TILE - 2, ty + WHEEL_TILE - 2, t.pickedFill());
                if (i == hovered) g.outline(tx - 1, ty - 1, WHEEL_TILE + 2, WHEEL_TILE + 2, ACCENT);
                g.item(icons.get(i), tx + (WHEEL_TILE - 16) / 2, ty + (WHEEL_TILE - 16) / 2);
                String mod = compatMod(i);
                if (mod != null) {
                    // compat sub-tab: a small mod tag under the tile
                    int mw = font.width(mod);
                    g.text(font, mod, tx + WHEEL_TILE / 2 - mw / 2, ty + WHEEL_TILE + 1, 0xFF9AD0FF, true);
                }
            }
            // the middle says what a click picks
            String title = hovered < 0 ? "Pick a sub-tab" : names.get(hovered);
            String sub = hovered < 0 ? "Esc closes" : (counts.length > hovered ? counts[hovered] : contents.get(hovered).size()) + " items";
            int tw = Math.max(font.width(title), font.width(sub)) + 10;
            int bx = (int) Math.round(cx) - tw / 2, by = (int) Math.round(cy) - 12;
            panel(g, t, bx, by, tw, 24);
            g.text(font, title, (int) Math.round(cx) - font.width(title) / 2, by + 3, hovered < 0 ? t.text() : ACCENT, t == DARK);
            g.text(font, sub, (int) Math.round(cx) - font.width(sub) / 2, by + 13, t.count(), false);
        }

        // ---- input ----

        private boolean inside(double mx, double my) {
            return mx >= x && mx < x + w && my >= y && my < y + h;
        }

        boolean click(net.minecraft.client.input.MouseButtonEvent event) {
            if (!shown()) return false;
            double mx = event.x(), my = event.y();
            if (wheel) {
                // an open wheel takes every click: a slice picks, anything else just closes it
                releaseSwallowed = true;
                int hovered = wheelHover(mx, my);
                wheel = false;
                if (hovered >= 0 && event.button() == InputConstants.MOUSE_BUTTON_LEFT) pick(hovered);
                return true;
            }
            if (!inside(mx, my)) {
                box.setFocused(false);
                return false;
            }
            releaseSwallowed = true;
            if (event.button() == InputConstants.MOUSE_BUTTON_MIDDLE || overWheelButton(mx, my)) {
                wheel = true;
                box.setFocused(false);
                AbstractWidget.playButtonClickSound(Minecraft.getInstance().getSoundManager());
                return true;
            }
            if (overToggle(mx, my)) {
                var config = com.koper.koper_lib.fullpack.config.FullpackConfig.get();
                config.creativePanelDark = !config.creativePanelDark;
                com.koper.koper_lib.fullpack.config.FullpackConfig.save();
                AbstractWidget.playButtonClickSound(Minecraft.getInstance().getSoundManager());
                box.setFocused(false);
                return true;
            }
            if (!compact && box.isMouseOver(mx, my)) {
                if (event.button() == InputConstants.MOUSE_BUTTON_RIGHT) box.setValue("");
                box.mouseClicked(event, false);
                box.setFocused(true);
                return true;
            }
            box.setFocused(false);
            int row = (int)Math.floor((my - listTop) / ROW);
            if (my >= listTop && row >= 0 && row < visibleRows && scroll + row < ids.size()) pick(scroll + row);
            return true;
        }

        boolean swallowRelease() {
            boolean swallow = releaseSwallowed;
            releaseSwallowed = false;
            return swallow;
        }

        private void pick(int index) {
            String id = ids.get(index);
            if (Objects.equals(id, PICKED.get(tab))) return;
            if (id == null) PICKED.remove(tab); else PICKED.put(tab, id);
            AbstractWidget.playButtonClickSound(Minecraft.getInstance().getSoundManager());
            CreativeTabsAPI.firePicked(tab, id);
        }

        boolean scroll(double mx, double my, double amount) {
            if (wheel) return true;
            if (!shown() || !inside(mx, my)) return false;
            int max = Math.max(0, ids.size() - visibleRows);
            scroll = Math.clamp(scroll - (int)Math.signum(amount), 0, max);
            return true;
        }

        boolean key(net.minecraft.client.input.KeyEvent event) {
            if (wheel && shown()) {
                // Escape closes the wheel, not the inventory; digits pick a slice (1 is All)
                int digit = event.key() - InputConstants.KEY_1;
                if (digit >= 0 && digit < Math.min(9, ids.size())) pick(digit);
                wheel = false;
                return true;
            }
            if (!shown() || compact) return false;
            if (box.isFocused()) {
                // a focused box eats everything, or typing "e" closes the inventory and "1" swaps the hotbar
                if (event.key() == InputConstants.KEY_ESCAPE || event.key() == InputConstants.KEY_RETURN) {
                    box.setFocused(false);
                    return true;
                }
                box.keyPressed(event);
                return true;
            }
            if (event.key() == InputConstants.KEY_F && event.hasControlDown()) {
                box.setFocused(true);
                return true;
            }
            return false;
        }

        boolean typed(net.minecraft.client.input.CharacterEvent event) {
            if (!shown() || compact || !box.isFocused()) return false;
            box.charTyped(event);
            return true;
        }

        List<Row> rows() {
            if (!shown()) return List.of();
            List<Row> out = new ArrayList<>();
            int end = Math.min(ids.size(), scroll + visibleRows);
            for (int i = scroll; i < end; i++)
                out.add(new Row(ids.get(i), names.get(i), counts.length > i ? counts[i] : contents.get(i).size(),
                    x + w / 2.0, listTop + (i - scroll) * ROW + ROW / 2.0));
            return out;
        }
    }

    private static String modName(String namespace) {
        return MOD_NAMES.computeIfAbsent(namespace, ns -> FabricLoader.getInstance().getModContainer(ns)
            .map(mod -> mod.getMetadata().getName().toLowerCase(Locale.ROOT)).orElse(ns));
    }

    private static boolean sameItems(List<ItemStack> shown, List<ItemStack> wanted) {
        if (shown.size() != wanted.size()) return false;
        for (int i = 0; i < shown.size(); i++)
            if (!ItemStack.isSameItemSameComponents(shown.get(i), wanted.get(i))) return false;
        return true;
    }
}

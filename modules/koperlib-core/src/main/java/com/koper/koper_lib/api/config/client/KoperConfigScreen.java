package com.koper.koper_lib.api.config.client;

import com.koper.koper_lib.api.config.KoperConfigOptions;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandRegistrationCallback;
import net.fabricmc.fabric.api.client.command.v2.ClientCommands;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.screen.v1.ScreenEvents;
import net.fabricmc.fabric.api.client.screen.v1.Screens;
import net.minecraft.ChatFormatting;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.AbstractWidget;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.ContainerObjectSelectionList;
import net.minecraft.client.gui.components.CycleButton;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.components.events.GuiEventListener;
import net.minecraft.client.gui.narration.NarratableEntry;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.screens.options.OptionsScreen;
import net.minecraft.network.chat.CommonComponents;
import net.minecraft.network.chat.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.function.Function;
import java.util.function.Supplier;

// every option of one or more configs in a list: label, control, reset, with a search box on top
public final class KoperConfigScreen extends Screen {
    public record Page(String label, Function<Screen, Screen> open) {}

    private static final int CONTROL = 110, RESET = 44, ROW = 24;
    private static Supplier<Screen> wanted;
    private static boolean ticking;

    private final Screen parent;
    private final List<KoperConfigOptions<?>> configs;
    private final Page page;
    private final List<Row> rows = new ArrayList<>();
    private Rows list;
    private EditBox search;
    private boolean sure;

    // page = one more screen with a button at the bottom, null = none
    public KoperConfigScreen(Screen parent, String title, Page page, KoperConfigOptions<?>... configs) {
        super(Component.literal(title));
        this.parent = parent;
        this.page = page;
        this.configs = List.of(configs);
    }

    private static int leftOffers, rightOffers;

    // a button on the options screen and a client command, both open the same screen
    public static void offer(String label, boolean left, String command, Function<Screen, Screen> open) {
        // each side stacks its buttons, so Kender and Khysics don't sit on top of each other
        int slot = left ? leftOffers++ : rightOffers++;
        ScreenEvents.AFTER_INIT.register((client, screen, width, height) -> {
            if (!(screen instanceof OptionsScreen)) return;
            int w = left ? 110 : 80;
            Screens.getWidgets(screen).add(Button.builder(Component.literal(label), button -> client.gui.setScreen(open.apply(screen)))
                .bounds(left ? 6 : width - 6 - w, 6 + slot * 24, w, 20).build());
        });
        ClientCommandRegistrationCallback.EVENT.register((dispatcher, access) -> dispatcher.register(
            ClientCommands.literal(command).executes(context -> {
                // the chat closes itself after this and would close the screen with it
                wanted = () -> open.apply(null);
                return 1;
            })));
        if (ticking) return;
        ticking = true;
        ClientTickEvents.END_CLIENT_TICK.register(client -> {
            if (wanted == null || client.gui.screen() != null) return;
            var screen = wanted.get();
            wanted = null;
            client.gui.setScreen(screen);
        });
    }

    private static boolean remote() {
        var client = Minecraft.getInstance();
        return client.level != null && !client.hasSingleplayerServer();
    }

    @Override
    protected void init() {
        rows.clear();
        for (var config : configs) for (var option : config.all()) rows.add(new OptionRow(option));
        String typed = search == null ? "" : search.getValue();
        int boxWidth = Math.min(200, width - 20);
        search = new EditBox(font, (width - boxWidth) / 2, 22, boxWidth, 16, Component.literal("Search"));
        search.setHint(Component.literal("Search...").withStyle(EditBox.SEARCH_HINT_STYLE));
        search.setValue(typed);
        search.setResponder(text -> refill());
        list = addRenderableWidget(new Rows());
        addRenderableWidget(search);
        int buttons = page == null ? 2 : 3, w = Math.min(120, (width - 12) / buttons - 6), x = (width - buttons * (w + 6) + 6) / 2;
        addRenderableWidget(Button.builder(Component.literal("Reset all"), button -> {
            if (!sure) {
                sure = true;
                button.setMessage(Component.literal("Really reset all?").withStyle(ChatFormatting.RED));
                return;
            }
            for (Row row : rows) if (row instanceof OptionRow option && option.option.locked() == null && !option.option.isInitial()) option.option.set(option.option.initial());
            sure = false;
            rebuildWidgets();
        }).bounds(x, height - 25, w, 20).build());
        x += w + 6;
        if (page != null) {
            addRenderableWidget(Button.builder(Component.literal(page.label), button -> minecraft.gui.setScreen(page.open.apply(this)))
                .bounds(x, height - 25, w, 20).build());
            x += w + 6;
        }
        addRenderableWidget(Button.builder(CommonComponents.GUI_DONE, button -> onClose()).bounds(x, height - 25, w, 20).build());
        refill();
    }

    private void refill() {
        String wanted = search.getValue().trim().toLowerCase(Locale.ROOT);
        var shown = new ArrayList<Row>();
        String group = null;
        for (Row row : rows) {
            var option = ((OptionRow) row).option;
            String text = option.group + " " + option.label + " " + option.name + " " + option.help;
            if (!wanted.isEmpty() && !text.toLowerCase(Locale.ROOT).contains(wanted)) continue;
            if (!option.group.equals(group)) shown.add(new Heading(option.group));
            group = option.group;
            shown.add(row);
        }
        list.replaceEntries(shown);
        list.setScrollAmount(0);
    }

    @Override
    public void onClose() {
        minecraft.gui.setScreen(parent);
    }

    @Override
    public void extractRenderState(GuiGraphicsExtractor graphics, int mouseX, int mouseY, float a) {
        super.extractRenderState(graphics, mouseX, mouseY, a);
        graphics.centeredText(font, title, width / 2, 8, 0xFFFFFFFF);
        if (list.children().isEmpty())
            graphics.centeredText(font, Component.literal("No option matches."), width / 2, height / 2, 0xFFA0A0A0);
    }

    // the control of an option by its config name, for tests
    public AbstractWidget control(String name) {
        for (Row row : rows) if (row instanceof OptionRow option && option.option.name.equals(name)) return option.control;
        throw new IllegalArgumentException("no option " + name);
    }

    public Button reset(String name) {
        for (Row row : rows) if (row instanceof OptionRow option && option.option.name.equals(name)) return option.reset;
        throw new IllegalArgumentException("no option " + name);
    }

    public void search(String text) { search.setValue(text); }

    private final class Rows extends ContainerObjectSelectionList<Row> {
        Rows() {
            super(KoperConfigScreen.this.minecraft, KoperConfigScreen.this.width, KoperConfigScreen.this.height - 44 - 30, 44, ROW);
        }

        @Override
        public int getRowWidth() { return Math.min(440, width - 24); }

        @Override
        protected int scrollBarX() { return Math.min(width - 6, getRowRight() + 6); }
    }

    private abstract static class Row extends ContainerObjectSelectionList.Entry<Row> {}

    private final class Heading extends Row {
        private final Component name;

        Heading(String name) { this.name = Component.literal(name).withStyle(ChatFormatting.BOLD, ChatFormatting.YELLOW); }

        @Override
        public void extractContent(GuiGraphicsExtractor graphics, int mouseX, int mouseY, boolean hovered, float a) {
            graphics.text(font, name, getContentX(), getContentYMiddle() - 1, -1);
        }

        @Override public List<? extends GuiEventListener> children() { return List.of(); }
        @Override public List<? extends NarratableEntry> narratables() { return List.of(); }
    }

    private final class OptionRow extends Row {
        private final KoperConfigOptions<?>.Option option;
        private final AbstractWidget control;
        private final Button reset;

        OptionRow(KoperConfigOptions<?>.Option option) {
            this.option = option;
            Component label = Component.literal(option.label);
            control = switch (option.kind) {
                case TOGGLE -> CycleButton.onOffBuilder((Boolean) option.get()).displayOnlyValue()
                    .create(0, 0, CONTROL, 20, label, (button, value) -> option.set(value));
                case CHOICE -> {
                    var values = new ArrayList<>(option.choices);
                    String now = String.valueOf(option.get());
                    // whatever the file says stays selectable
                    if (!values.contains(now)) values.add(now);
                    yield CycleButton.<String>builder(Component::literal, now).withValues(values).displayOnlyValue()
                        .create(0, 0, CONTROL, 20, label, (button, value) -> option.set(value));
                }
                case NUMBER -> {
                    var box = new EditBox(font, 0, 0, CONTROL - 4, 18, label);
                    box.setMaxLength(16);
                    box.setValue(option.show(option.get()));
                    box.setResponder(text -> {
                        Object value = option.parse(text);
                        box.setTextColor(value == null ? 0xFFFF5555 : EditBox.DEFAULT_TEXT_COLOR);
                        if (value != null && !value.equals(option.get())) option.set(value);
                    });
                    yield box;
                }
            };
            reset = Button.builder(Component.literal("Reset"), button -> {
                option.set(option.initial());
                showValue();
            }).bounds(0, 0, RESET, 20).build();
        }

        @SuppressWarnings("unchecked")
        private void showValue() {
            if (control instanceof EditBox box) box.setValue(option.show(option.get()));
            else ((CycleButton<Object>) control).setValue(option.get());
        }

        private List<Component> tooltip(String locked) {
            var lines = new ArrayList<Component>();
            lines.add(Component.literal(option.label).withStyle(ChatFormatting.YELLOW));
            lines.add(Component.literal(option.help));
            if (option.kind == KoperConfigOptions.Kind.NUMBER) lines.add(Component.literal("Takes " + option.range() + ".").withStyle(ChatFormatting.GRAY));
            lines.add(Component.literal("Default: " + option.show(option.initial()) + ".  " + option.name).withStyle(ChatFormatting.GRAY));
            if (option.whenNote() != null) lines.add(Component.literal(option.whenNote()).withStyle(ChatFormatting.AQUA));
            if (locked != null) lines.add(Component.literal(locked).withStyle(ChatFormatting.RED));
            else if (option.hostOnly() && remote())
                lines.add(Component.literal("Only counts in worlds this game hosts, this server has its own.").withStyle(ChatFormatting.GOLD));
            return lines;
        }

        @Override
        public void extractContent(GuiGraphicsExtractor graphics, int mouseX, int mouseY, boolean hovered, float a) {
            String locked = option.locked();
            int y = getContentY(), right = getContentRight(), resetX = right - RESET, controlX = resetX - 6 - CONTROL;
            control.active = locked == null;
            reset.active = locked == null && !option.isInitial();
            control.setPosition(control instanceof EditBox ? controlX + 2 : controlX, control instanceof EditBox ? y + 1 : y);
            reset.setPosition(resetX, y);
            control.extractRenderState(graphics, mouseX, mouseY, a);
            reset.extractRenderState(graphics, mouseX, mouseY, a);
            boolean dim = locked != null || option.hostOnly() && remote();
            graphics.text(font, font.plainSubstrByWidth(option.label, controlX - getContentX() - 6), getContentX(), getContentYMiddle() - 4, dim ? 0xFF909090 : -1);
            if (hovered && mouseX < controlX && list.isMouseOver(mouseX, mouseY)) {
                var lines = new ArrayList<net.minecraft.util.FormattedCharSequence>();
                for (Component line : tooltip(locked)) lines.addAll(font.split(line, 230));
                graphics.setTooltipForNextFrame(lines, mouseX, mouseY);
            }
        }

        @Override public List<? extends GuiEventListener> children() { return List.of(control, reset); }
        @Override public List<? extends NarratableEntry> narratables() { return List.of(control, reset); }
    }
}

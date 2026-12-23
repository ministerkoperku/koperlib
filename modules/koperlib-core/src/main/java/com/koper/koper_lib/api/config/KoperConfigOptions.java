package com.koper.koper_lib.api.config;

import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.function.Supplier;

// the options of one config class, for KoperConfigScreen. no client classes here, so a test can check that
// every field of a config has its row
public final class KoperConfigOptions<T> {
    public enum Kind { TOGGLE, NUMBER, CHOICE }

    // what it takes for a new value to count
    public static final String NOW = null;
    public static final String RESTART = "Applies after a restart of the game.";
    public static final String WORLD = "Applies to worlds opened after the change.";

    public final class Option {
        public final String group, name, label, help;
        public final Kind kind;
        public final double min, max;
        public final List<String> choices;
        private final Field field;
        private boolean host;
        private String when;
        private Runnable after = () -> {};
        private Supplier<String> lock = () -> null;

        private Option(String group, String name, String label, Kind kind, double min, double max, List<String> choices, String help) {
            this.group = group;
            this.name = name;
            this.label = label;
            this.kind = kind;
            this.min = min;
            this.max = max;
            this.choices = choices;
            this.help = help;
            try {
                field = type.getDeclaredField(name);
                field.setAccessible(true);
            } catch (NoSuchFieldException e) {
                throw new IllegalArgumentException(type.getName() + " has no option " + name, e);
            }
        }

        // only counts on the machine that runs the world
        public Option host() { host = true; return this; }
        public Option when(String note) { when = note; return this; }
        // runs after the value is in the config and the file is saved
        public Option after(Runnable hook) { after = hook; return this; }
        // a reason the row cannot be changed right now, null = it can
        public Option lockedBy(Supplier<String> reason) { lock = reason; return this; }

        public boolean hostOnly() { return host; }
        public String whenNote() { return when; }
        public String locked() { return lock.get(); }
        public boolean whole() { return field.getType() == int.class; }
        public Object get() { return read(config.get()); }
        public Object initial() { return read(defaults.get()); }
        public boolean isInitial() { return Objects.equals(get(), initial()); }

        private Object read(T from) {
            try {
                return field.get(from);
            } catch (IllegalAccessException e) {
                throw new IllegalStateException(e);
            }
        }

        public void set(Object value) {
            try {
                field.set(config.get(), value);
            } catch (IllegalAccessException e) {
                throw new IllegalStateException(e);
            }
            save.run();
            after.run();
        }

        // what a typed text means, null = not a value this option takes
        public Object parse(String text) {
            try {
                double value = Double.parseDouble(text.trim().replace(',', '.'));
                if (!(value >= min && value <= max) || whole() && value != Math.rint(value)) return null;
                if (whole()) return (int) value;
                return field.getType() == float.class ? (Object) (float) value : (Object) value;
            } catch (NumberFormatException e) {
                return null;
            }
        }

        public String show(Object value) {
            if (!(value instanceof Number number)) return String.valueOf(value);
            return number.doubleValue() == Math.rint(number.doubleValue()) ? String.valueOf(number.longValue()) : value.toString();
        }

        public String range() { return show(whole() ? (Object) (int) min : (Object) min) + " to " + show(whole() ? (Object) (int) max : (Object) max); }
    }

    private final Class<T> type;
    private final Supplier<T> config, defaults;
    private final Runnable save;
    private final List<Option> options = new ArrayList<>();
    private String group = "";

    public KoperConfigOptions(Class<T> type, Supplier<T> config, Supplier<T> defaults, Runnable save) {
        this.type = type;
        this.config = config;
        this.defaults = defaults;
        this.save = save;
    }

    public void group(String name) { group = name; }
    public Option toggle(String name, String label, String help) { return add(new Option(group, name, label, Kind.TOGGLE, 0, 0, List.of(), help)); }
    public Option number(String name, String label, double min, double max, String help) { return add(new Option(group, name, label, Kind.NUMBER, min, max, List.of(), help)); }
    public Option choice(String name, String label, List<String> choices, String help) { return add(new Option(group, name, label, Kind.CHOICE, 0, 0, List.copyOf(choices), help)); }

    private Option add(Option option) {
        options.add(option);
        return option;
    }

    public List<Option> all() { return List.copyOf(options); }

    public Option option(String name) {
        for (Option option : options) if (option.name.equals(name)) return option;
        throw new IllegalArgumentException("no option " + name);
    }

    // saved fields nobody gave a row, and that is a bug of whoever added the field
    public Set<String> missing(Set<String> left) {
        var missing = new LinkedHashSet<String>();
        for (Field f : type.getDeclaredFields())
            if (!Modifier.isStatic(f.getModifiers()) && !Modifier.isTransient(f.getModifiers()) && !left.contains(f.getName())) missing.add(f.getName());
        for (Option option : options) missing.remove(option.name);
        return missing;
    }
}

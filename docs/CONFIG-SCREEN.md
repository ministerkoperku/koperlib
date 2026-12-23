# Settings screens

Every Khysics option can be edited in the game. The config files in `config/koperlib/` keep their names and format, the screen writes the same JSON.

Kender settings open from the "Kender..." button on the vanilla Options screen or with `/kenderconfig`. Khysics settings open from the button on the vanilla Options screen, with the client command `/khysicsconfig`, or with "All settings..." on the quick screen under Video settings. The search box filters by name, group, config key or description. The tooltip of a row shows what it does, the accepted range, the default and the config key. A number out of range turns red and is not saved. Options of the simulation only count on the machine that hosts the world; on a remote server their rows are grey.

## A screen for another mod

`KoperConfigOptions` describes one config class and has no client classes in it. Each row is bound to a field by its name, so a wrong name fails at once, and `missing(...)` returns fields without a row for a unit test.

```java
var options = new KoperConfigOptions<>(MyConfig.class, MyConfig::get, MyConfig::new, MyConfig::save);
options.group("Engines");
options.toggle("smoke", "Engine smoke", "Draws smoke over a running engine.");
options.number("power", "Power", 0, 10, "Multiplies the torque of every engine.").host().after(MyConfig::apply);
options.choice("look", "Look", List.of("plain", "fancy"), "What the engine looks like.").when(KoperConfigOptions.RESTART);

KoperConfigScreen.offer("My mod...", true, "mymodconfig",
    parent -> new KoperConfigScreen(parent, "My mod settings", null, options));
```

`host()` marks an option that only counts where the world runs, `when(...)` adds a note about when a change applies, `after(...)` runs once the value is saved, `lockedBy(...)` returns the reason a row cannot be changed or `null`.

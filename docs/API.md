# KoperLib API: where to start

This page is the map. It says which module does what and which class to open first, and shows a few lines of each. The full detail lives in the linked guides.

The Java API is at beta stage. It is used every day by Mechanics Dream and Kopermod, so it is real and tested. It is not yet a separately versioned contract, though, and a class can still move or change between 0.x versions. Pin the KoperLib version you build against, and check the release notes when you update.

## Pick your modules

Players install three jars. You compile against the modules inside them, and only against the ones you use.

| You want to | Module | Fabric id | Player jar |
|---|---|---|---|
| Config files, settings screens, natives, block positions on moving bodies | `koperlib-core` | `koperlib_core` | KoperLib Core |
| Render settings, Create rendering | `koperlib-kender` | `koperlib_kender` | KoperLib Core |
| Multiblocks, workstations, companions, combat | `koperlib-specific` | `koperlib_specific` | KoperLib Core |
| Items, blocks, mobs and hooks from packs | `koperlib-fullpack` | `koperlib_fullpack` | Fullpack APIs |
| Models and animation | `koperlib-kodel` | `koperlib_kodel` | Fullpack APIs |
| Particles, beams, trails | `koperlib-effects` | `koperlib_effects` | Fullpack APIs |
| Moving block bodies, joints, forces | `koperlib-khysics` | `koperlib_khysics` | Khysics |

Gradle setup and module dependencies are in [Java addons](JAVA_ADDONS.md#java-from-a-real-mod) and [Modules](ECOSYSTEM.md).

## Content from code: `KoperLibAPI`

`com.koper.koper_lib.api.KoperLibAPI` (fullpack) is the front door for content. Look up what a pack registered, attach hooks that survive `/koperlib reload`, spawn things, switch packs on and off.

```java
KoperLibAPI.items().require("mypack:flame_sword");
KoperLibAPI.fullpack().addItemHook("mypack:flame_sword", "on_use", ctx -> InteractionResult.PASS);
KoperLibAPI.content().spawnEntity("mypack:frost_wolf", level, pos);
```

Two classes extend packs from Java:

- `KoperItemTypes.register(name, factory)` adds a new item `type` that pack JSON can use.
- `KoperCalls.register(id, handler)` adds a named operation that Lua reaches with `koper.calls` and JSON with the `call` action.

Dimensions and space travel go through `KoperTeleport` and `KoperSpace`. All of it is in [Java addons](JAVA_ADDONS.md). For Java that lives inside a pack and reloads with it, see [Java inside a pack](JAVA_ADDONS.md#java-inside-a-pack). Lua is in [Lua API](LUA_API.md).

## Physics: `KhysBody` and `KoperPhys`

`com.koper.koper_lib.physics.body.KhysBody` (khysics) is the part made for addons. Find the body a block stands on, then push it, spin it, or attach a pusher that runs on every physics step.

```java
KhysBody ship = KhysBody.at(level, helmPos).body();
ship.pusher((state, push) -> {
    push.cancelGravity();
    push.localForce(new Vector3d(0, 0, throttle * state.mass() * 4));
});
ship.stash().putString("mymod:name", "Boat");   // saved with the body
```

`KoperPhys` is the lower layer:

- `makeKontraktion(level, positions)` lifts world blocks into a new body.
- It also holds joints, merges and splits, and the conversions between world and body coordinates.

`KoperPhysicsEvents` tells you when bodies are made, changed, merged, split, restored or returned to the world.

Two traps catch everyone once:

- A pusher runs on the physics thread. It must not touch the level or entities.
- A block on a body gets a `pos` about 20 million blocks out, which is its place on the body's grid. `KoperPhysicalPos.worldCenter(level, pos)` (core) gives where it really stands.

The rest is in [Khysics](KHYSICS.md#from-java-the-vehicle-toolkit). For recording what a body did, use [Khysics diagnostics](KHYSICS-DIAGNOSTICS.md).

## Models: `KodelBook`

`com.koper.koper_lib.kodel.KodelBook` (kodel) loads `.kodel` files by bare name from any enabled pack.

```java
KodelBook.Entry trex = KodelBook.get("kopertrex");
```

Most model use needs no Java. A block, item, mob or armour piece names its model in JSON, and Kodel draws it. `KodelLiveValues.register(name, source)` feeds a smooth number to an animated block, for example a wheel's spin, so it doesn't step at the 20 Hz server rate. Texture rules, animation, hitboxes and anchors are in [Kodel](KODEL.md).

## Effects: `KfxApi`

`com.koper.koper_lib.kfx.KfxApi` (effects) builds and plays effect graphs.

```java
KfxApi.declareGraph(KfxApi.graph("mymod:spark")./* nodes */build());
KfxHandle h = KfxApi.play(level, request);   // live handle: move it, stop it
```

Graphs can also be JSON or Lua. See [KFX](KFX_PARTICLE_ENGINE.md).

## Settings screens: `KoperConfigOptions`

Any mod can get the same searchable settings screen that Khysics and Kender use. Describe the rows, then offer the screen.

```java
var options = new KoperConfigOptions<>(MyConfig.class, MyConfig::get, MyConfig::new, MyConfig::save);
options.toggle("smoke", "Engine smoke", "Draws smoke over a running engine.");
KoperConfigScreen.offer("My mod...", true, "mymodconfig",
    parent -> new KoperConfigScreen(parent, "My mod settings", null, options));
```

This adds a button on the vanilla Options screen and the command `/mymodconfig`. See [Settings screens](CONFIG-SCREEN.md).

## Rendering and Create

`KenderConfig` (kender) holds the render settings players change in `/kenderconfig`. With Create Fly installed, Kender can draw Create's moving parts itself (`createRender`: `auto`, `kender`, `flywheel`, `off`). This lives in Core, so a mod doesn't need Khysics for it. See [Kender](KENDER.md#create).

## Rules that apply everywhere

- Compile against modules and declare them in `fabric.mod.json`. Don't ship KoperLib classes inside your jar.
- Optional integrations should be looked up by name (`FabricLoader.isModLoaded`, reflection) so your mod still loads without them. Mechanics Dream does this for Mana Lib.
- Natives exist for Linux and Windows on x86_64 only.
- Report API gaps as issues. Several current hooks exist because a mod needed them.

# KoperLib documentation

KoperLib provides content packs, scripting, models, effects and physics for Minecraft Fabric. These guides describe the current 26.3 source and the limits of each feature.

## Start here

* [Fullpack guide](KOPERLIB.md): requirements, a first pack, content types, reload behavior and troubleshooting.
* [Modules](ECOSYSTEM.md): the three release jars and which module an addon depends on.
* [Building from source](BUILDING.md): Java, Rust, native packaging and verification.
* [API map](API.md): which module and class to start from when writing a mod on KoperLib.

## Authoring reference

| Guide | Covers |
|---|---|
| [Lua API](LUA_API.md) | Handlers, object methods, world operations and persistent state |
| [Lua API reference](LUA_API_REFERENCE.md) | Generated list of every Lua function with its stability tier |
| [Java addons](JAVA_ADDONS.md) | Pack Java, Fabric addons, existing extension points and module dependencies |
| [KUI](KUI.md) | JSON menus, texture menus, containers, recipes and HUD |
| [Kodel](KODEL.md) | Models on blocks, mobs, armour, items and the player; animation, hitboxes, anchors, converters and native sampling |
| [Bedrock addons](BEDROCK.md) | Addon installation, conversion, resource packs and script compatibility |
| [KFX](KFX_PARTICLE_ENGINE.md) | Composable effect graphs, handles, anchors, controllers and render budgets |
| [Legacy KFX](KFX_LEGACY.md) | Existing definition/program APIs retained for compatibility |
| [Khysics](KHYSICS.md) | Moving grids, forces, joints, body APIs, persistence and local interactions |
| [Khysics diagnostics](KHYSICS-DIAGNOSTICS.md) | Bounded addon traces, seeded moving-machine probes and client/video evidence |
| [Settings screens](CONFIG-SCREEN.md) | In-game editing of every Khysics option, and a settings screen for another mod |
| [Elpe](ELPE.md) | Point physics, rubble and the alternative Khysics backend |
| [Kender](KENDER.md) | Render paths, configuration, lighting and shader limitations |
| [GreenMarine moving geometry](GREENMARINE-MOVING-GEOMETRY.md) | Optional ray geometry for data-driven pieces on moving bodies |

Kodel is the model system; the KGecko module was removed and its pack json keys are read by Kodel. The current Java extension surface is documented, but a separately versioned stable API is future work.

Known gaps at release are listed on each part's page: [Core](core/README.md#known-limitations), [Fullpack APIs](fullpack-apis/README.md#known-limitations), [Khysics](khysics/README.md#known-limitations).

*Claude AI used for documentation.*

<div align="center">

![KoperLib Fullpack APIs banner](../../branding/banners/koperlib-fullpack-apis.gif)

**Make Minecraft content without writing a whole mod.**

![Minecraft 26.3](https://img.shields.io/badge/Minecraft-26.3-62B47A?style=flat-square)
![Fabric](https://img.shields.io/badge/loader-Fabric-DBD0B4?style=flat-square)
![Status](https://img.shields.io/badge/status-open%20beta-E8A33D?style=flat-square)
![License](https://img.shields.io/badge/license-LGPL--3.0-4A6FA5?style=flat-square)
![Requires](https://img.shields.io/badge/requires-KoperLib%20Core-3B4A6B?style=flat-square)

</div>

A fullpack is a folder of JSON files, with Lua or Java where you need behaviour. KoperLib turns it into real items, blocks, mobs, recipes, menus and quests.

| One JSON file, then `/koperlib reload` | Edited: name, texture, damage |
|---|---|
| ![A sword written in demo_sword.json shows up in its own creative tab](../../branding/media/fullpack-reload-before.jpg) | ![The same sword after editing the JSON and reloading: new name, netherite texture, 15 attack damage](../../branding/media/fullpack-reload-after.jpg) |

![Writing demo_sword.json, typing /koperlib reload, and the sword appearing and then changing in game](../../branding/media/fullpack-reload.webp)

*The whole pack here is the JSON on the left, dropped into `koperlib/jsons/items/` (plus a three-line file for the tab). No restart: `/koperlib reload` adds the item and its tab, and a second reload picks up the new name, texture and damage.*

## What's inside

* **Fullpack** handles content as data. Drop a pack into `koperlib/fullpacks/`, run `/koperlib reload`, and changes show up without a restart. Bedrock addons can be converted into fullpacks.
* **Kodel** is the model format. Export from Blockbench and the same model works on a block, a mob, armour, an item or the player, with animations, hitboxes that follow the bones, and attachment points. Bedrock geometry and animations import too.
* **KFX** is for effects: particles, beams, trails, decals and lights, built from small pieces you combine.

| Kodel | KFX |
|---|---|
| ![A Mechanics Dream workbot idling, then crafting with its arms](../../branding/media/kodel-workbot.webp) | ![A thruster firing its jet at three power levels](../../branding/media/kfx-thruster.webp) |

*From Mechanics Dream. Left: the workbot is one Kodel model, and its block states pick the clip (`"animation": "idle"`, `"clips": {"lit": "craft"}`). Right: the thruster's jet is a KFX graph on the nozzle, with power as an input that makes it longer and brighter.*

## A first pack

A pack is a folder or ZIP in `<game directory>/koperlib/fullpacks/` with a `pack.kopermeta` manifest. The [five minute fullpack](../KOPERLIB.md#five-minute-fullpack) builds a working item from two files.

## Requirements

* [KoperLib Core](../core/README.md)
* Minecraft 26.3, Java 25, Fabric Loader 0.19.5 or newer, Fabric API
* Same platforms as KoperLib Core
* Works with or without [KoperLib Khysics](../khysics/README.md); with it, physics shapes can come from Kodel models

## Known limitations

* Content you delete from a pack stays registered until the next restart. Replacing a native library also needs a restart. See [reload or restart](../KOPERLIB.md#reload-or-restart).
* The Java API is not separately versioned yet. Pin the KoperLib version you build against.
* The full list is in the guide's [known limits](../KOPERLIB.md#known-limits).

The pack format, Kodel and KFX are used every day by Mechanics Dream, so they get a lot of real use.

## Guides

| Guide | Covers |
|---|---|
| [Fullpack guide](../KOPERLIB.md) | Pack layout, content types, reloads, commands, config |
| [Lua API](../LUA_API.md) | Handlers, object methods, world operations, persistent state |
| [Java addons](../JAVA_ADDONS.md) | Pack Java and Fabric addons |
| [KUI](../KUI.md) | Menus, containers, recipes and HUD in JSON |
| [Kodel](../KODEL.md) | Models, animation, hitboxes, anchors, converters |
| [KFX](../KFX_PARTICLE_ENGINE.md) | Effect graphs, anchors and render budgets |
| [Bedrock addons](../BEDROCK.md) | Installing and converting addons |

The idea comes from JSON Things and other data-driven content mods, taken a few steps further.

## About

KoperLib is made by Koper with help from AI coding tools (Claude, ChatGPT/Codex). A person does the design, the in-game testing and the release decisions; the project is not vibe coded. More in the [main README](../../README.md).

Questions and bug reports: [Discord](https://discord.gg/AMFGEJ7JAG) or the issue tracker. License: LGPL-3.0-only. Packs and mods that depend on KoperLib can use any license.

*Claude AI used for documentation.*

![kopurr~](../../branding/easter/kopurr-x2.png "mrrp~")

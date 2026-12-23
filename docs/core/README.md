<div align="center">

![KoperLib Core banner](../../branding/banners/koperlib-core.gif)

**The base of KoperLib. Install it once; every other KoperLib part and every mod built on KoperLib runs on top of it.**

![Minecraft 26.3](https://img.shields.io/badge/Minecraft-26.3-62B47A?style=flat-square)
![Fabric](https://img.shields.io/badge/loader-Fabric-DBD0B4?style=flat-square)
![Status](https://img.shields.io/badge/status-open%20beta-E8A33D?style=flat-square)
![License](https://img.shields.io/badge/license-LGPL--3.0-4A6FA5?style=flat-square)

</div>

On its own Core adds no blocks or items. It matters once another mod uses it.

## What's inside

* **Core** handles the shared work: networking, commands, config files and loading the native libraries that do the heavy maths.
* **Kender** is the renderer. It draws Kodel models, KFX effects and moving physics builds, with a Vulkan path for big scenes. With **Create Fly** (the 26.3 build of Create) installed, Kender can also take over drawing Create's moving parts. That works without Khysics, so a pack that only wants faster Create rendering does not have to bring physics along. It is experimental and can be switched off on the Kender settings screen (the "Kender..." button in Options, or `/kenderconfig`).
* **Specific** is the toolbox for mod authors: block attachments, multiblocks, workstations, companions and combat.

| 46 125 chests, ~850 fps | 142 875 chests, ~350 fps |
|---|---|
| ![Kender drawing 46 125 chests at about 850 fps](../../branding/media/kender-chests-46k.jpg) | ![Kender drawing 142 875 chests at about 350 fps](../../branding/media/kender-chests-142k.jpg) |

![Flying around the chest blocks while Kender draws them](../../branding/media/kender-chests.webp)

*Kender with Vulkan on a Radeon RX 9070 XT: 46 125 chests, then 96 750 more for 142 875, still around 350 fps. The F3 counter in the top left is the real frame rate. The clip is cut down to 30 fps so the page loads quickly, so it looks less smooth than the game does.*

## The other two parts

| | Part | Adds |
|---|---|---|
| <img src="../../branding/icons/koperlib-fullpack-apis.png" width="48" alt=""> | [KoperLib Fullpack APIs](../fullpack-apis/README.md) | Content packs (JSON, Lua or Java), Kodel models and KFX effects |
| <img src="../../branding/icons/koperlib-khysics.png" width="48" alt=""> | [KoperLib Khysics](../khysics/README.md) | Builds that become moving, colliding physics bodies |

Each needs only Core, and they run with or without each other.

## Requirements

* Minecraft 26.3, Java 25
* Fabric Loader 0.19.5 or newer, Fabric API 0.161.0+26.3 or newer
* Linux x86_64, Windows x86_64, macOS (Apple Silicon and Intel) or Android arm64 (Zalith/Pojav)

The native engines are bundled for all of these. The macOS natives are cross-compiled and have not been tried on a real Mac yet, so a crash report from there is gold. Linux arm64 (outside Android) has no native yet.

## Known limitations

* **Shaders.** Shader support is incomplete: a shader pack can shade the world correctly while models or moving builds miss one of its passes, for example shadows or held-torch light. That goes for Iris and for **Sulcan** (the shader mod for the Vulkan renderer). Details in [Kender](../KENDER.md#shader-compatibility).
* **Create.** Create Fly is an unofficial 26.3 build of Create, and drawing it through Kender is experimental.
* **Windows.** The Windows natives are cross-compiled and had less testing than the Linux ones.
* **API stability.** The Java API is not a separately versioned stable API yet. Addons should pin the KoperLib version they build against.

## For mod authors

* [API map](../API.md): which module and class to start from.
* [Modules](../ECOSYSTEM.md): the module ids to depend on (`koperlib_core`, `koperlib_kender`, `koperlib_specific`).
* [Kender](../KENDER.md): render paths, settings, lighting and shader limits.
* [Java addons](../JAVA_ADDONS.md): extension points.

## About

KoperLib is made by Koper with help from AI coding tools (Claude, ChatGPT/Codex). A person does the design, the in-game testing and the release decisions; the project is not vibe coded. More in the [main README](../../README.md).

Questions and bug reports: [Discord](https://discord.gg/AMFGEJ7JAG) or the issue tracker. License: LGPL-3.0-only. Mods that depend on KoperLib can use any license.

*Claude AI used for documentation.*

![kopurr~](../../branding/easter/kopurr-x2.png "mrrp~")

<div align="center">

![KoperLib Khysics banner](../../branding/banners/koperlib-khysics.gif)

**Build something out of blocks and it can move.**

![Minecraft 26.3](https://img.shields.io/badge/Minecraft-26.3-62B47A?style=flat-square)
![Fabric](https://img.shields.io/badge/loader-Fabric-DBD0B4?style=flat-square)
![Status](https://img.shields.io/badge/status-open%20beta-E8A33D?style=flat-square)
![License](https://img.shields.io/badge/license-LGPL--3.0-4A6FA5?style=flat-square)
![Requires](https://img.shields.io/badge/requires-KoperLib%20Core-3B4A6B?style=flat-square)

</div>

Khysics turns a group of blocks into a physics body. It falls, tips over, rolls, collides with the world and with other builds, carries you around, and flies when it has wings.

![A block jenga tower standing steady, then knocked over with pieces tumbling](../../branding/media/khysics-jenga.webp)

*An 18-layer block jenga tower standing untouched, then knocked from the bottom with every piece tumbling as its own physics body.*

## What's inside

* **Khysics** is the main engine: rigid bodies made of blocks, with joints, motors, springs, lift and drag. Players and mobs can stand on moving builds. Bodies are saved with the world. It runs on a modified copy of the Rapier physics engine, compiled to native code, so the physics stays off the game thread.
* **Grabbing.** Hold **H** while looking at a small build to carry it; heavier ones are dragged. Left click throws it, right click pockets a small one as its blocks. Details in [grabbing](../KHYSICS.md#grabbing).
* **Elpe** is a much lighter point-physics engine for rubble, ropes and large swarms of particles. It also serves as a simpler Khysics backend without rotation.

![A Mechanics Dream car driving over rough ground and rocks with the player riding in the seat](../../branding/media/khysics-vehicle.webp)

*A Mechanics Dream car with suspension, steering, engine and mounted drill driving across rough ground while the player rides in the seat.*

Khysics is a library. It gives mods the physics, and the mods decide what you build with it. **Mechanics Dream** is the main one: cars, planes, boats and machines.

The idea comes from Valkyrien Skies. The engine and the code are KoperLib's own.

## Requirements

* [KoperLib Core](../core/README.md)
* Minecraft 26.3, Java 25, Fabric Loader 0.19.5 or newer, Fabric API
* Same platforms as KoperLib Core
* Works with or without [KoperLib Fullpack APIs](../fullpack-apis/README.md); with them, physics shapes can come from Kodel models

The settings screen (`/khysicsconfig`) has quality and performance options if your machine struggles.

## Known limitations

<img src="../../branding/easter/kopur-leaning-x3.png" align="right" alt="kopur leaning on the text with his paws" title="*leans*">

* **Shaders.** Builds under Iris shader packs can lose shadows near the camera. Water and parallax effects on builds are untested.
* **Water on builds.** You can pour water onto a build, scoop it back up with a bucket, swim, dive and float in it, and it moves with the build. It flows over the deck only beside solid blocks, never runs off the edge into the world, and stops spreading at 256 liquid cells per build (`kontraFluidCellLimit`). It does not slosh or spill when the build tilts.
* **Rotating builds.** Pressure plates and carried mobs or items can miss contacts while a build is changing rotation. Thin parts such as levers and buttons can be hard to target on moving builds.
* **Build and world boundary.** Duplicate or ghost blocks were reported once when placing blocks between a build and the world. It has not been reproduced since.
* **Light.** Dynamic light from a held torch on a moving build depends on the light mod in use. Lamps, torches and world light do light up builds, but not perfectly: shading can differ a little from the same blocks standing in the world, mostly around partial blocks and on very large or distant builds.
* **Multiplayer on high ping.** Collisions between bodies hold up well. Breaking blocks on a body can lag behind: a broken block may come back, or go a while after the hit. Tested the hard way, on the author's own LTE connection, which drops more often than a jenga tower in Khysics. Not measured with numbers yet.
* **Create.** Create Fly support is experimental: some machines on moving builds work, but visuals, outlines, trains and many machines are still being verified.

More in [current compatibility limits](../KHYSICS.md#current-263-compatibility-limits) and [limits and how to get around them](../KHYSICS.md#limits-and-how-to-get-around-them).

## Planned

**HIPerphysics**, the author's own accelerator for Khysics' Rapier: it moves the physics work to the GPU through AMD HIP, with NVIDIA CUDA to follow. Planned only, not part of this release.

## Guides

| Guide | Covers |
|---|---|
| [Khysics](../KHYSICS.md) | Making bodies, block properties, joints, riding, saving, commands |
| [Khysics diagnostics](../KHYSICS-DIAGNOSTICS.md) | Traces and probes for addon authors |
| [Elpe](../ELPE.md) | Point physics, rubble and the alternative backend |
| [Settings screens](../CONFIG-SCREEN.md) | Every Khysics option in game |
| [API map](../API.md#physics-khysbody-and-koperphys) | `KhysBody` and `KoperPhys` for mod authors |

## About

KoperLib is made by Koper with help from AI coding tools (Claude, ChatGPT/Codex). A person does the design, the in-game testing and the release decisions; the project is not vibe coded. More in the [main README](../../README.md).

Questions and bug reports: [Discord](https://discord.gg/AMFGEJ7JAG) or the issue tracker. License: LGPL-3.0-only, with Rapier under Apache-2.0 ([THIRD_PARTY.md](../../THIRD_PARTY.md)). Mods that depend on KoperLib can use any license.

*Claude AI used for documentation.*

![kopurr~](../../branding/easter/kopurr-x2.png "mrrp~")

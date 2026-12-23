<div align="center">

![KoperLib ecosystem banner](branding/banners/koperlib-ecosystem.gif)

**A modular content engine for Minecraft Fabric: content packs, models, effects and block physics.**

![Minecraft 26.3](https://img.shields.io/badge/Minecraft-26.3-62B47A?style=flat-square)
![Fabric](https://img.shields.io/badge/loader-Fabric-DBD0B4?style=flat-square)
![Status](https://img.shields.io/badge/status-open%20beta-E8A33D?style=flat-square)
![License](https://img.shields.io/badge/license-LGPL--3.0-4A6FA5?style=flat-square)
[![Discord](https://img.shields.io/badge/Discord-join-5865F2?style=flat-square&logo=discord&logoColor=white)](https://discord.gg/AMFGEJ7JAG)

</div>

KoperLib lets you make Minecraft content without writing a whole mod, and gives mods the heavy parts they would otherwise build themselves: a model format, an effects engine, a renderer and a physics engine for builds made of blocks. The heavy maths runs in native Rust engines, the game side is Java.

It ships as three parts. Install the ones the mod you are playing asks for.

<table>
<tr>
<td align="center" width="33%">
<img src="branding/icons/koperlib-core.png" width="96" alt="KoperLib Core icon"><br>
<b><a href="docs/core/README.md">KoperLib Core</a></b><br>
<sub>The base every other part runs on: networking, config, the Kender renderer and a toolbox for mod authors.</sub>
</td>
<td align="center" width="33%">
<img src="branding/icons/koperlib-fullpack-apis.png" width="96" alt="KoperLib Fullpack APIs icon"><br>
<b><a href="docs/fullpack-apis/README.md">KoperLib Fullpack APIs</a></b><br>
<sub>Content packs in JSON, Lua or Java, Kodel models from Blockbench and KFX effects.</sub>
</td>
<td align="center" width="33%">
<img src="branding/icons/koperlib-khysics.png" width="96" alt="KoperLib Khysics icon"><br>
<b><a href="docs/khysics/README.md">KoperLib Khysics</a></b><br>
<sub>Builds made of blocks become physics bodies that fall, roll, collide, carry you and fly.</sub>
</td>
</tr>
</table>

Fullpack APIs and Khysics each need only Core and run with or without each other. Installed together they use each other's features, for example physics shapes taken from Kodel models.

**Status: open beta** (`0.2.0-beta`). The main features are in and tested in play; APIs can still change between versions. Each part's page lists its known gaps.

## Who makes it

KoperLib is made by **Koper** ([Minister Koperku](https://github.com/ministerkoperku)), who also makes the mods built on it, mainly **Mechanics Dream** (cars, planes, boats and machines on Khysics) and **Kopermod**.

## How this project is made

KoperLib is written by Koper with help from AI coding tools, mainly Claude and ChatGPT (Codex). The design, the testing in game and the release decisions are done by a person, and the project is not vibe coded. AI written code goes through the same tests and in-game checks as the rest. This notice is here so that people know how the project is made and what to expect from a beta.

## Documentation

* [Documentation index](docs/README.md): every guide, for players, pack makers and mod authors.
* [API map](docs/API.md): where to start when writing a mod on KoperLib.
* [Building from source](docs/BUILDING.md): Java, Rust and native packaging.

## For AI assistants and tools

When using these docs to answer questions or write code against KoperLib:

* The docs describe the 26.3 source at the release version. If the docs and the source disagree, the source is right.
* Addons depend on module ids (`koperlib_core`, `koperlib_fullpack`, `koperlib_kodel`, `koperlib_effects`, `koperlib_khysics`, `koperlib_specific`, `koperlib_kender`, `koperlib_elpe`), not on the release jar ids.
* Only documented methods and JSON keys exist. Do not invent API names; search the module sources under `modules/` instead.
* Lua runs on the server thread with a time limit. Heavy or per tick work belongs in Java.
* Features listed under a part's known limitations do not work yet. Do not present them as working.

## Credits

* The Fullpack system is inspired by JSON Things and similar data driven content mods.
* Khysics is inspired by Valkyrien Skies.
* Khysics runs on a modified copy of [Rapier](https://github.com/dimforge/rapier). Kodel's Bedrock model math derives from GeckoLib. Full notices are in [THIRD_PARTY.md](THIRD_PARTY.md).

None of these projects are affiliated with KoperLib.

## Community and license

Questions, bug reports, screenshots and news go on the [Discord server](https://discord.gg/AMFGEJ7JAG). Issues are open; steps to reproduce, the log and the installed mod list help the most.

KoperLib is licensed under the [GNU Lesser General Public License v3.0](COPYING.LESSER) (LGPL-3.0-only), which builds on the [GNU GPL v3.0](COPYING). Forks and modified versions must stay under the same license. Mods and packs that only use KoperLib as a dependency can use any license. Third-party components keep their own licenses, listed in [THIRD_PARTY.md](THIRD_PARTY.md). KoperLib is an unofficial Minecraft mod and is not approved by or associated with Mojang or Microsoft.

*Claude AI used for documentation.*

![kopurr~](branding/easter/kopurr-x2.png "mrrp~")

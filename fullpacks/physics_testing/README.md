# Physics Testing

A Fullpack for trying Khysics, with no Java in it. Copy this folder into `koperlib/fullpacks/` and run `/koperlib reload`, or start the game.

| Item | What it does |
|---|---|
| `physics_testing:selection_wand` | Left click marks corner A, right click corner B; then `/koperlib physics make` turns the cuboid into one body |
| `physics_testing:khysics_wand` | Right click a structure to turn it into a body; hold it and crouch on the deck to pilot |
| `physics_testing:flight_stick` | Held on a deck, the body flies where you look: WASD, space and shift up and down, sprint for boost |
| `physics_testing:gravity_gun` | Right click a body to pick it up, right click again to throw it, crouch and right click to drop it. Ctrl + wheel: nearer or further. Alt + wheel: weaker or stronger. Switching items drops it too. A beam shows what it holds |
| `physics_testing:body_lister` | Lists every live body: id, blocks, aero mode, position |
| `physics_testing:debug_bone` | Toggles KoperLib's debug mode |

The gravity gun is the grab key (H) driven from Lua through `koper.grab`, so it follows the same limits: `grabMaxMass`, your reach, no parked bodies; the strength stops at `grabMaxStrength`. The beam is a KFX graph declared in the same script, anchored to the body. See `scripts/gravity_gun.lua`.

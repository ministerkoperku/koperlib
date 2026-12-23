# Khysics

Khysics turns groups of blocks into rigid bodies. They move, rotate, collide with the world and each other, take joints and motors, carry players, and fly when given wings. The simulation is a Rapier fork running in Rust; Java owns the world and the players.

A kontraption (spelled kontra in the code and the commands) is one such body.

Overview material is in [KOPERLIB.md](KOPERLIB.md). This file covers the physics API and content settings. `/koperlib physics` and `/koperlib engine` ship with Khysics. Only the test scenes `giants` and `scene` and the developer probes need Koperstuff, a developer mod that is not published and has to be built from source; each is marked where it comes up.

For bounded addon traces and the seeded client/video reproduction workflow, see [Khysics diagnostics](KHYSICS-DIAGNOSTICS.md).

## Contents

1. [Status](#status)
2. [Making one](#making-one)
3. [Block properties](#block-properties)
4. [Aerodynamics](#aerodynamics)
5. [Buoyancy](#buoyancy)
6. [Dimensions and gravity](#dimensions-and-gravity)
7. [Joints and motors](#joints-and-motors)
7a. [Grabbing](#grabbing)
8. [Riding](#riding)
8a. [Impacts and ragdolls](#impacts-and-ragdolls)
9. [From Lua](#from-lua)
9a. [From Java: the vehicle toolkit](#from-java-the-vehicle-toolkit)
10. [Commands](#commands)
11. [Block identity and synchronization](#block-identity-and-synchronization)
12. [Which engine it runs on](#which-engine-it-runs-on)
13. [Saving and loading](#saving-and-loading)
14. [Limits and how to get around them](#limits-and-how-to-get-around-them)

## Status

Experimental and on by default. `"enablePhysics": false` in `config/koperlib/khysics.json` turns it off, and `/koperlib config reload` applies that immediately in both directions.

The API is evolving. Rapier, aerodynamics, joints and riding have implemented paths; the remaining gaps are listed under [limits](#limits-and-how-to-get-around-them) and [compatibility limits](#current-263-compatibility-limits).

## Making one

Two ways.

**By selection.** Mark two corners with the selection wand (left click A, right click B), then `/koperlib physics make`. The wand, and the other tools for trying Khysics, are in the [Physics Testing](../fullpacks/physics_testing/) Fullpack: copy its folder into `koperlib/fullpacks/`. Every block in the cuboid is pulled out of the world and becomes one body. `/koperlib physics make <from> <to>` does the same without the wand. A selection over 4,000,000 cells (`KoperPhys.MAX_CUBOID_CELLS`), or one that reaches into unloaded chunks, is refused with the reason (`KoperPhys.cuboidProblem`). Before that limit existed, a corner typed as `0 0 0` walked billions of cells, generated every chunk on the way, and froze the server for good.

**From code.** `KoperPhys.makeKontraktion(level, positions)` takes a list of block positions and returns the kontraption id, or `-1` if it refused.

What happens on creation: the blocks are removed from the world, their block entities and any koper local data are captured and carried along, collision shapes are built from the real voxel shapes, and total mass comes from the per block properties described below.

`maxKontraktionBlocks` in the config caps how big one can be. It defaults to unlimited.

## Block properties

Physical behaviour per block comes from a weight book in the pack. Rapier only knows about mass and friction; the weight book tells it what each block is made of.

```json
{
  "khysics": {
    "block_props": [
      {
        "selector": "mypack:iron_plate",
        "mass": 8.0,
        "friction": 0.7,
        "restitution": 0.1,
        "fragility_impulse": 2000.0
      },
      {
        "selector": "mypack:wing_panel",
        "mass": 1.5,
        "lift": 2.4,
        "drag": 0.9
      },
      {
        "selector": "mypack:gasbag",
        "mass": 0.2,
        "balloon": 6.0,
        "buoyancy_volume": 4.0
      },
      {
        "selector": "mypack:wheel",
        "mass": 3.0,
        "wheel": true,
        "friction": 1.4
      }
    ]
  }
}
```

Fields:

* `selector` which blocks this applies to
* `mass` kilograms per block. This is the number that decides whether a machine flies or falls.
* `friction` surface friction. Without it the block's own vanilla surface decides (see slippery and bouncy blocks below), 0.6 for ordinary blocks.
* `restitution` bounciness. Without it the block's own vanilla surface decides, 0.2 for ordinary blocks.
* `fragility_impulse` impulse above which the block breaks off. Default is effectively never.
* `drag` air resistance contribution
* `lift` lift coefficient. Anything above zero makes the block a wing.
* `balloon` static lift. Anything above zero makes the block a balloon.
* `buoyancy_volume` water the block displaces, in the same units as `mass`. More than the mass floats, less sinks.
* `density` the same thing said as a material: density relative to water (wood about 0.6, plastic 0.9, steel 7.8). The displaced volume becomes `mass / density`. Ignored when `buoyancy_volume` is present.
* `wheel` marks the block as a wheel, which changes how friction is applied
* `wheel_radius` radius of a wheel's tyre in blocks. The default 0.53 is a one block wheel whose rubber stands a little proud of its cell; a wheel model larger than its block sets its own radius.

Wheels roll over broad terrain half steps on a continuous support surface, uphill and downhill. This smooths slab streets without changing their blocks or appearance. Flat ground and contacts with other bodies retain their physical collision shapes and tyre radius. Narrow rails, walls and larger steps use ordinary collision and ledge handling. This does not attach a vehicle to the road: a fast car can still leave the surface at a sharp crest.

A block with no entry and a blast resistance gets a derived mass, `0.5 + resistance * 0.01` clamped to 0.1..15, and a displaced volume from its density (see buoyancy below); friction and restitution from its vanilla surface, no lift, no drag contribution. A block without blast resistance gets the default: mass 1.0, volume 1.0.

### Slippery and bouncy blocks

A block without a pack `friction` or `restitution` takes them from what it already tells vanilla entities. Vanilla slipperiness above the plain 0.6 shrinks the friction: ice and packed ice end near 0.03, blue ice near 0.017. A block that slows walking (honey, soul sand) grips harder by the same factor, 1.5. A `SlimeBlock` gets restitution 0.85, a bed 0.66. Modded blocks with their own slipperiness or extending `SlimeBlock` follow without an entry.

This works both ways: a body built of ice slides on any ground, and a body on world ice slides however it is built. World blocks with a surface like that are sent to the engine with their section, ordinary ground stays one shared value (friction 0.7, restitution 0). Where two surfaces meet, the slippery one wins when either friction is below 0.25, and the bouncy one wins when either restitution is 0.6 or more; any other pair averages as before. Tyres lose their sideways grip on a slippery surface in the same proportion, so a car on a frozen lake drifts.


Set `koper_mass_custom` (the `mass` field) on the block JSON itself as a shorthand when only the weight matters.

## Aerodynamics

Three modes. The server-wide default comes from `defaultAeroMode` in the khysics config (`correct` out of the box) and can be changed live with `/koperlib physics aero default <mode>`. A kontraption follows the default until it gets its own mode with `/koperlib physics aero <id> <mode>`; `/koperlib physics aero <id> default` hands it back to the global one. Only an override is saved with the world, so changing the default moves every machine that never had one.

* `low` cheap approximation, good for large slow structures
* `correct` the default, real lift and drag from surface orientation
* `extreme` the most detailed and the most expensive

Lift comes from blocks with a `lift` value, drag from `drag` values plus the dimension's `universal_drag`. A wing produces lift proportional to its speed through the air and its angle, which means a machine with wings needs forward thrust to stay up.

Every aero block is its own panel, in `correct` as well as `extreme`. It feels the air at its own point, body velocity plus spin times its arm, so a wing on a bearing turned to an angle lifts at that angle and the tip of a spinning part moves faster than its hub. `correct` used to average every panel into one on the body's centre, which is why a rotor felt no spin at all and a tilted wing was averaged back to flat.

A panel faces the air along the thin axis of its own shape (`KoperPhys.koperPlateOf`): a layer of micro blocks, a slab or a plate lifts across its thickness with the area of its big face, and sits where the plate really is inside its cell. Anything chunky keeps local up and one square, as before. Micro grid edits push the aero list again.

A plate lying flat in the plane it spins in, on a body turned by a revolute joint, counts as a propeller blade. Blocks cannot be twisted, so each blade gets the angle of a helical prop: `atan(PROP_PITCH / radius)`, steeper near the hub, so every part of the blade stops pulling at the same forward speed, `PROP_PITCH` (0.6) blocks per radian of spin. At 60 rad/s that is about 36 m/s. A fixed flat angle stopped pulling at about 12 m/s, below any wing's flying speed, which is why nothing took off. A prop's blade twist follows the way the rotor actually turns relative to its bearing, times a fixed blade hand. The hand is +1 (normal) unless an addon selects mirrored blades with `KoperPhys.setJointBladeHandedness(joint, -1)`. Blades also have a medium: air blades (the default) pull out of the water and lose their pull in step with how far the propeller is under, water blades pull only under water. `KoperPhys.setJointBladeMedium(joint, true)` makes water blades; both setters keep the other half. Natively one blade code carries both, +-1 air and +-2 water with the sign as the hand (`setJointBladeCode`, `blade_medium` in `world.rs`); that code is what the joint saves. Motor commands never change the hand. Reversing the spin of a normal prop therefore reverses its thrust, and a counter-rotating pair pulls the same way only when one of the two has mirrored blades, like a real handed pair. The hand is kept with the joint: `JointSnap.bladeHand` carries it through assembly snapshots and lift schematics, and the world save (format 11) stores it, so a restored mirrored prop does not run its first steps with normal blades. The spin direction used for the twist is the rotor's turn on its own bearing, not the whole body's angular velocity, so an airframe that rolls or yaws does not tilt a slow prop out of propeller mode. A chunky block has no face of its own: Java sends a zero normal, and the engine flags it `chunky`. On a prop spinning faster than 5 rad/s it is a blade lying in the spin plane; anywhere else it is a horizontal plate. Before this, a prop built from full blocks was a paddle wheel that only fought its motor. Plates standing across the spin are paddles and push nothing. A rotor body keeps only the torque about its own axle, which is the drag its motor pays. These rotor rules (blades across the axle, the pitch, torque about the axle only, face drag included) apply in `correct` and in `extreme` alike. Until 2026-09-27 they existed only in `correct`: under `extreme` a prop of full blocks was a stack of plates facing up that barely pulled, and its off-axis torque turned the whole plane. `low` keeps one lumped wing but still turns its motor power into thrust through propeller blades; it has no flaps.

In `correct` mode the same flat plate rule applies to wing surfaces past stall: a surface swung beyond its stall angle keeps no more lift than drag times cot(angle), so a control surface driven into stall slows the craft instead of throwing it around. `extreme` keeps its own separation model for wings. Two rules keep a rotor from taking energy it does not have. Past stall a block blade is a flat plate, and a flat plate cannot beat lift over drag of cot(angle). Only the angle that the inflow adds beyond the blade's own twist counts, so the tuned behaviour on a bench and in normal forward flight is unchanged. Without this floor the material gain made a stalled blade an almost lossless autorotor, and air arriving from the pressure side wound a prop up to the 120 rad/s clamp, with the engine running or switched off. The second rule is the rotor step. A light rotor's blade load changes steeply with its speed, and applied explicitly it overshot every step, so the prop flipped between two speeds (for example 54 and 66 rad/s) and the thrust shook. The axial blade torque is integrated linearly implicit instead: the engine reads the slope of the blade load from a second evaluation with a slightly faster spin, solves the end of step speed together with the joint's velocity motor, and applies the load that lands there. At a steady speed the correction is zero, so the real load is untouched. The solve never carries a rotor through zero into the other direction, because the blade twist changes sign there. Only bodies whose blades work as a propeller in that step use it; a wing swung by a servo is not a rotor and keeps its full aerodynamic force. An unpowered prop in still air runs down within a few seconds, and an unpowered prop in steady inflow settles near inflow speed divided by `PROP_PITCH`, like a windmilling fixed pitch prop. A propeller's motor turns it against the air and pushes its airframe the other way just as hard. Game propellers turn several times slower than real ones for the same power, so that reaction is several times stronger than on a real aircraft; at full strength it took about half of the aileron authority in one direction. `propellerReaction` in the khysics config (default `0.25`, range 0 to 1) is the share of it that reaches the airframe while the motor drives the propeller its own way; the rest is handed back to the airframe. Thrust, power and propeller speed do not change, an unpowered propeller is unaffected, and `1` restores the full reaction. A blade material's propeller coefficient stands for blade area and airfoil that a block cannot show: blade lift takes the full gain, blade drag its square root. That makes a block prop much cleaner than a real one on purpose, because Mechanics Dream's gravity is about three times real and block airframes have high drag; with lift and drag both at the full gain a typical plane no longer left the ground. The material gain stays off the disk's sideways force. A prop meeting the air at an angle pushes sideways (its normal force), and that force sits far ahead of the centre of mass, where it works against the tailplane. With the gain in it reached 17% to 36% of thrust at 8 degrees; on a typical tractor plane at full power it outweighed the whole tail about two to one, so the plane was statically unstable in pitch and stood itself on its tail without any input. The sideways resultant is now that of plain, ungained block blades, about 0.04 times thrust times the angle in radians on the bench (0.13 with the old square root rule). Thrust and the drag the motor pays are unchanged.


In `correct` every other body feels the full torque of every panel about its centre of mass, so a tailplane keeps the nose into the wind and an elevator on a bearing can pitch the plane. Horizontal surfaces get a few degrees of built-in incidence (0.06 rad). Surfaces more than 1.5 blocks behind the centre of mass along the flight path get -0.02: the tailplane decalage of a real plane, without which a flat tail trims the plane at zero lift and it dives. Upright surfaces such as fins get no incidence, so they do not push the plane sideways. A plane needs a tailplane and a fin behind the centre of mass, as a real one does.

The force and torque caps (12 times the weight) use the mass of everything the body is jointed to, world joints excluded, so a light rotor can pull the machine it sits on.

## Buoyancy

`buoyancy_volume` is the water a block displaces, measured in mass units: a block floats when it displaces more than it weighs, at the default `water_density` of 1. `density` sets it as `mass / density`, which stays right when the mass changes. A pack entry with neither key takes the density of its block's material from the table below, so a heavy wooden part still floats and a metal one sinks; before 0.2 such an entry displaced exactly 1.0 whatever it weighed. A block without a pack entry gets its mass from its blast resistance and its displaced volume from a density read from its own properties: the sound type stands in for the material (wood 0.6, plants 0.4, wool 0.25, soil and sand 1.6, stone 2.6, glass 2.5, metal 7.8; water is 1.0), a block that burns without a known sound counts as wood-like (0.7), anything else as 2.0. The volume is mass divided by density, at most one block, so lighter than water floats and heavier sinks. `/koperlib physics` reports which rule decided a block. With advanced tooltips on (F3+H) every block item shows its weight class and mass, whether it floats or sinks and by how much, and its role as a wheel, wing, propeller blade or balloon.

### Hull air

The air a hull holds displaces water too. With the body standing upright, water starts everywhere outside it and spreads sideways and up, never down; an empty cell it cannot reach is hull air and pushes up like a block that weighs nothing. A tub keeps the air below its rim. A hole in the floor lets all of it out, a hole in a wall keeps only what is below the hole, and a flat raft holds none. The open cells right above the air are its mouths. While a mouth is under water the hull floods, in about four seconds with every mouth under, and it runs dry again in about twenty once they are all out. A flooded hull has no air left to float on. Air with no mouth is sealed and never floods, which is the starting point for a submarine.

One air cell displaces 1.0 by default. A mod whose blocks are heavier than vanilla ones sets what a full block of water weighs on its scale with `KhysHullAir.cellVolume(volume)`. Bodies whose box is larger than 400 000 cells get no hull air and a warning in the log.

### Dry hulls

World water is displaced for entities in a dry hull cell, so they can walk and breathe there. A full block on the body also displaces world water from its cell. Fluid placed on a moving grid remains interactive inside the hull, even where the surrounding world's water overlaps the grid.

The cells come from the same scan as hull air and are worked out again only when a block of the body changes, on the server and on each client. Point checks use the body's pose and a lookup in the resulting pocket data. Non-full blocks next to the air (seats, slabs, panes, micro blocks) count as part of it, so a player in a seat is still inside.

A pocket is one connected stretch of hull air. A sealed pocket never floods. An open one follows the hull's flood value and fills from its lowest cells up. The flood value is in the body state (`KhysBodyState.hullFlood()`) and is sent to clients when it changes and every five seconds.

On screen a depth mask goes into vanilla's water mask pass. Open and closed dry pockets clip the world's exposed water faces against their dry interior and adjoining solid hull cells at the rendered pose. The source geometry is sampled every other tick. This leaves chunk meshes intact. A camera inside a dry pocket clears the frame-wide underwater fog, including in a fully submerged body. Dry cells suppress world-water ambience. `KhysDryHullClient.maskOn` switches the mask off for comparisons.

A sleeping hull keeps taking water through its mouths, and a flood value that moves wakes it.

The mask uses a depth-only pass. Near the waterline it can also hide exterior translucent surfaces seen through a window.

`KhysDryHull.book(body)` gives a body's pockets on the server: `pocketCount()`, `pocketCells(i)` as local block keys, `pocketOpen(i)`, `pocketAt(key)` and `dry(key)`. `KhysDryHull.hitAt(level, x, y, z)` names the body, cell and pocket at a world point, `dryAt` answers whether it is dry.

### Hot air

`KhysHotAir.find(blocks)` is hull air upside down, for balloons. Warm air leaves sideways or up, never down, so with the body upright the outside air is flooded in from the edge of its box moving sideways and down, and an empty cell it cannot reach is held. A cup hanging mouth down holds the air under its roof, a hole in the roof lets all of it out, a closed box holds it sealed with no mouth, and a tub standing mouth up holds nothing. It returns the held cells and the mouths (open cells right below held air) as local block positions. It only finds the space: khysics applies no force for it. The mod decides how warm the air is and pushes with a pusher. Bodies whose box is larger than 400 000 cells get an empty result.

### Surfaces under water

A wing, fin or propeller blade in water works in water: six times the density of sea level air, and no wind. The change is gradual across the water line, by the share of the surface that is under. A propeller takes one value for all its blades, so it does not pulse as each blade comes round. Past 10 blocks per second a blade in water gains no more force, like a propeller that cavitates: a water propeller pushes hard at a low spin and gains little from a high one. A fin on a steering bearing is a rudder.

Drag on a submerged block follows the size of the block, at most one cell, not what it displaces. Sideways and forward that drag falls with the size of the body, like surface over volume (the cube root of the block count), so a large hull is not held by every block inside it; up and down it stays whole, which is what damps bobbing and rocking. A body with propeller blades takes no block drag, its blades meet the water as blades.

Addon data in a cell can supply its own displaced volume through `KoperLocalData.Physics.buoyancyVolume`, next to its mass. A container that is only partly filled uses it; `NaN` keeps the block's own value. `balloon` is different: it is static lift that works in air, not just fluid, so a gasbag lifts without moving.

Combining a small `mass` with a large `balloon` gives an airship. Combining `lift` with thrust gives a plane. Both work.

## Dimensions and gravity

Per-dimension physics overrides live in `khysics/dimensions/*.json` inside an enabled fullpack. Each file configures one dimension:

```json
{
  "dimension": "mypack:space",
  "gravity": [0, 0, 0],
  "universal_drag": 0,
  "flight": {
    "enabled": true,
    "min_body_y": -10000,
    "max_body_y": 10000,
    "max_speed": 10000,
    "vacuum_momentum": true
  }
}
```

Gravity is a vector in blocks/s². The default is `[0, -28, 0]`. Ambient drag defaults to `0.01`; it scales native body damping and aerodynamic density relative to that default. Zero disables ambient damping and aerodynamics. Water and solid collisions still act. `vacuum_momentum` retains inherited occupant momentum in air; it does not disable vanilla player gravity or water/contact friction.

Fullpack [space bodies](KOPERLIB.md#dimensions-and-space) move whole assemblies with their passengers between a space dimension and planet dimensions through the same assembly transfer. The destination must allow the assembly's position under its own flight bounds, so a space dimension with bodies far from y 0 needs `min_body_y` and `max_body_y` wide enough.

A dimension file can also describe its air, water, aerodynamics and wind. Every key is optional; a missing key keeps the overworld default shown here.

```json
{
  "dimension": "mypack:mars",
  "gravity": [0, -10.6, 0],
  "universal_drag": 0.01,
  "air": { "density": 0.15, "sea_level": 64, "scale_height": 180, "min_density": 0.001 },
  "water_density": 1.0,
  "aero_mode": "extreme",
  "wind": {
    "speed": 3.0,
    "direction": 60,
    "vertical": 0,
    "gust": 0.35,
    "gust_period": 7,
    "veer": 40,
    "veer_period": 900,
    "rain": 1.8,
    "thunder": 3.5,
    "storm_gust": 2.5,
    "storm_veer": 150,
    "storm_veer_period": 10,
    "storm_updraft": 2.5,
    "height_gain": 0.006,
    "max_height_factor": 2.5,
    "biomes": { "minecraft:desert": 2.0, "#minecraft:is_forest": 0.5 }
  }
}
```

`air.density` multiplies the density every aerodynamic and balloon force uses. Density falls as `exp(-(y - sea_level) / scale_height)`, never below `min_density` times the sea level value. `water_density` sets the buoyancy of this dimension's water. `aero_mode` is the default for bodies in this dimension. A body's own override (`/koperlib physics aero <id> <mode>`) still wins over it, and the global default (`/koperlib physics aero default <mode>`) applies only in dimensions without this key. A file that fails validation is rejected whole and logged as an error naming the file.

Wind is in blocks per second. `direction` is where it blows toward, in degrees clockwise from north. `vertical` is an updraft (negative pulls down). Every four ticks each body gets the wind at its position: the base speed times the first matching `biomes` entry (an id, or a `#tag`), times `rain` scaled by the rain level and `thunder` scaled by the thunder level, times `1 + height_gain * (y - sea_level)` clamped to `max_height_factor`. Gusts vary the speed by up to `gust` (multiplied by `storm_gust` during thunder) with a period of about `gust_period` seconds; their phase shifts with position, so separate craft do not lurch together. The heading swings by up to `veer` degrees over `veer_period` seconds. A thunderstorm has no one direction: scaled by the thunder level, the heading also wanders by up to `storm_veer` degrees, changing over about `storm_veer_period` seconds, and the air rises and sinks by up to `storm_updraft` blocks per second times the biome and height factors. Both are smooth noise that changes over a few dozen blocks, so the engine never sees a jump and two craft side by side are not thrown the same way. The three storm keys default to 0, 10 and 0, so a file without them keeps its old storms. The engine eases each body toward its new wind over about half a second. Without a `wind` object, or with `universal_drag` 0, there is no wind. KoperLib ships no dimension files; Mechanics Dream's fullpack provides the overworld wind. `wind: false` in the khysics config turns wind off everywhere without editing any pack. A part hanging on a joint (the second body of a bearing or hinge) gets no wind of its own, so a free part does not swing round like a weather vane; the body it hangs from keeps its wind and carries it along. A body pinned to the world by a joint gets none either.

Fast flight requires explicit finite bounds and a positive `max_speed` no greater than 10000 blocks/s. These values configure the simulation; they are not a guarantee that every hull or client works at that speed. Ordinary dimensions retain the -2048..6000 body-origin altitude bounds and the existing displacement guard. No space dimension, planets, rockets or automatic portals are created by this setting.

In fast mode, the native worker checks swept terrain coverage before integration. Unknown sections hold the connected assembly without erasing its velocity. Collision sections outside the dimension's build height are known empty. Each body's corridor is limited to 512 sections; oversized corridors hold rather than skip collision. Rotating hull bounds cover every block from the first step. Native CCD handles thin obstacles and moving bodies. Minecraft chunk preparation remains on the server thread.

Standing players negotiate a body-relative movement session after geometry arrives and after vanilla teleport acknowledgement. The session is used in every dimension, not only with fast flight; it also covers creative flight that took off from the body. Walking statistics and hunger come from the movement on the body, not from the ride. The server validates body, dimension, epoch, sequence, finite coordinates and the player's own movement budget, then resolves that movement against the cabin. Accepted own travel is bounded to 1.5 blocks per server tick, with at most four ticks of elapsed movement budget. Seats retain their local mount anchors. Rendered player placement and targeting follow the hull's interpolated frame. Server interaction reach and grid-container range use the authenticated anchor in the current hull frame, so rigid travel does not count as distance from a clicked block. Building and use packets retain local block keys. Departure uses native linear and angular point velocity.

Fast-mode non-player occupants and seats retain direct tracking while vanilla changes chunk visibility. Their current chunks receive nonpersistent loading/simulation tickets expiring after 20 ticks (radius two); the current chunk is loaded before positioning. This prevents hidden occupants from being dropped from carry or transfer collection. Chunk generation can still stall the server; known-empty native terrain does not make vanilla entity chunks free.

`KoperPhys.transferAssembly(root, target, where, yawQuarters)` stages the complete connected assembly and its seated/tracked occupants. It preserves block entity contents, local data, body stash, scheduled grid ticks, aero overrides, joint settings and exact linear/angular velocity; destination yaw rotates velocities. The destination must be loaded and clear. After commit it stays parked until occupants are registered and players acknowledge teleport and geometry initialization; then exact motion resumes. Refusal returns `null` and restores the source. Failed occupant return removes destination copies, keeps the source parked and transfer-locked, and retries recovery on subsequent server ticks.

Transfer callbacks receive the old-to-new body remap after destination geometry and occupants are ready. Source bodies are removed afterward. Callback exceptions are logged; arbitrary external addon side effects cannot be rolled back. Addons requesting the same transferred seat can reuse its staged mount. Generic seats remain transient across save/reload; addons continue to recreate their own seats through the existing spawn/restore hooks. Body inventories and joints use the existing persisted format.

The Koperstuff developer module exposes `/koperlib flight probe <speed>`, `board`, `check`, `refuse`, `transfer`, `resume` and `stop`. The console-only alias is `koper-flight`. Use a disposable world with flight enabled in the source and End. The probe creates a bounded cabin, a jointed part, chest cargo and standing/seated mobs at `(8,1000,8)`. `refuse` injects an occupant teleport refusal; `resume` checks saved cargo and joints after restarting the server. The probe keeps a bounded recent set of source/target chunks ticking, warms up before acceleration and logs local rider error. These diagnostic chunk loads are not a void-performance benchmark. Player walking, jumping, rotation and network-delay trials require a connected client.

Coordinates still pass through native floats; precision degrades far from the origin. There is no floating-origin implementation. Fast flight requires matching Java and native builds; older native libraries and other backends can refuse it.

## Joints and motors

```
/koperlib physics joint <a> <b> <axisX> <axisY> <axisZ>
/koperlib physics motor <jointId> <velocity> <torque>
/koperlib physics jstate <jointId>
```

A joint is revolute: two kontraptions pinned on an axis, free to rotate around it. Add a motor and it drives. `velocity` is target angular speed and `torque` is how hard it will push to get there. A motor with high torque and low velocity is a winch; low torque and high velocity is a fan.

`KoperPhys.jointState(joint)` returns `[angle, speed, turned]`. `angle` is Rapier's, wrapped to ±π. `turned` is the same angle counted past a full revolution: the engine unwraps it after every physics step, where one step never moves a joint half a turn. Java samples once a tick and a throttled server skips steps, so unwrapping on the Java side guessed the wrong way round on anything fast. That is what a servo aiming at 270° or 720° needs. The elpe backend returns only the first two.

Gyroscopic forces are off. Rapier integrates them explicitly, and on a thin disc spinning near 100 rad/s (every driven wheel) that pumped energy in until the car jumped into the sky. A rotor's reaction torque on the hull still comes through its joint motor, so a single helicopter rotor still spins the hull and a counter-rotor still cancels it; only precession is missing. The engine clamps angular speed at 120 rad/s; it used to be 40, which choked every propeller long before its motor ran out.

The anti-clip pass, which lifts a body whose block centre sits deeper than 0.45 inside terrain, skips any body held by a world joint: the joint holds it, so it cannot have fallen through anything. A bearing's turning half sits on purpose in the cell behind its plate, inside the wall or floor the bearing stands on. It used to be lifted 0.35 every five steps and pulled straight back.

Joined bodies form an assembly. Freezing, saving and teleporting operate on the whole assembly, not one piece, so a machine does not tear itself apart when it is moved.

## Grabbing

A player can pick up and move small builds by hand.

- **Hold the grab key** (default **H**, under KoperLib in Controls) while looking at a body. It is held by the point you grabbed and follows a spot in front of your eyes.
- **Light bodies** float in your hand. A light body is one at or under `grabLiftMass`, which is 4 by default (a stone block weighs about 0.56).
- **Heavier bodies** are dragged. Up to `grabMaxMass` (40 by default), the pull is capped at what a player can lift, so these bodies slide or tip behind you instead.
- **Let go of the key** to drop it.
- **Left click while holding** throws it the way you look. Heavy bodies only get a shove.
- **Right click while holding** puts it into your inventory as its blocks. This works only when it fits in 2×2×2 and has no block with contents (a chest) and no part with data of its own (micro pieces). The contents and data would be lost otherwise.

Parked bodies cannot be grabbed. With the grab key the grip breaks when the held point ends up more than 6 blocks from your hand, for example when the body is wedged behind a wall; a hold a script started (`koper.grab`, the gravity gun) does not break on distance.

The [Physics Testing](../fullpacks/physics_testing/) Fullpack has a gravity gun built on this hold in a few lines of Lua: right click picks a body up, right click again throws it, crouch and right click drops it; Ctrl + wheel moves it nearer or further, Alt + wheel makes the hold weaker or stronger (up to `grabMaxStrength`, 4 by default), and a beam runs from the hand to the held point. Packs reach the hold through `koper.grab` (experimental feature `grab`, see [LUA_API.md](LUA_API.md#koperkontra-and-koperphysics)); a hold a script started ends when the player switches away from the item they held.

`playerGrab` turns it off for the server. From Java, `KhysGrab.start(player, id, worldPoint)`, `stop`, `throwHeld` and `pocket` do the same as the key. Each returns `null`, or the reason it was refused. `KhysGrabGameTests` in Mechanics Dream covers carry, drag, throw and both pocket cases.

## Riding

Seats attach a player to a kontraption:

```
/koperlib physics seat <id> <localX> <localY> <localZ>
```

Coordinates are local to the kontraption, so the seat moves with it. A riding player gets their movement validated softly rather than by vanilla rules, and fall damage from the body's motion is suppressed, because otherwise landing an airship kills everyone on board.

`kontraCameraMode` in the config chooses whether the camera stays world aligned or rotates with the body.

The machine camera key (`J` by default, `KontraMachineCamera`) switches to a third person view that orbits the whole body instead of the player. The pivot is the centre of the body's block bounds, drawn on the same clock as the body, and the distance grows with the body's size. It works only while the player is seated on a physics body: a KoperLib seat, or another mod's seat that rides inside a body's bounds. Off a seat the key only shows a hint. The body is the one under the seat, else the deck under the player's feet, else the nearest body whose bounds hold the seat. Terrain pulls the camera in, but never closer than the hull. Pressing the key again, or getting up from the seat, restores the previous view.

### Standing on a body

Players, mobs, dropped items and other entities that stand on a moving body ride it at any body speed. Each body has a carry zone in its own frame: the space of its blocks, one brick (2 blocks) beside them, one below and two above. The zone follows the shape of the body, so an L-shaped hull has no zone over its empty corner. An entity starts riding when it stands on the body. It keeps riding while it stays in the zone, also when it touches nothing: a jump, a fall inside a tall cabin or creative flight that took off from the deck. It stops riding when it leaves the zone, lands on terrain, the body is removed or parks on the world grid. On leaving it keeps the body's velocity at that point.

The ride is an exact move with the body and is not swept against terrain; the body's own collision handles terrain. The entity's own movement (walking, gravity, knockback) still collides with the body and with terrain. A rider on the outside of a body that passes through a gap smaller than the rider can end up inside terrain. Mobs on a body turn with it.

Standing players use a body-relative movement session in every dimension (described under fast flight). Every other carried entity is sent to clients each tick as its position in the body's frame. Clients place it on the body as drawn in that frame, before the crosshair pick, so its model, hitbox and picking are in one place; vanilla's world position packets for it are held back until the body releases it. Clients also collide dropped items and experience orbs with bodies.

Mob AI does not see moving bodies yet: path finding and random wandering read world blocks, which are empty under a moving deck.

### Water on a body

Water poured onto a body belongs to it. A new water cell must touch a solid block of the body; a source (a bucket) may also join through water the body already holds, so a pool of any size fills. An empty bucket picks a source back up. Water flows over a deck as it does in the world and drains when its source goes, but flowing water needs a solid block beside it, so it does not run off the edge. A body stops taking new flowing cells once it holds `kontraFluidCellLimit` liquid cells (256 by default, `0` turns flowing off); sources are not limited. Water keeps its cells when the body tilts, it does not slosh or spill.

Entities feel it like water in the world: they are wet, swim, float, put out fire, and a player swims up, dives and sprint-swims. Bubble columns on a body push and pull, on the server and on the client. A fish bucket emptied on a body lets its fish out there. Only an entity's own water check and particles see body water at world cells; world water simulation never does, so world water beside a body cannot join the body's pool or copy its sources.

On the client, a seated player and their camera are drawn where kender draws the seat in that frame (`KontraRideClient.renderRideOffset`), not where vanilla's own interpolation of the seat entity would put them. The seat takes the body's packet pose once a tick. Vanilla drew the rider one tick behind the ship, a whole tick of travel off (0.6 blocks at 12 blocks/s), and flipped between that and the right spot from frame to frame. Omni's client phase measures it on a flying ship (`omni/ride_frames.csv` has every frame).

### Nether portals

A moving build that touches a lit nether portal goes through it with everything jointed to it and everyone aboard. The exit portal is found, or made, the way vanilla does it. A build seldom fits inside a portal frame, so it comes out in the open in front of the exit, on the side it was heading for or else on the other one, turned with the portal and keeping its speed. With no room there (up to 10 blocks away, 6 up and 3 to each side), or a build longer than 48 blocks, it stays where it is and its riders are told why; it tries again after leaving the portal. A build held by a joint to the world (a lift, a world bearing) never goes. `"netherPortals": false` in `config/koperlib/khysics.json` turns this off.

The world border stops moving builds the way it stops players. Once a build's hull reaches the border it loses the part of its velocity that points outward. A build whose centre is already outside (the border shrank, or it was teleported there) is pushed back in at 2 m/s. `"worldBorder": false` in `config/koperlib/khysics.json` turns this off.

## Impacts and ragdolls

A moving kontraption hits the living entities it shoves. The hit is measured at the touching point, so a fast wheel, rotor or spinning arm hits as hard as a fast hull. Speed is relative to the kontraption the victim stands on, so a wall of the ship someone rides never hits them, and a seated passenger is never hit.

* Below `kontraImpactMinSpeed` (default `6` blocks per second) nothing happens.
* Above it the victim takes one quarter of `kontraImpactDamagePerSpeed` (base coefficient default `0.6`) damage per extra block per second, as the `koper_lib:kontra_impact` damage type. With defaults, 20 blocks/s deals 2.1 HP and 40 blocks/s deals 5.1 HP before vanilla armor and damage protection. The quarter multiplier also applies to existing saved configurations.
* The victim is thrown with `kontraImpactLaunch` (default `1.1`) times the point's velocity plus a small lift. A killed victim is thrown as well.
* A survivor hit at `kontraRagdollMinSpeed` (default `8`) or faster ragdolls for 1 to 5 seconds, longer for harder hits. Players in creative or spectator mode do not ragdoll.
* Blast Protection on the helmet, chestplate, leggings and boots raises the impact ragdoll threshold and shortens its duration. Levels add across those four slots, capped at IV per piece; held items do not count. At 16 total levels, ordinary impacts do not ragdoll the survivor. Impacts at 64 blocks/s or faster can still ragdoll them for four to eight simulation ticks, at most 0.4 seconds at normal speed. A configured ragdoll threshold above 64 is retained. This protection does not remove impact damage or launch momentum, and it does not prevent ragdolls caused directly by commands or other gameplay systems.
* One entity takes at most one hit every 10 ticks. `kontraImpacts = false` turns all of it off.

Hits are found two ways. The collision solve reports every kontraption that shoves a living entity during its move; for the local player that solve runs on the client, which only names the kontraption, and the server measures the hit itself. Every server tick the server also sweeps each moving hull against the living entities around it, players included: the hull's motion over the tick is replayed as a screw (position interpolated, rotation turned by the body's angular velocity), the entity's centre is followed through the hull's frame along it in 0.2 block steps, and checked against the hull's blocks grown by the entity's size seen along the hull's axes. Following the arc matters for fast rotors: a straight line between the two hull-frame positions is a chord that cuts through the hull and would hit people standing outside the rotor's reach. A path that starts outside and gets inside is a hit, so a fast hull that passes right through somebody within one tick still hits them.

A ragdoll is simulated by the physics engine (Rapier backend only) and works for every living entity, vanilla or from another mod, without code for particular entities. Each top level part of the entity's model that has geometry becomes a bone: a box sized by the part's own cubes in its rest pose (child layers such as hats, sleeves and robes only count for a part with no cubes of its own, so a hat brim is not a pillow under the head). The trunk is the sizeable part nearest the middle of the model, and every other bone hangs from it by a ball joint at the part's pivot, limited to about 75 degrees each way. Bones collide with terrain and with kontraptions, but not with each other. Mass follows the size of the entity's hitbox. Contact with a kontraption is one way: the kontraption shoves the bones and the bones never shove it back, and a bone in its path does not stop it either. A light car that ran over a spider (a 212 kg ragdoll on 14 kg wheels) used to be thrown 20 blocks up and through the ground, and once that was gone it parked on the spot with its wheels spinning. Bones wait in place, velocity kept, until the engine has the terrain sections they are about to enter, so a body never falls through ground that was not loaded yet.

Skeletons are measured on the client from the models it has, once per entity type and session, the local player included, and sent to the server, which checks their size against the entity type. Until a type's skeleton arrives, and for entities whose renderer is not a living entity renderer, the body is one box of the hitbox. On the elpe backend ragdolls do not exist; the hit still throws the victim and the log says so once.

While ragdolled the entity's normal hitbox is gone; its hitbox is the box around all its bones, its own movement and AI are off and a player has no input. Clients place the drawn entity on the trunk around whatever renderer draws it and turn each model part like its bone, matched by part name, so armour and other layers follow. A survivor stands up once the time is over and the bones have come to rest: it rises until its standing hitbox is clear, so it never stands with its feet in a block, and the model blends back to its normal pose. Ragdoll time counts physics steps, so a lagging server cannot stand a body up before the engine has moved it. A mob killed by the hit stays a ragdoll until its corpse is removed. A player's ragdoll ends the moment the player dies, because a respawned player keeps the same entity id and the old body would otherwise drag the new one back.

The hit itself is applied after the server tick, because vanilla's collision response inside the move would cancel the throw. Mobs are measured by the server. The local player's collision runs on the client, so the client only names the kontraption that shoved it and the server measures the hit itself.

Clients play bone poses back on the physics clock about 120 ms behind the newest pose they have. Poses arrive once a server tick but each covers an uneven two to four physics steps, so drawing them packet to packet stuttered; the playback runs at a steady 60 steps per second, is left alone within three steps of its spot behind the newest pose, and is steered slowly beyond that. The client shows each ragdoll's hitbox from the same moment as its drawn body, and moves the local player along the same playback once a tick, so the model, its hitbox and the camera stay together. While a player is ragdolled the server ignores the positions its client reports, because the client shows the body slightly late and the server moves it; judging those reports as movement pulled fast-thrown players back. A third-person camera follows the drawn body. A ragdolled player in first person sees from the head bone: the camera flies, tumbles and rolls with the head, the hand is hidden, and the view blends back when the player stands up. Layers that hang things on limbs, such as held items and worn heads, read the same bones as the model, and so does the Kender GPU path that draws vanilla entity bodies (`VanillaEntityKender.AFTER_POSE`).

`/koperlib physics ragdoll <targets> [speed]` (typed by a player) throws living targets away from the player at `speed` blocks per second (default 12) and ragdolls them. Running the game with `KOPER_RAGDOLL_PODGLAD=1` opens the world, throws a villager and then the player 300 blocks from the spawn point, saves screenshots named `ragdoll_*.png` while they fly, lie and stand up, and quits.

From Java, `KontraRagdoll.start(entity, ticks, velocity, spin)` ragdolls any living entity and returns false when the engine has no ragdolls, `stop` ends it and `isRagdolled` checks it.

## From Lua

The namespace split is not the obvious one. **`koper.kontra` acts on an existing kontraption by id. `koper.physics` makes new physical things.**

```lua
koper.kontra.apply_force(id, fx, fy, fz)      -- continuous push
koper.kontra.apply_impulse(id, ix, iy, iz)    -- instant kick
koper.kontra.self_right(id)                   -- rotate upright
koper.kontra.destroy(id)                      -- delete the body, its blocks are gone
koper.kontra.restore(id)                      -- put the body's blocks back into the world

koper.physics.launch(entity, vx, vy, vz)
koper.physics.spawn_projectile({ entity_type = "minecraft:arrow", x = 0, y = 64, z = 0 })
```

`koper.physics.spawn_ragdoll` and `koper.physics.set_gravity_zone` are unsupported and raise descriptive errors. See [LUA_API.md](LUA_API.md).

Lifecycle events arrive on the normal bus:

```lua
koper.events.on("kontra_spawn",   function(d) end)
koper.events.on("kontra_tick",    function(d) end)
koper.events.on("kontra_destroy", function(d) end)
```

## From Java: the vehicle toolkit

`com.koper.koper_lib.physics.body` is the addon-facing side of khysics. It exists so a vehicle mod (including one ported from another ship engine) does not have to fake a physics tick from the 20 Hz server tick.

```java
KhysBody.Spot spot = KhysBody.at(level, helmPos);        // world pos, grid (block entity) pos, or assembled-from pos
KhysBody ship = spot.body();

ship.pusher((state, push) -> {                           // every 60 Hz physics step, physics thread
    push.cancelGravity();                                // hover
    push.localForce(new Vector3d(0, 0, throttle * state.mass() * 4));
    push.angularAcceleration(state.omega().mul(-2));     // damp the spin
});

ship.hold(force, torque);      // or: a steady push kept every step until changed, decided at 20 Hz
ship.kick(impulse); ship.kickAt(impulse, worldPoint); ship.spin(angularImpulse);
ship.gravityScale(0.5); ship.buoyancyScale(3); ship.damping(0.2, 0.2); ship.parked(true);
ship.blockMass(local, 12.0);   // reweigh one block in place
ship.stash().putString("mymod:name", "Boat");            // saved with the hull in kontras.bin
KhysBodyState s = ship.state();                          // last published state, server thread
```

**`KhysBodyState`** is one step of one body: origin, rotation, velocity of the centre of mass, angular velocity, centre of mass (world and body frame), mass, world inertia tensor about the COM, the gravity it feels, how much of it is in water, sleeping/aligned/parked, and the force khysics itself already applied this step (water, aero, held push). It has `toWorld`, `toLocal`, `velocityAt(point)` and `hullFacing(lookDir)`. Everything comes straight from Rapier, so nothing has to be differentiated from poses or re-summed from the weight book.

**`KhysPusher`** runs on the physics thread, not the server thread. It reads its own fields and the state it is handed and never touches the level, entities or block entities. Anything else it needs is sampled on the server tick into fields. An exception is logged once and that step's push is skipped. A pusher dies with its body; a body restored from disk comes back under a new id (`ON_RESTORE`) and needs its pusher re-attached, same as a seat.

One body can carry several pushers under their own names: `ship.pusher("balloon", pusher)` next to `ship.pusher("gyro", other)`. Their pushes add up every step. `clearPusher("balloon")` removes one; plain `pusher(p)` is the unnamed one (key `""`) and `clearPusher()` removes every pusher of the body, named ones included.

**`KhysPush`** collects one step's force and torque. Helpers: `force`, `torque`, `forceAt(force, worldPoint)`, `localForce`, `localForceAt`, `localTorque`, `acceleration`, `angularAcceleration`, `cancelGravity`.

Plain `applyForce` still lasts one physics step, a third of a server tick. Use `hold` or a pusher for anything continuous.

For a single impulse from a part attached to a body, `KoperPhys.applyLocalImpulseAtPoint(id, ix, iy, iz, px, py, pz)` takes both the impulse and its application point in body-local coordinates. Rapier resolves both against the current native pose when the queued command runs, preserving the real moment arm during translation and rotation. It returns `false` for invalid input, a missing body or an unsupported backend. `applyImpulseAtPoint` and `kickAt` continue to take world-space vectors and points.

On the elpe engine the pusher runs on the server tick with the last published state and its result is held for the tick; state there is estimated from the cached pose and the weight book (no spin, no wetness).

### Ropes

`KhysTethers` ties a point of a body to a world point, or to a point of another body, with a rope length:

```java
KhysTethers.tie("anchor:" + pos, shipId, localPoint, worldPoint, 6.0);   // body frame point, world point
KhysTethers.tieBodies("tow:1", tugId, tugPoint, bargeId, bargePoint, 4.0);
KhysTethers.setLength("anchor:" + pos, 3.0);                             // a winch
KhysTethers.untie("anchor:" + pos);
```

A slack rope does nothing. Past its length it pulls the point back along the rope like a very stiff spring with damping, scaled by the body's mass: a body bounces on it at 2.5 Hz and the damping (0.8 of critical) stops it within a swing. A body hanging in Mechanics Dream gravity stretches its rope by about a tenth of a block. A rope never pushes. A rope stretched past three times its length plus 8 blocks snaps (`snapped()`), so a teleported body is not flung back. It is a force on a pusher (`tether:<id>`), not an engine joint, because the engine holds jointed bodies rigidly on their joints every step and a rope has to be free while slack. A body that unloads and loads again gets its ropes back by itself. `ends(tether)` gives both ends in the world.

A plain `tie` lasts while the game runs. `tieSaved(id, body, local, world, length)` also writes the rope into the body's stash (`koperlib:tethers`), so it is saved with the body and tied again when the body comes back from disk. Before it is tied again every `addRestoreCheck((level, id, worldPoint) -> boolean)` is asked; a `false` (the anchor block is gone, say) drops it from the body for good. A snapped rope is untied on the next tick and `onSnap(tether -> ...)` hears it.

The client draws every rope of its dimension by itself. The server sends only what each rope is tied to and how long it is (`KhysTethersPayload`, when that changes); `KhysTethersClient` takes the ends from the bodies as they are drawn that frame, so a rope never lags its ship, and hangs it as a parabola by its slack, in straight pieces about 0.9 blocks long (3 to 24 per rope), a square cord 2 pixels thick in two alternating browns. It is meant to look like minecraft, not like a rope simulation.

`tieBodiesSaved(id, body, local, other, otherLocal, length)` saves a rope between two bodies on the first one, with the second one's uid (`koperlib.uid` in its stash), and ties it again once both are back. `tieWorld(id, level, a, b, length)` strings a rope between two world points: it pulls nothing and is kept in the world's data (`koper_lib:world_ropes`), passing the same restore checks for both ends when the server starts. `levelOf(tether)` gives a rope's dimension.

Players use ropes. `KhysRopeShape` is the hang shared by the server and the client, so what is drawn is what holds you. On the client `KhysRopeMoves` climbs: walk into a rope steeper than about 37 degrees and you hang on it; jump or forward climbs at 4 blocks a second, sneak holds still, otherwise you slide down slowly. `KhysRopeMoves.startRide(player)` rides the rope the player looks at within 4 blocks like a zipline: hanging 2.3 blocks under it, pulled downhill by gravity (24) and slowed by the air, up to 18 blocks a second, stopping at either end; jump lets go with a hop, sneak lets go. It works on a rope tied to a moving ship too. On the server `KhysRopes` sees a player whose body touches a rope: no fall damage and no kick for floating (`KhysRopes.onRope`, `touching`, `aimed`).

### Related hooks

* `KoperPhysicsEvents.ON_BLOCK_CHANGE(id, local, old, new)` fires for every block change on a live kontra, state flips included (a lever, a powered block). Use it instead of re-sweeping a hull on a timer.
* `KhysWeightBook.weigher(block, (state, bookMass) -> mass)` makes mass depend on block state. When such a block changes state on a live hull, only that block is reweighed.
* `KontraSeat.sneakToLeave(ticks)` makes sneak a control instead of an instant dismount; holding it `ticks` long still gets the rider off. `KontraSeat.pilotInput()` returns the rider's keys (forward, strafe, jump, sneak, sprint, `lift()`).
* `KontraSeat.riderPose(ox, oy, oz, model, clip)` moves the rider from the seat entity by that offset in the body's own axes and draws them in a player animation clip while seated (empty model or clip keeps the vanilla riding pose). Any mount can do the same by implementing `KoperRiderPose`; a held item's own player animation still wins.
* `KontraSeat.riderYaw(localYaw)` holds the rider's body facing that yaw (degrees) in the body's axes, turned with the vehicle, instead of following the camera. Only a look further back than 100 degrees drags the body along. `Float.NaN` (the default) leaves it free.
* A `KontraSeat` is not saved with the world, but vanilla saves a player's vehicle inside the player's data. A seat that comes back that way is bound to no body; it drops its rider and goes away on its first tick, and the mod seats the player again if it wants to.
* `KontraEntry.stash` is the persisted tag behind `KhysBody.stash()`. A split-off child starts with an empty stash; copy what it should inherit in `ON_SPLIT`.
* `KoperPhys.mergeKontraktion(server, keptId, absorbedId, absorbedPivot, keptTarget)` pours one whole body into another, the reverse of a split. Every block of the absorbed body moves into the kept one with its block entity and local data; `absorbedPivot` lands on `keptTarget` and the other blocks follow the nearest quarter turn between the two bodies, so the blocks are snapped onto the kept body's grid, unless every block is within `KoperPhys.EXACT_LANDING` (0.15 block, a bearing plate's 2 px fits) of where it physically stands: then the blocks keep their real place (two heads on facing bearings sit a plate off each other's grid). Every joint of the absorbed body is made again on the kept body with a new id, keeping its limits and velocity motor. Joint anchors and axes keep their physical place and are not snapped, so two joints that already hold the same axle keep agreeing about it. Position motors, blade settings and other per-joint state are not copied; the owner applies them again from `ON_MERGE`. A further overload takes `extraTurn`, quarter turns in the kept frame applied on top of the snapped turn (`KoperPhys.multiplyTurns(extraTurn, snapped)`); `snappedRelativeTurn` and `turnState` are public so a client preview can show the same landing. The overload with `keepRealPlace = true` keeps every block where it physically stands however far off the kept grid it is; the cells still follow the snapped mapping. It returns `MergeResult(blocks, joints)` with absorbed-local to kept-local positions and old to new joint ids, or `null` after logging an ERROR with the reason (a taken cell, two halves of one joint, no pose yet). Nothing changes when it is refused.
* `KoperPhysicsEvents.ON_MERGE_FOLD(kept, keptCell, absorbed, absorbedCell, turn, shift)` is asked during a merge for every absorbed block that would land on a cell the kept body already holds. `turn` is the snapped quarter turn (column j is where the absorbed body's axis j points in the kept frame) and `shift` is the absorbed cell's centre minus the kept cell's centre in kept-local blocks. A hook returns the kept cell's new local data with the absorbed cell folded in, or `null` when the cell is not its own or does not fit. The first non-null answer wins. It runs before anything changes and must have no side effects. A folded block is not added; its cell still appears in `MergeResult.blocks`, pointing at the kept cell. A cell with a block entity is offered as well; a hook that folds it takes over its contents, the block entity does not move. When no hook folds a taken cell, the merge is refused.
* `KoperPhys.shiftBlocks(server, kontraId, cells, dx, dy, dz)` slides some blocks of one body by a vector in the body's own frame; their cells stay the same, the body itself does not move. The collider, mass and clients follow. It returns `false` after logging an ERROR when the body has no pose yet or a cell is not one of its blocks, and then nothing changed. Mechanics Dream uses it to centre a welded wheel between the two bearings that hold it.
* `KoperPhysicsEvents.ON_TURN_STATE(original, turned, turn)` runs at the end of `KoperPhys.turnState`, after the `Direction` and `Axis` properties are turned. A block that keeps an offset of its own in other properties (a part sitting off its cell middle) returns `turned` with those properties turned too, or `turned` unchanged when the block is not its own.
* `KoperPhysicsEvents.ON_TURN_DATA(original, localData, turn)` turns a cell's local data when a merge moves the cell into a body turned against it. Data that keeps places inside the cell (micro pieces) is in the block's own frame and has to turn with the block. A hook returns the turned data, or `null` when the block is not its own; the first non-null answer wins. `KoperPhys.turnLocalData(state, data, turn)` runs the hooks; a hook that throws is logged as an ERROR and the data stays unturned.
* A joint can be born with body b turned against body a: `KoperPhys.setJointTurn(id, turn)` takes a quaternion with `v_b = turn * v_a` (`turn = q_b^-1 q_a` when the bodies stand as the joint should hold them) and `jointTurn(id)` reads it back, `null` for none. A merge gives every joint it makes again the absorbed body's turn, a split keeps it, and it is saved with the world, in `JointSnap.turn` and through `freezeAssembly`. `setJointTurn` returns false and logs an ERROR when the physics backend cannot turn a joint frame.
* `KoperPhysicsEvents.ON_MERGE(keptId, absorbedId, blocks, joints)` fires during a merge after the blocks moved and the new joints exist, and before the absorbed body is destroyed together with its old joints. Per-body and per-joint state should move to the kept body there; the destroy hooks that follow then find nothing left to throw away. The old joints still exist inside the hook and sit on the same anchors as their replacements, so a lookup by anchor done inside it can return an old one. Work that looks joints up again belongs on the next tick.
* `KoperPhys.worldToLocalPoint(wx, wy, wz, pos, rot)` and `worldVectorToLocal(x, y, z, rot)` turn a world point or direction into a body's local frame, the space of `blockOffsets` and joint anchors.
* `KoperPhysicsEvents.ON_LIFT_FROM_WORLD(level, id, entry)` fires once when `makeKontraktion` has lifted world blocks into a new body, never for a body restored from a save or split off another one. `entry.assembledFrom` maps each body-local position to the world cell it came from. Use it to carry along what belonged to those cells but is not a block.
* `KoperPhysicsEvents.ON_RETURN_TO_WORLD(level, id, entry, placed)` fires after a body was written back into the world as plain blocks (`tryRestoreToWorld`, `restoreToWorld`). `placed` maps body-local positions to the world cells that received a block. The body is already gone at that point, so things put into the world there are not captured by it again.
* `KoperPhysicalPos.worldCenter(level, pos)` (core API, `worldPoint` and `worldBottomCenter` alongside) gives the place in the world where a block on a body stands now. Block code on a body receives its address in the body's grid, around 20 million blocks out, as its `pos`. Teleporting a player to that `pos`, or measuring the distance from a player to it, therefore goes wrong. Positions outside any body come back unchanged, so the call is safe on every block. It answers on the server; the client keeps its own copy of each body.
* `KoperPhysicsEvents.ON_BODIES_SAVED(server)` fires right after the bodies were written, on every world save and on shutdown. Save what your mod keeps about bodies here, and anything it holds instead of a body (a carried machine): written at another moment, a crash leaves the two disagreeing and the machine comes back twice or not at all. Skip it while your own data is not loaded yet. If your mod moves blocks between the world and something saved in this hook, call `KhysSaveHold.moved(level, pos)` for each block first, so its chunk waits for the same save.
* `KoperPhysicsEvents.ON_JOINT_DESTROY(jointId)` fires when a joint goes away, before it is forgotten, so `jointSpecs()` still has it. It covers both paths: `destroyJoint` and the joints Rust drops together with a destroyed body (`dropJointsOf`). Omni hooks it to name who took a joint away.

**`getKontraVelocity` is not a speed.** It returns how far the body moved since the previous server tick, a 20 Hz delta in blocks per tick. Multiply by 20 for blocks per second, or read `KhysBody.of(id).state().velocity()`, which is the real velocity of the centre of mass from Rapier. Omni spent a day chasing tyres that "slipped at 0.4 m/s" when the car was doing 0.44 blocks a tick, which is 8.8 m/s.

`KoperPhys.buildMaterials(entry)` returns what `pushMaterials` sends to the engine without sending it: 15 floats per block (friction, restitution, wheel flag, axle, micro resolution and cells, collider offset, block offset) and 11 floats per collision box. The scene dump below uses it, so a replay sees exactly the materials the game sent.

## Commands

```
/koperlib physics make                    turn the wand selection into a kontraption
/koperlib physics list                    every live kontraption
/koperlib physics destroy <id>            delete it, its blocks do not come back
/koperlib physics land <id>               put its blocks back in the world, refused when the spot is blocked
/koperlib physics tp <id>                 teleport to it
/koperlib physics selfright <id>          rotate it upright
/koperlib physics aero <id> <mode>        low, correct or extreme; `default` drops the override
/koperlib physics aero default <mode>     server-wide mode for every kontra without an override
/koperlib physics seat <id> <x> <y> <z>   add a seat at a local position
/koperlib physics joint <a> <b>
/koperlib physics motor <jointId> <velocity> <torque>
/koperlib physics jstate <jointId>
/koperlib physics pause                   freeze the simulation
/koperlib physics resume
/koperlib physics step                    advance one tick while paused
```

These ship with Khysics (`KhysicsCommands`), as do `pos1`, `pos2`, `make <from> <to>`, `props`, `joints`, `ragdoll`, `facecull` and `break`. The developer module Koperstuff adds `giants` and `scene` to the same tree.

`pause` and `step` are the debugging pair. Freeze everything, step one tick at a time, watch what moves.

### Where the time goes

With `debugMode` on, the log prints one line a second per physics world:

```
[KhysProfile] world=1 kontras=7 step=3.41ms (sections 0.22 | fluid+aero 0.31 | solver 2.44 | joints 0.18 | post 0.26) serverTick=0.90ms
```

`step` is one 60Hz physics step on its own thread; `serverTick` is what the kontraption bookkeeping costs the server thread. If `step` is fine and the game still stutters, the physics is not the problem: look at `serverTick`, the render side, or something else entirely.

### Slow motion

Physics steps 60 times a second on its own clock. When a step costs more than the time it simulates, bodies move in slow motion while the rest of the game runs at full speed. The engine measures this and the log names it, always, without `debugMode`:

```
[Khysics] SLOW MOTION in physics world 1: bodies ran at 55% of real time for 2.01 s. Worst step 31.20 ms = commands 0.10 (3 of them) + terrain sections 0.40 + water/aero/pushes 0.90 + solver 28.70 + joint projection 0.20 + post passes 0.30 + snapshot 0.05. 42 bodies (40 awake), 18 joints, 310 pairs in contact. Server-thread physics bookkeeping averages 0.90 ms a tick
```

One line is written for every two second stretch that lost more than 5 % of its time. The largest part of the worst step is where to look: `solver` grows with pairs in contact and with joints, `water/aero/pushes` with wet blocks and aero surfaces, `terrain sections` with terrain arriving or changing, `commands` with what Java sent that step. No line means the physics thread kept up, and a stutter then comes from the server tick or from rendering.

With the environment variable `KOPER_CMD_LOG` set (in mechanics dream: `./gradlew runOmni -PomniCmdLog`), the physics thread prints every 600 steps how many commands of each kind it received. It is how a replay that behaves unlike the game gets compared with what the game actually sends.

### Replaying a scene offline

Omni (mechanics dream `OmniScene`) writes a failing build to `omni/scenes/*.json`: every body with its pose, velocities, offsets, masses, materials and collision boxes, every joint with anchors, axis, motor and limits, and the real terrain within 24 blocks. The Rust test `replays_an_omni_scene` rebuilds that world and steps it:

```
KOPER_SCENE=/path/scene.json cargo test --release -p koperlib-khysics replays_an_omni_scene -- --nocapture
```

`KOPER_SCENE_MOTOR=16.75:3120` switches the drive on for a scene taken before the engine ran, `KOPER_SCENE_RESEND=1` re-sends every motor once per server tick like the game does, and `KOPER_SCENE_REUPLOAD=1` uploads the floor again every step. `KOPER_SCENE_CONTACTS=14` prints, for the first 14 steps, the fastest bodies and the contacts that push hardest and lie deepest. Joints are made between unrotated bodies first and the dumped poses applied after, because joint anchors assume unrotated bodies at creation. The replay only covers the dumped terrain: a body that drives past it falls off, which is the replay's edge, not a bug.

When omni's watchdog sees a body go over 400 blocks/s or jump more than 40 blocks in a tick, it writes `omni/scenes/fling-<phase>-<id>.json` on its own. The poses in it are from the last tick the body was still calm (under 40 blocks/s, up to 10 ticks back), since a fling can build up over a few ticks, and it includes every body within 8 blocks. A joint that stays stretched for 5 ticks gets `stretch-<phase>-<id>.json` from the tick it started. The FAIL also lists the commands of any neighbour that was moving over 30 blocks/s, because that is usually what hit it. The FAIL line also carries the last twelve commands that body got through `KoperPhysBridge` (spawn, setTransform, block add/remove, impulses, joints with their anchors), recorded only when the JVM runs with `-Domni=true`. If the replay sits still, the cause was one of those commands, not the solver.

`solver` dominating with joints on the build means the extra solver iterations a joint asks for: `JOINT_SOLVER_ITERS` in `engine/koperlib-khysics/src/world.rs`. It multiplies the whole island's solver cost and it is set high (16) because that is what stopped bearings visibly wobbling. Lowering it is the first lever on a weak CPU, and it needs a wobble check on a real car afterwards.

## Block identity and synchronization

A kontraption block is keyed by its integer assembly-local position. Its floating-point offset from the body's centroid is render data. Do not reconstruct identity by rounding a render offset: live placement can make the two differ.

Spawn/geometry payloads carry local keys. Client maps, targeting, block entities and state updates use those keys. Pick shapes can differ from collision shapes through `KoperStateShape.koperPickShape`.

Pose updates and block-state updates are separate from geometry snapshots. Capability negotiation selects the compact snapshot path where supported, with a legacy spawn fallback. Content stamps and resynchronization requests repair mismatched client geometry.

Use `debugMode` in the Core configuration for diagnostics. Repeated mismatches need investigation; resynchronization does not replace correct block identity and transfer ordering.

## Which engine it runs on

Khysics is not welded to Rapier any more. Everything it needs from a physics engine is the
`PhysKoperer` interface in `physics/koperer/`, and two engines implement it:

| engine | what it is |
|---|---|
| **rapier** | the default. Full rigid bodies, real rotation, aero, water, splitting. Everything this document describes. |
| **elpe** | the cheap one, for servers with a lot of vehicles. Bodies slide and **never turn**; only a body on a revolute joint turns, around that joint's one axis. See [ELPE.md](ELPE.md). |

Pick one with `physicsBackend` in the khysics config, or in game:

```
/koperlib engine          # what is running, and what else is available
/koperlib engine elpe     # switch
```

The engine is bound to the world that was created with it, not to a global switch, so flipping
the backend only decides what **new** worlds get. Reload the world to move one across. This is
not a style preference: a Rapier world id is an index into a Rapier map and an elpe one is a raw
pointer, so handing one to the other engine used to segfault the game the moment the backend was
switched with a vehicle loaded. A world id nobody owns now routes to a no-op engine instead of a native.

If the requested engine has no native on this machine, KoperLib logs an error and uses whichever
one loaded, so a missing library downgrades physics instead of breaking the game.

Everything above the seam (render, client sync, seats, local grids, the Lua surface) reads
`KoperPhys` and never learns which engine answered. What elpe lacks is listed in its own
doc, and the short version is: no rotation, no aero, no water, no splitting.

## Saving and loading

Kontraptions go to `kontras.bin` in the world folder on every vanilla save, including autosave, and when the server stops. Details that matter when something comes back wrong:

* Nothing is written until the world's saved bodies have been loaded. Vanilla saves once while the world is still starting, and writing then used to put an empty file over everything.
* A world that had bodies keeps being written after the last one is gone. Otherwise the old file stayed and the removed bodies came back.
* The pose saved is the live one. Only a body at rest (under 5 cm of drift, same rotation) keeps the pose it settled in, so reloads do not add up settling drift. A spinning or sagging part used to keep a pose up to a block old and came back with its joint stretched.
* Files from format 10 on are restored exactly where they were. Older files still get each block lifted out of any solid terrain it sits in. That lift did not know a rotor sits in its bearing's cell on purpose, and it moved every rotor up a block on every load.
* Block states come back as saved and are not re-shaped. Leaves with no log in reach still decay later, like anywhere else.
* Air, and blocks whose mod is gone, are left out of a restored body, with a warning in the log. A body never holds air. Anything that tries to write air into one is refused and logged with a stack trace.
* Saved joints are rebuilt on the new ids. Each body is first moved onto its joint anchor if it is less than 4 blocks off, world joints first, then down the chains.
* A body that loses its last block through the grid (an explosion, a piston, a script `setBlock`) is destroyed at the start of the next tick. A block entity that does not fit its cell's block any more is dropped, not loaded onto the wrong block.

## Limits and how to get around them

**Redstone runs inside the body.** Levers, buttons, pressure plates, wire, repeaters, lamps, hoppers and other ticking blocks work on a body as they do in the world, also while it moves. A circuit on a body and one in the world only power each other while the body rests aligned on the world grid.

**Water stays on its body.** It can be poured, picked up, swum in and pumped, and it flows within the limits described under [water on a body](#water-on-a-body). It never leaves the body for the world by itself, and world water never joins it. **Workaround:** to move fluid between a body and the world use a bucket, or a pump from a mod that supports bodies.

**Block entities inside a kontraption tick, but not everything they expect is there.** A block entity that queries its neighbours will get answers from the kontraption's own block map, not the world. **Workaround:** `koper.bstate` is carried along correctly, so store the needed values there.

**World reads depend on the Java bridge.** Fullpack's `KoperPeekLua` replaces the native placeholder for `koper.world.get_block` with real world queries. Queries are synchronous and use the current script context; see [Lua reads and callbacks](LUA_API.md#reads-and-callbacks). Queries against moving local grids still need the correct context.

**Mass affects lift and acceleration.** Check mass, thrust and aerodynamic surfaces when a machine will not lift. Default mass is 1.0 per block, so a hundred block airship weighs 100 before any tuning. **Workaround:** write a weight book entry for every block the machine uses, and check `/koperlib physics list` which reports mass.

**Giant bodies have their own paths.** From `kontraHullMinBlocks` blocks (512 by default) a body stops using one collider and one rendered instance per block. See [Giant bodies](#giant-bodies) for what changes and what the limits are.

**Restitution and stacking do not mix.** Bouncy blocks in a tall stack jitter. **Workaround:** keep `restitution` low, near the 0.2 default, for anything structural.

**The simulation runs on its own thread.** Positions Java reads are from the last completed step, so a script reading a position immediately after applying a force sees the old value. **Workaround:** apply the force and read next tick.

**Disabling physics with saved bodies.** Disassemble bodies into ordinary world blocks before disabling physics if their blocks must remain accessible. `/koperlib physics land <id>` uses refusal-safe restoration and can refuse an obstructed or unsupported pose. `destroy` deletes the body; it does not put its blocks back.

## Current 26.3 compatibility limits

Buckets, flowing water, swimming and pumps work on bodies, see [water on a body](#water-on-a-body). Sloshing, spilling and pressure are not simulated.

Entity queries and block contact callbacks have targeted grid-space repairs. Crop hydration, hanging entities, arbitrary rotation, fast movement and third-party transfer/component lifecycles still require their own checks. Large-object memory, bandwidth and LOD work remains open.

Create trains run on bodies. Stations and their screens work on a body, tracks laid on a body or lifted onto one form a track graph there, and a train built there drives from its controls or a schedule while the body moves or turns. Graphs and trains survive a reload, because a body keeps its id across a save.

Rail ends that meet join into one network, so a train can run from world track onto a body and back. The ends must be within 0.75 block of each other and pointing at each other, on a body moving under 1 block per second. The rails part again when the body moves more than 1.25 blocks off. A train on the rails when they part detaches from the track.

The assembly screen of a station has a switch for physical trains, on world track and on a body. Every carriage then becomes a body that follows the rails, with real collisions. It derails when pushed 2 blocks or 30 degrees off its rail position, when it collides with another train, or on a curve taken too fast. What lies under the line of its track, up to half a block above the rail, does not collide with a carriage on the rails, so a long floor can pass the bank of a ramp; anything higher still does. A derailed train stays a wreck under full physics. A wrench on the wreck followed by a click on track in the world, at most 32 blocks away, flies it back onto the rails. A wreck that lost its running gear stops being a train and stays as plain bodies. A train that reaches the dead end of its track faster than about 3 blocks per second runs off it as a wreck and keeps its speed, where Create would stop it on the spot. A wreck that has been off its track, lifted away or pushed aside, and is then put down on track goes back on the rails by itself: every wagon has to lie still, rolled less than 15 degrees and tipped along its length less than 35, with its running gear over the rail and within 12 degrees of it. The `trainAutoRerail` setting switches this off. A wreck lying where it crashed, still on its track, stays a wreck until a wrench. While a physical train is on the rails, each of its wagons carries an invisible barrier block where each bogey is, so the bogeys collide: a block on the rails at wheel height stops the train and derails it, and players and bodies bump into them. The barriers are taken out before the train goes back to blocks at a station and when its bodies stop being a train; on a wreck the real bogeys take their cells. At a station on world track it disassembles back into the world, unless something occupies the cells; on a body's track it refuses to disassemble.

Known limit: a train standing across a joint between world and body rails when the world is saved does not load back correctly.

Super glue follows its blocks. Glue applied on a body is stored with the body. Glue applied in the world moves onto the body when the glued blocks are lifted into one, and returns as ordinary Create glue when the body is set down as blocks. Holding super glue outlines the glue of nearby bodies like Create outlines glue in the world. Punching a glued body block with super glue in hand removes that glue and leaves the block; with super glue in hand a punch never breaks a body block. In survival the punch takes as long as mining the block would.

An encased fan on a body pushes the body the opposite way from its air. A fan at 256 RPM holds up 8 mass units at sea level, and the push grows linearly with its speed and thins with the dimension's air like balloon lift. The force sits at the fan, so a fan away from the centre of mass also turns the body. A stopped or overstressed fan gives no push, and neither does a fan whose outlet is covered by a full block of the same body. The air current itself still acts in the world as Create's does.

A fan's air also pushes the first body it meets, whether the fan stands in the world or rides another body. The push sits on the cell the air hits and points along the air. Right in front of the fan it is as strong as the fan's own thrust, it fades linearly to nothing at the end of the fan's range, and it thins with the air. A full block of the world stops the air, and a fan riding a body never blows its own body.

A portable storage interface on a body docks with a stationary one in the world the way a contraption's does. The two must face each other along one world axis with a gap of up to two blocks, and the body must move slower than 1 block per second. The body's interface may be turned up to about 18° off the axis. While docked, an item interface in the world exposes the body's chests, barrels, shulker boxes and vaults, and a fluid interface exposes its fluid tanks, so funnels, chutes, hoppers and pipes at the station load and unload the body. A redstone-powered station interface does not dock. The connection is held one tick at a time: when the body leaves or turns away, Create's own timer lets it lapse and the station shows nothing again.

Create integration is still experimental and deferred as a release guarantee. Conditional
26.3 adapters now share renderer-frame lifetimes, foreign Kodel model scenes and owned
interaction views. The supplied Create Fly build has focused client/server fixtures;
see [diagnostics and reproduction](KHYSICS-DIAGNOSTICS.md#exercise-shared-create-contracts).
Fluid tank multiblocks placed on a body reach clients with their final shape. Open pipe
ends on a body drain from and pour into the world cell they physically occupy. Steam
engines on bodies run as in the world, also when the engine is put onto a tank that pipes
already fill: a tank that turns into a boiler and back swaps the handler pipes feed, and
Create Fly kept feeding the old one, in the world as well, until KoperLib drops the pipes'
cached handler at that moment. Tanks and vaults moved onto a body notice the move and re-form
their multiblock there, even when they were assembled in the tick they were placed. Block
entity renderers on a body are asked `shouldRender` first, as in the world; a steam engine
without its shaft crashed its renderer before. These checks do not establish full Create
compatibility.

## Giant bodies

A body with at least `kontraHullMinBlocks` blocks is a giant. Its blocks, ids, offsets and saved data stay what they were. Three things change, and all three cost per chunk instead of per block.

**Collision.** Blocks merge into boxes per 16x16x16 cell chunk and per friction and restitution pair, and each group is one engine collider. Mass and inertia are still summed block by block, so a giant weighs and turns like the same blocks did. Editing a block rebuilds one chunk. Stairs, slabs, micro blocks and wheels keep their exact shapes inside the group. A body that grows past the line changes over once and stays changed.

**Forces.** Water and hull drag read one sample per 4x4x4 corner of a chunk. The anti-clip rescue reads the corners of the merged boxes.

**Rendering.** On Vulkan, chunks are baked into meshes in the body's own space on worker threads, and drawn natively. A frame costs one matrix per body plus culling per chunk, and the Java side does no work per block. Without the native draw (OpenGL, a shader pack holding the frame, `rendering` set to `vanilla`) the same bakes go through Minecraft's moving block render types. Shaders see them, and every visible quad costs CPU each frame. Fluids, blocks with their own renderer and blocks with local data stay on the per-block path.

Level of detail works per chunk: full blocks up to `kontraLodStart`, then cells of 2, 4 and 8 blocks at each doubling of that distance, and nothing past `kontraRenderDistance`. A cell is drawn as one box around the blocks in it, and each side of the box shows the block most common on that side, so a coarse level loses texture and shape detail but does not grow past the blocks of that cell. Full detail that nobody can see gives its video memory back and is baked again on the way back.

### Settings

Video Settings has a **Khysics...** button with presets from Potato to Ultra and these values. They live in `config/koperlib/khysics.json`.

| Key | Default | Meaning |
|---|---|---|
| `kontraHullMinBlocks` | `512` | Minimum body size for merged collision geometry and native hull rendering. The settings screen offers thresholds as low as `32` for scenes with many small bodies. `0` keeps per-block colliders. The collision threshold applies to worlds opened afterwards |
| `kontraLodStart` | `192` | Distance in blocks where level of detail starts. The first value to lower on a weak machine |
| `kontraRenderDistance` | `1024` | Distance past which chunks of a giant are not drawn. `0` is no limit |
| `kontraSimulationDistance` | `0` | Distance from every player past which a whole machine stands still and keeps its motion for later. `0` is no limit |

### Limits

* A giant's world cells (redstone against the world, walking on it as real blocks) exist only while it rests aligned on the world grid. Above 2048 blocks they are dropped while it moves or rests rotated. Wiring inside the body keeps ticking.
* A giant waits in the air, motion kept, while under a quarter of the terrain sections around it are known. A body partly over unloaded chunks keeps moving, so terrain loading in under that part can push it.
* Grass and leaf tint is read once per block state, so a giant does not change colour with the biome below it.
* Host world light is sampled once per chunk.
* Coarse levels of detail show the most common block of each cell, stretched.

**These two need the developer Koperstuff module** (built from source, not published), they are not in the Khysics jar. `/koperlib physics giants spawn <count> <blocks> [airliner|bus|slab]` spawns test fleets, with `fly <speed>`, `stop`, `stats` and `clear`. `/koperlib physics giants jenga <layers> [scale]` builds a tower of separate bodies in front of the player, three planks a layer, each plank 9 x 3 x 2 blocks times the scale, and `knock` takes two planks out of a low layer so the tower comes down by itself. `/koperlib physics giants jenga small <layers> [towers]` builds Sable-sized pieces of 3 x 1 x 1 blocks instead, in a grid of towers (36 towers of 93 layers is 10,044 bodies), and `knock` then takes two pieces out of every tower.

*Claude AI used for documentation.*

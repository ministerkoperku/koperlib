# Kodel

`.kodel` is a single binary container for a low poly model: geometry, skeleton,
animations and texture in one zip. KoperLib reads it in Rust through Panama and falls
back to Java when the native is missing.

The format reference and authoring tools are kept in the Kopermod repository under
`kodel/SPEC.md`, `kodel/python/` and `kodel/blockbench/`. Use the reference version
matching the installed runtime.

Kodel is KoperLib's only model system. It draws model blocks, fullpack and Java mobs,
armour, item icons and the optional player model, and supplies bone hitboxes, bone
anchors and physics shapes. The older KGecko module was removed in October 2026; pack
json written for it keeps working, because Kodel reads the same keys and converts
Bedrock geometry on load (see [Geo files in a pack](#geo-files-in-a-pack)).

## Contents

1. [The layout](#the-layout)
2. [Where models live](#where-models-live) and [geo files in a pack](#geo-files-in-a-pack)
3. [Posing](#posing)
4. [Entities](#entities) and [choosing a clip](#choosing-a-clip)
5. [Blocks](#blocks) and [blocks bound from the pack](#blocks-bound-from-the-pack)
6. [Armour](#armour), [item icons](#item-icons), [the player model](#the-player-model) and [player animations](#player-animations)
7. [Bone hitboxes](#bone-hitboxes), [combat](#combat) and [bone anchors](#bone-anchors)
8. [Converting](#converting), [Kender](#kender), [Native](#native)
9. [Settings](#settings), [checking a model](#checking-a-model), [limits](#limits)

## Foreign model scenes

CORE's client-only `KenderModelScene` lets a moving assembly draw existing Kodel block
bindings without acquiring a native physics body or duplicating the model renderer.
Kodel installs the provider during client initialization; addons use the port rather
than replacing that provider.

1. Acquire `owner(namespace, identityUuid)` for the assembly. Keep a stable identity
   within its lifetime; the port also supplies a world/resource session and generation.
2. Extract a `Context` with that owner, the block's local cell and state, packed light,
   ARGB tint and a pose mapping the block corner into camera space. Subtract double
   world coordinates before converting the transform to floats. Apply the parent and
   child transforms once; Kodel adds the binding's facing and authored base transform.
3. Submit the context to an `OrderedSubmitNodeCollector` on the client/render thread.
   `SUBMITTED_CPU` means geometry was queued through Minecraft's render graph, including
   when Minecraft uses Vulkan. `UNHANDLED` means the state has no suitable binding;
   `UNAVAILABLE` means its owner/provider or model resources cannot serve the submission.
4. Call `dispose(owner)` when the assembly unloads. Reacquiring the same identity starts
   a new generation, so old extracted contexts cannot revive it. World changes and
   resource reloads clear the session and animation clocks.

Contexts copy positions and poses, including when the pose accessor is called. The
provider owns animation clocks per owner and local cell. Foreign scenes currently use
the shared CPU emitter and state-selected clips; native instancing, position-specific
local data and external manual/redstone animation triggers are not part of this port.
Create's base contraption renderer uses it for bearing and pulley children, including
children carried by physical grids. Other machine behavior still needs its own tests.

## The layout

A `.kodel` is a zip. Any zip tool opens it.

```
my_model.kodel
  manifest.json          metadata and the entry index
  model.bin              geometry and skeleton
  animation.anim.bin     clips, optional
  texture.png            optional, 0..n
```

`manifest.json` names the other entries and carries `frame`, the atlas size the face UVs
are measured against. `model.bin` deliberately does not store that number, so anything
writing a container has to fill `frame` in. `KodelPackager.pack(model, clips, png, name)`
takes the live model and fills it in, which is the reason that overload exists.

## Where models live

Drop them in a fullpack:

```
my_pack/
  kodel/
    kopertrex.kodel
    ritual_table.kodel
```

Everything else asks for them by bare name, no extension and no namespace:

```java
KodelBook.Entry entry = KodelBook.get("kopertrex");
```

`KodelBook` searches every enabled pack source, parses once, and keeps the rest pose, the
resolved animation tracks and the bone hitboxes next to the model. A model that fails to
parse logs an error naming the file, poisons its own name and nothing else, so one broken
file cannot take the renderer down with it. `KodelBook.clear()` runs on resource and
fullpack reload; `KodelBook.forget(name)` drops one model.

## Faces without UV

A face with an empty UV rect (no `uv` entry in a per-face cube) is not drawn. Editors export a one-sided
plane this way, for example the glow around a redstone torch.

Blocks draw each face from both sides by default. `"render_type": "cutout_cull"` hides a face seen from
behind, which is what a glow made of inward planes needs. Such a block draws on the custom geometry path.

## Which texture draws

Blocks, items, worn armour and mobs all pick their texture through `KodelTextures.of(model, named)`,
where `named` is the binding's `texture` or `armor_texture`:

* A texture named after the model is the model's own skin. For model `haybot` that covers
  `haybot`, `entity/haybot` and `item/haybot_model`. When the `.kodel` carries a png, that png
  draws, even if the pack also ships a png under that name. A model exported from an editor
  brings its skin along, and a loose png left over from an older export cannot override it.
* A texture with a different name is a variant skin on a shared model, for example
  `"model": "drill", "texture": "drill_l2"`. The pack png draws.
* A `.kodel` without a png always draws the pack png. If neither exists the log names the model.

A changed `.kodel` shows its new png after a resource reload (F3+T).

To draw the pack png instead whenever the pack ships one, set `"textureSource": "pack"` in `config/koperlib/kodel.json` (default `"kodel"`) and reload resources. A model with only one of the two draws that one either way.

A resource pack replaces the texture of any model with `assets/koperlib/textures/kodel/<model>.png`, which wins over both the png inside the `.kodel` and the one its binding names. Fullpack entries in the resource pack list are always on, but a resource pack can stand above them.

## Geo files in a pack

A fullpack may still ship Bedrock geometry instead of a `.kodel`:

```
my_pack/
  models/frost_wolf.geo.json        (or geo/frost_wolf.geo.json)
  animations/frost_wolf.animation.json
  textures/entity/frost_wolf.png
```

Fullpack hands these files to `KodelGeoSources` by base name, and the first
`KodelBook.get("frost_wolf")` converts them through `KodelConverters` into the same
container a packed `.kodel` would be. The clips come from the `.animation.json` of the same
base name. A packed `.kodel` of the same name always wins, so converting a model by hand
changes nothing for the json that uses it. `.geo.hjson` is read as well.

## Posing

```java
float[] bones = KodelBook.pose("kopertrex", "walking_animation", seconds, reusableBuffer);
```

Sixteen floats per bone, column major. Pass a buffer that is big enough and it gets
written into rather than replaced. An unknown clip name gives the rest pose instead
of nothing, which is easier to debug on screen than an empty model.

`KodelAnimationController` is an optional playback head: loop, hold or once,
speed, reverse, and it folds time into the clip domain. One head per animated
object.

## Entities

A fullpack entity draws its `model` through `KodelMobek`:

```json
{
  "max_health": 30,
  "model": "frost_wolf",
  "texture": "frost_wolf",
  "idle_animation": "idle",
  "run_animation": "run",
  "attack_animation": "attack",
  "death_animation": "death",
  "spawn_animation": "emerge",
  "color": "#bfe6ff"
}
```

The named clip fields pick what plays in the common situations. `preset_animations: true`
fills any blank one with the Blockbench defaults (`idle`, `walk`, `attack`, `death`);
without it a blank field means no clip. `color` / `colors` tint the whole model, which saves
recoloured copies of one mob. The render box is widened by the model's own size, so a big
model does not blink out at the edge of the screen.

Java mods register `KodelMobek` directly, or go through `KodelEntityBridge` without naming
any Kodel type.

### Choosing a clip

Highest first:

1. a clip a script asked for with `entity:play_animation`, for its hold time (the server
   sends `KodelClipPayload`; the client lets it expire on its own)
2. the first matching `animation_conditions` rule
3. `death_animation` while dying
4. `run_animation` once the mob moves faster than a small threshold
5. `idle_animation` otherwise

`attack_animation` is laid over the base clip on the bones it owns, starting when the mob
swings and playing to its end, so a jaw can bite while the legs keep walking. A forced or
ruled clip owns the whole body and suppresses the attack overlay. Clip changes cross-fade
over 0.2 s, and clips whose names read like locomotion (`walk`, `run`, `swim`, `fly`,
`crawl`) advance with the distance walked rather than the clock, so a mob does not
moonwalk.

```json
{
  "animation_conditions": [
    { "when": "health_below", "value": 5, "play": "limp" },
    { "when": "in_water",                  "play": "swim" },
    { "when": "always",                    "play": "idle" }
  ]
}
```

Conditions are evaluated on the client, where everything they ask about already is:
`always`, `health_below`, `health_above`, `health_percent_below`, `on_fire`, `in_water`,
`in_lava`, `on_ground`, `in_air`, `sneaking`, `sprinting`, `attacking`, `dying`, `moving`,
`still`, `baby`, `invisible`, `riding`, `just_spawned`. First match wins, so put `always`
last. An unknown `when` behaves like `always`, which makes a typo show as a stuck pose
rather than a silently ignored list. `spawn_animation` is a `just_spawned` rule covering
the first 40 ticks.

### Spring bones

A Java mod can hang springs on bones of a `KodelMobek` with `jiggle(List<KodelJiggle.Spring>)`.
After the clip is sampled every spring bone is turned toward a damped tail point that lags in
the world, so an antenna or a tail swings when the mob starts, stops, turns or lands and settles
while it walks at a steady speed. Each mob keeps its own springs; children of a spring bone ride
along. `Spring.of(bone)` gives the defaults (stiffness 150, damping 8, gravity 0.3, limit 70°).
Springs naming a bone the model lacks are skipped. Nothing is sent over the network, every
client swings what it draws.

`gaitPace(float)` scales how fast the walk clips step against the distance walked; 1 is the
vanilla limb swing. A mob that moves faster than its clip was made for looks frantic at 1, a lower
pace calms the legs at the cost of a little foot slide.

`modelScale(scale, lift)` draws the model that many times its size (a baby is half of that) and
raises it by `lift` blocks before the scale, for a model built round its middle whose bottom hangs
below its origin. Bone anchors and the culling box grow with it; the hitbox is the entity type's.

`turns((mob, partialTick) -> Map<String, Quaternionfc>)` turns bones from code on top of whatever
clip plays, asked every frame: each rotation is in the bone's own frame, about its pivot, and
whatever hangs on the bone turns with it. A scanner aimed at a spot or a turret at its target.

## Blocks

A block entity implements `KodelKlocowy` and says what it wants drawn:

```java
public class RitualTableEntity extends BlockEntity implements KodelKlocowy {
    @Override public String kodelModel()      { return "ritual_table"; }
    @Override public Identifier kodelTexture() { return MY_TEXTURE; }
    @Override public String kodelClip()       { return active ? "spin" : null; }
    @Override public float kodelScale()       { return 1.5f; }
}
```

and gets registered like any other renderer:

```java
BlockEntityRenderers.register(RITUAL_TABLE, ctx -> new KodelKlocRender<>());
```

`KodelKloc` is the transform underneath, usable on its own for item icons, kontraptions
or anything else that needs a model on a block. It puts the model at the centre bottom of
the block and turns it to whatever `HORIZONTAL_FACING` or `FACING` says, rotating around
the middle of the block rather than its floor so a wall mounted model does not swing out
of its own hitbox. The same transform is available as a plain `Matrix4f` from
`KodelKloc.placement`, which is what the hitbox path uses, so the boxes and the pixels
cannot drift apart.

## Armour

An armour item says what it wears in its own json:

```json
{
  "type": "helmet", "slot": "head",
  "model": "fine_armor", "armor_texture": "fine_armor",
  "armor_bones": { "bipedHead": "head", "bipedBody": "body", "armorHead": "none" }
}
```

`armor_bones` maps a bone on the worn model to a limb on the wearer. Every bone then
moves by the amount its limb has moved away from rest, so at rest the armour sits
exactly where it was authored and nothing doubles up, and a sneak or a swing carries it
along. A value of `none` pins a bone where it is. Leave the map out and the bone names
are matched by ear instead.

`KodelZbrojaLayer` is added to every humanoid renderer (players, zombies, skeletons) by a
mixin, and the flat vanilla piece is skipped for items it draws. `render_bones` limits what
a slot draws, so one model serves a whole set (the helmet says `["Head"]`, the chestplate
the torso bones); without it every piece draws the whole model on top of the others.
`bone_placement` nudges individual bones, `armor_scale`, `armor_offset` (default
`[0, 1.5, 0]`) and `armor_rotate` move the whole thing, `armor_animation` loops a clip on
the worn model while the body still drives it, `dyeable` follows the dyed colour and
`color` tints it. A bare `armor_texture` name is `textures/entity/<name>.png`; a name with a
slash is under `textures/`. With fullpack installed the bindings come from its item
registry, so they use the item's real id.

## Item icons

```json
{ "type": "sword", "model": "great_sword", "item_display": "model",
  "item_scale": 0.9, "item_offset": [0, 0.05, 0] }
```

`item_display: "model"` swaps the flat sprite for the model in the inventory, on the
ground and in hand; model blocks get the same automatically. Such an item is shown and held with a block's display
transforms. `item_base` names a model whose `display` transforms are used instead, so a tool can
be held like a tool: `"item_base": "mymod:item/scanner_held"` with a
`models/item/scanner_held.json` of `{"parent": "minecraft:block/block", "display": {...}}`. The item model type is
`koperlib:kodel` (`koperlib:kgeo` in older item json still works). An armour model is
fitted to the icon using its `render_bones`, then nudged by `item_scale` and `item_offset`.

An item registered in Java has no pack json to carry `item_display`. Call
`KodelZbrojaBook.handModel("mymod:my_item", "my_model")` on the client and point its
`assets/mymod/items/my_item.json` at the model type yourself:
`{"model": {"type": "minecraft:special", "base": "mymod:item/my_item_base", "model": {"type": "koperlib:kodel"}}}`,
with the base model holding the `display` transforms as above. Pack item json for the same id wins.

`KodelItemRenderer.fadeInFirstPerson(model, opacity)` makes a model item see-through while the local
player holds it in first person. The supplier gives the opacity, 0 to 1, for each frame. Other players'
copies, icons and the item on the ground stay solid.

An item json may carry the `display` block itself, in vanilla's format. It sits on top of the
base's transforms per context, so an item can move only its first person hand:

```json
"display": {
  "thirdperson_righthand": { "rotation": [0, 90, 0], "translation": [0, 2, 1], "scale": [1, 1, 1] },
  "firstperson_righthand": { "translation": [1, 1, -1] }
}
```

The client command `/kodelitem` places the held item live, like Blockbench's display editor
does for plain models. `/kodelitem display <context> rotation|translation|scale <x> <y> <z>`
changes one value, `/kodelitem display <context> reset` drops a context, `/kodelitem show`
prints the current block. Every change reloads the resources and prints the `display` block;
clicking it copies it for the item json. Contexts: `thirdperson_righthand`,
`thirdperson_lefthand`, `firstperson_righthand`, `firstperson_lefthand`, `gui`, `ground`,
`fixed`, `head`.

## The player model

`playerModel` in `config/koperlib/kodel.json` replaces every player's model with a Kodel
model wearing that player's own skin; `playerModelAnim` loops a clip on it while the body
drives the limbs the same way it drives armour. `KodelPlayerModel.set` does the same from
code. A name that no pack provides is logged once and players stay vanilla.

## Player animations

A player animation is a `.kodel` with the humanoid skeleton under Bedrock's bone names, posed
on the vanilla player model. Nothing replaces the model, so other mods that pose the player
keep working on every part a clip leaves alone.

| Bone | Parent | Pivot (Bedrock space) | Moves |
|---|---|---|---|
| `body` | none | 0, 24, 0 | body |
| `head` | `body` | 0, 24, 0 | head and hat |
| `rightArm`, `leftArm` | `body` | -5, 22, 0 and 5, 22, 0 | arms and sleeves |
| `rightLeg`, `leftLeg` | none | -1.9, 12, 0 and 1.9, 12, 0 | legs and trousers |
| `rightItem`, `leftItem` | the arm | -6, 12, -2 and 6, 12, -2 | the held item |
| `camera` | none | 0, 26, 0 | first person field of view |

A clip moves only the bones it keys and their children; the others keep vanilla's walk, look
and swing. A clip starting from vanilla fades in over 0.12 s, one clip into the next cuts
over. The pivots are the vanilla parts' own, so a bone keeps its place while it turns.

While a clip plays and the skeleton has an item bone, a held item with a `.kodel` model is
drawn exactly as the Blockbench preview shows it: its cubes' box centred on the item bone's pivot,
its biggest side `item_scale` blocks (0.9 when unset), then moved by the deepest bone under the
item bone (`rightItem_motion`, which the exporter writes with the pivot of the preview group that
was animated), or by the item bone itself when it has none. Other held
items keep vanilla's hand and the item's `display` placement and get the bone's motion on top.
A player clip can move the held item's own parts: a track named `item.<bone>` moves that bone of
the item's model (its positions are in the player model's pixels, as the preview shows them).
The exporter writes these from the preview's animated groups. Without such tracks, a held
`.kodel` item that has a clip under the same name as the player's (`shoot`, `reload`) plays it in
step.

### Playing a clip

An item json binds clips to holding and using the item:

```json
"player_animation": { "model": "player_potato_gun", "hold": "hold", "use": "aim",
                      "follow_look": ["rightArm"], "first_person": true }
```

`hold` plays while the item is in either hand, `use` while it is being used. Three more keys
play once on the way: `equip` when the item comes out, `use_start` when a use begins, `use_end`
when it stops, each before the clip that follows. In the hand on the left (offhand, or a left
handed player) every clip plays mirrored. Bones in
`follow_look` and everything under them turn with the head: up and down about their own pivot,
sideways (the head turned against the body) about the neck, so an arm aims where the player
looks and two hands stay on one gun. A clip played by the server takes the `follow_look` of the
held item of the same animation. In first person those bones stay fixed in the view, exactly as
the Blockbench first person preview shows them, and the body faces where the camera does. `first_person` (default true) lets the clip draw first
person when it has no first person version.

The server plays a clip on a player for that player and everyone tracking them:
`KodelPlayerAnims.play(serverPlayer, "player_potato_gun", "shoot", KodelPlayerAnims.ONCE)`.
`LOOP` repeats, `HOLD` stays on the last frame until `KodelPlayerAnims.stop`. A played clip
wins over held and used items.

The client command `/kodelanim` tries clips on the local player only:
`/kodelanim play <model> <clip> [once|loop|hold]`, `/kodelanim stop`,
`/kodelanim clips <model>`, and `/kodelanim reload`, which reads every `.kodel` again from
disk so a new export shows without a restart. A development run can read `.kodel` files
straight from a mod's source checkout: `-Dkoperlib.kodelSources=<dir>` (several joined with the
path separator) names fullpack roots searched before the installed packs.

### First person

First person comes from the same skeleton, seen from the eyes. The views are told apart by
the clip's name: `<clip>` plays in both, `<clip>_fp` only in first person, `<clip>_tp` only in
third person. A bound or played name `aim` picks `aim_fp` in first person and `aim_tp` in third
when those exist, else `aim`; a view without any of them is left to vanilla. The arms the clip
moves and the held items are drawn; an arm the clip leaves alone is not. Items are held with
their third person placement, since a model hand holds them.

The `camera` bone does one thing: in first person its scale multiplies the field of view.
Keyed to 0.6 the view zooms in (aiming down the sights), 1 or unkeyed changes nothing. Its
position and rotation are not read.

### Blockbench

`aq/kodel/blockbench/kodel_player.js` adds File > New > Kodel Player Animation (the skeleton
above with a stand in skin and a stand in stick in the right hand), Tools > Kodel: Hold Item
(a `.kodel` item centred on the hand and sized like in game, a preview that is never
exported; the exact placement is the item's `display`), Tools > Kodel: Drop Held Items,
Animation > Kodel: Clip View (renames the selected clip for both views, first person only or
third person only) and View > Kodel: First Person View. Export with File > Export > Kodel model from `kodel_exporter.js`,
which has to be loaded as well.

`KodelPlayerAnim.applyClip(model, animation, clip, seconds)` poses any `HumanoidModel` from a player animation, for a mob that shares a player's clips. It returns false and logs an error once when the clip is missing.

`KodelEntityRender.Poza` has two more fields for code that draws its own entity: `turns` (bone name to rotation, about the bone's pivot and with its children, on top of the clip) and `translucent` (draws blended, the alpha of `tint` counts, skips the GPU path).

## Bone hitboxes

Name a bone so that it contains `hitbox` and it becomes an oriented box wrapping that
bone's cubes.

```java
List<KodelHitboxer.Obb> boxes = KodelBook.hitboxes("kopertrex", bones);
KodelHitboxer.Obb hit = KodelHitboxer.pick(boxes, ox, oy, oz, dx, dy, dz);
```

These are computed from the posed bone matrices, so they follow the animation rather than
sitting at the bind pose. Pass the rest pose when only the bind shape is needed.

A box is a centre plus three half axis vectors, so a rotated bone gets a box that turns
with it instead of a fatter axis aligned one. `contains` and `raycast` work in the same
space the boxes are in, which is model space pixels; `KodelKloc.worldHitboxes` lifts them
into world blocks around a `BlockPos`.

`KodelHitboxer.bounds` gives a model space aabb around every box, which is the right input
for culling, because a kodel mob is routinely much larger than whatever aabb its entity
type claims. It returns null when the model marks no hitbox bones at all, and that null
means keep the existing culling.

## Combat

Two entity json keys turn the model into the thing that gets hit:

* `"obb_hitboxes": true` makes picking (melee, projectiles, the crosshair) test the
  model's `hitbox` bones instead of the entity's aabb, at the rest pose. A shot through
  the aabb that misses every box does not hit; a box outside the aabb still does.
  `/koperlib obb` draws the boxes.
* `"hitbox_bones": { "head": { "width": 0.5, "height": 0.5, "depth": 0.5, "damage_multiplier": 2 } }`
  puts damage boxes on bones. The client sends the bone it hit (`KodelBoneHitPayload`)
  and the server applies its own multiplier for that bone, so a client cannot claim a
  bigger one.

Java mods bind a type with `KodelEntities.bind(type, model, obb, boxes)`.

## Bone anchors

Effects and attachments pinned to a bone (`KoperBoneAnchors`, KFX `Bone` anchors) are
published by the Kodel mob renderer. Only bones somebody asked for are computed, and a
pose older than one frame expires, so something pinned to a mob that stopped rendering
lets go. The server can list a model's bones (`entity:get_bone_transforms`) but not their
live pose, which exists only where the model is drawn.

## Blocks bound from the pack

A block json's `kender` object already says which model a block draws, so kodel reads
that rather than asking for a second spelling of the same thing:

```json
{
  "kender": {
    "model": "wheel", "texture": "wheel", "render_type": "cutout",
    "rotate_by": "facing", "rotate_by_base": "north",
    "offset": [0, 0, 0], "bones": ["bone"]
  }
}
```

`rotate_by` names a blockstate property and `rotate_by_base` the facing the model was
authored for, so a floor mounted part says `"up"` and does not spin like it was drawn
facing north. Left out, it is `"facing"`, as block json has always meant: a block with a facing state
turns with it. `"rotate_by": false` keeps the model as authored, and `horizontal_facing`
reads as `facing`. A block with an int state named `roll` (0 to 3) is also turned a quarter per step about the axis it was authored facing, before `rotate_by`, for example a pipe bend turned toward the side it leaves by. The hitbox turns with it. `bones` limits what draws, which lets two blocks share one model file.
`item_bones` optionally supplies a separate bone list for the inventory and held item.
For example, a lift foot can draw only its mast in the world while
`"item_bones": ["vis", "bottom", "mid", "top"]` includes its platform in the item.

`KodelBlockBook` reads the rest of the object as well and `KodelBlockRenderer` draws every
placed model block from it: the centre-bottom placement, `KoperStateOffset`, `rotate_by`,
the json `offset`, `scale` and `rotate`, then the bone pose from the clip (`animation`,
`clips`, triggers) with the procedural `anim` ops stacked on top. When a trigger switches the clip, the block
blends from the old clip, still running, into the new one over 0.35 s. `shift`, `stretch`,
`spin`, `hold`, `sway` and `bob` work on the world and on a moving kontraption alike. `shift`, `stretch` and `spin` take `by`, a number property of the block that scales them; so does `hold`, whose `angle` is then per unit of that number (a helm wheel turned 9 degrees per step of its `steer` state). An op's `when` names a trigger it runs under, and
`"when": "!lit"` runs it only while that trigger is off, so an idle motion can stop while a clip plays. `bone_when` hides a bone listed in `bones` unless its condition
holds: a boolean property's name, or a number property compared, `"level>=3"`, `"level<=2"`,
`"level=4"`. A boolean can also be written `"powered=true"`, `"powered=false"` or `"!powered"`.
Without `item_bones`, a block item's icon shows what the block's default state shows.

`texture_when` swaps the skin by state and keeps the model:

```json
"model": "logic_gate", "texture": "logic_gate",
"texture_when": { "logic_gate_on": "powered" }
```

The first entry whose condition holds wins, in JSON order. A skin name works like `texture`: a
`.kodel` of that name lends its png (only the png is read, so a re-export of the same model with
another texture is enough), otherwise `textures/<name>.png` in the pack. A skin that exists in
neither place logs one warning and the block keeps its normal texture.
Static blocks are instanced on the Kender Vulkan path, in the world and on moving kontraptions.
Each variant is its own GPU mesh: the model, the bones it shows after `bones` and `bone_when`,
and the skin `texture_when` picks. Two blocks that cut different bones out of one file, a lit and
an unlit lamp, or engine levels 2 and 5 all stay instanced. Animated blocks are skinned on the
GPU with one whole mesh per model and one bone set per distinct pose: a bone the binding hides
gets an empty matrix, so `bones` and `bone_when` stay on the GPU, and so do triggers and state
numbers on a moving kontraption. An animated block with `texture_when`, and any `cutout_cull`
block, goes through custom geometry. On OpenGL every block goes through custom geometry with the
same placement. `KodelKlocPozaTest` pins the pose stacking.

**Live values.** A `"by"` number comes from the blockstate, which reaches the client once per
server tick, after the network, in whole steps. A part that follows another body then trails it
and moves in stairs. `KodelLiveValues.register(name, source)` hands the renderer a number for that
name instead, read every frame on the client for blocks on a moving kontraption:

```java
KodelLiveValues.register("compression", (kontraId, local, state) ->
    state.getBlock() instanceof MySpring ? measureFromRenderPoses(kontraId, local) : Float.NaN);
```

`NaN` keeps the blockstate number. The source runs on the render thread for every posed block
using that name, so it has to be cheap. A source that throws logs one error and its parts fall
back to the blockstate. Mechanics Dream's suspensions measure their joint from the interpolated
poses of both bodies this way.

The block's collision and outline shape can come from the model: bones named `hitbox`
(or listed in the json) become the shape, so an overhanging roof gets a matching hitbox.
`KodelPhysicsShapes` gives Khysics the same boxes, and `KodelTriggerBox` lets code flip a
named trigger on a placed block or on a block riding a kontraption.

Both pack layouts are read, flat `blocks/` and the older `koperlib/blocks/`.

## Converting

Bedrock geometry and animations go in through `KodelConverters`:

```java
KodelModel model = KodelConverters.geometry(geoJson);
List<KodelAnimation> clips = KodelConverters.animations(animationJson);
byte[] container = KodelPackager.pack(model, clips, pngBytes, "kopertrex");
```

Vanilla Java models go in through `KodelJavaModels.fromModelPart`, which names each bone
after its own key in the parent's child map, so animation tracks have something to bind
to.

`aq/kodel/python/kodel_cli.py` does the same from the command line and also exports OBJ
and glTF.

## Kender

Kender keeps geometry in its own Vulkan buffer and skins on the GPU. `KodelModelRender.bakeSkinned` bakes the bind pose once, cube
local, with a bone index on every vertex, and `boneMatricesForKender` converts the
sampler's pixel space matrices into the block space the batch uploads. Per frame only
the matrices move; the mesh stays in VRAM.

`KenderEntityBatch.submit` returns false when it cannot draw, which is the normal case
on OpenGL, and the caller falls through to `submitCustomGeometry` with the same content.
Nothing in a pack changes either way.

`KodelSkinnedTest` skins the mesh on the CPU the way the shader would and compares it
against the direct bake over every clip, because two paths that disagree give a
model that is fine on one machine and possessed on another.

## Native

`kodel_load_model`, `kodel_load_animations`, `kodel_sample` and `kodel_free` live in
`engine/kodel`. Java keeps a complete second implementation in `KodelSampler` and uses it
whenever the native is not loadable, so a missing `.so` costs speed and nothing else.

Two implementations of the same maths will drift if nobody checks, so
`KodelNativeParityTest` samples both over every easing mode, nested channels and the real
`kopertrex.kodel` and compares matrices. Native parity tests guard against sampling drift, rather than loosening its tolerance.

## Settings

`config/koperlib/kodel.json`: `playerModel` and `playerModelAnim` (both empty by default).
A first start copies them from the old `kgecko.json` if that file exists. Render settings
live in Kender's `kender.json`, see [KENDER.md](KENDER.md).

## Checking a model

* `KodelGeoImportTest` is the conformance suite. Every number in it was derived from the
  spec by hand and it has no `Assumptions` in it, so it fails on a machine with no
  native rather than quietly passing.
* `KodelPythonGoldenTest` pins the Java importer against bytes the Python library
  produced from the geo checked in beside them.
* `KodelNativeParityTest` compares Java against Rust. It skips without a native.
* `KodelHitboxerTest` and `KodelBookTest` are plain maths and caching, no Minecraft.
* `KodelBoneAnchorsTest` covers anchor publishing and expiry; `KodelZbrojaTest` the armour
  json, texture paths included.

## Bedrock actors and particles

Bedrock resource packs render through Kodel: `engine/kodel/src/aktor/` runs client entities, animations, animation controllers and render controllers with compiled MoLang, and `engine/kodel/src/czastki.rs` simulates Bedrock particle effects. The Java side is `kodel/bedrock/`. [BEDROCK.md](BEDROCK.md) has the details. `KodelEntityRender.submitPosed` draws any externally computed pose through the same Kender and custom-geometry lanes as `submit`.

A cube with no size along one axis (a flat plane) draws only its two flat faces. It is given a small thickness so they do not fight, and its sides along the flat axis, which have no area in Blockbench, are skipped rather than drawn as slivers.

Kodel's importer keeps Bedrock's X axis as is; `KodelBook` mirrors it once into render space when a model loads, and so does the Bedrock actor path. A model with asymmetric geometry or texture imported through `KodelConverters` alone shows mirrored. Nothing has been changed here, because existing `.kodel` content depends on it.

## Limits

**The container has no material or render type.** A model carries one texture and the
caller picks the render type. `KodelKlocRender.renderType` is there to be overridden for
translucency or a glow.

**Two implementations will not agree byte for byte.** Python does its trig in float64 and
Java in float32, so a quaternion built from a 15 degree rotation lands about one ulp
apart. Compare conversions with a tolerance. Byte equality only holds for read then write
round trips, where nothing is recomputed.

**A parent bone must be written before its children.** The importers sort bones automatically, but
anything hand writing a `model.bin` has to respect it, and both samplers reject a forward
parent at load rather than sampling garbage.

**MoLang keyframes are dropped on import.** They need game state and the container stores
numbers, so a geo clip with `"math.sin(query.anim_time * 90) * 5"` in a keyframe loses that
motion when Kodel converts it. **Workaround:** bake the motion into keyframes in Blockbench,
or pick between clips with `animation_conditions` or `entity:play_animation`.

**`entity:play_animation(name)` holds for its hold time, then releases.** There is no way to
set the hold length from Lua yet.

**One model per entity.** No layered models on a mob the way armour layers on a player.
**Workaround:** build the variants into one model and switch clips.

**`poly_mesh` triangles go out as quads with a doubled corner.** The vertex consumer
upstream is quad based and cannot be handed a triangle, so each one is emitted with its
last corner repeated. It rasterises identically and costs a third more vertices on mesh
geometry only; cubes are unaffected.

**Blockbench integration needs separate runtime verification.** Binary round-trip tests cover the codec, not every Blockbench import/export interaction. See the tool README in Kopermod's `kodel/blockbench/`.

*Claude AI used for documentation.*

## Animated models on moving bodies

An animated model on a body is baked on the CPU. The baked mesh is kept per bone pose, so a part whose animation is idle (a burner that is out, an engine standing still) reuses its mesh instead of baking again every frame. A running animation produces a new pose each frame; the cache starts over past 2048 meshes and on reload.

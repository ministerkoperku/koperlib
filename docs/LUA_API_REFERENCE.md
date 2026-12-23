# Lua API reference

Generated from the tier table in `engine/koperlib-scripting/src/api.rs`. Do not edit by hand. [LUA_API.md](LUA_API.md) explains what each function does; this page is the complete list with its stability tier.

This is apiver **1.0.0**, pack format **K1**.

## Experimental features

A pack lists the feature key under `experimental` in `pack.kopermeta`. Without it the call raises an error naming the key.

| Feature key | Functions |
|---|---|
| `addons` | `koper.addons.call` |
| `ai` | `Entity:get_target`, `Entity:set_target`, `Entity:move_to`, `Entity:attack` |
| `calls.java` | `koper.calls.java`, `koper.java.call` |
| `fill_blocks` | `koper.world.fill_blocks` |
| `grab` | `koper.grab.start`, `koper.grab.held`, `koper.grab.let_go`, `koper.grab.throw`, `koper.grab.pocket`, `koper.grab.reach`, `koper.grab.strength`, `koper.grab.grip` |
| `hud` | `koper.gui.hud` |
| `items.animation` | `koper.items.animation` |
| `kfx` | `koper.kfx.spawn`, `koper.kfx.spawn_json`, `koper.kfx.spawn_program`, `koper.kfx.cast`, `koper.kfx.cast_json`, `koper.kfx.cast_program`, `koper.kfx.graph`, `koper.kfx.declare` |
| `kodel` | `Entity:play_animation`, `Entity:get_bone_transforms` |
| `kontra` | `koper.kontra.apply_force`, `koper.kontra.apply_impulse`, `koper.kontra.self_right`, `koper.kontra.destroy`, `koper.kontra.restore` |
| `physics` | `koper.physics.launch`, `koper.physics.spawn_projectile` |
| `timers` | `koper.later`, `koper.every` |
| `world_events` | `koper.world.fire_event`, `koper.world.get_events` |

## Legacy names

These work in this pack format with one warning per pack and are removed in the next one. `koperlib migrate` rewrites them.

| Legacy | Use instead |
|---|---|
| `Entity:get_look_direction` | `Entity:get_look_dir` |
| `Entity:give_item` | `Entity:give` |
| `koper.entity.get_pos` | `Entity:get_pos` |
| `koper.entity.get_health` | `Entity:get_health` |
| `koper.entity.get_max_health` | `Entity:get_max_health` |
| `koper.entity.get_id` | `Entity:get_id` |
| `koper.entity.get_name` | `Entity:get_name` |
| `koper.entity.get_look_dir` | `Entity:get_look_dir` |
| `koper.entity.apply_effect` | `Entity:add_effect` |
| `koper.entity.teleport` | `Entity:teleport` |

## Removed names

Calling one of these raises an error.

* `koper.physics.spawn_ragdoll`
* `koper.physics.set_gravity_zone`
* `koper.ui.screen`
* `koper.mixin.inject`
* `koper.mixin.override`
* `koper.register_attribute`

## Every function

### koper

| Function | Tier | Since |
|---|---|---|
| `koper.log(level, message)` | stable | 1.0.0 |
| `koper.print(message)` | stable | 1.0.0 |
| `koper.later(ticks, fn) -> handle` | experimental `timers` | 1.0.0 |
| `koper.every(ticks, fn) -> handle` | experimental `timers` | 1.0.0 |
| `koper.register_attribute` | removed | 1.0.0 |
| `koper.call(id [, data]) -> value` | stable | 1.0.0 |
| `koper.action(data) -> value` | stable | 1.0.0 |

### koper.math

| Function | Tier | Since |
|---|---|---|
| `koper.math.vec3(x, y, z) -> {x, y, z}` | stable | 1.0.0 |
| `koper.math.distance(ax, ay, az, bx, by, bz) -> number` | stable | 1.0.0 |
| `koper.math.normalize(x, y, z) -> {x, y, z}` | stable | 1.0.0 |
| `koper.math.lerp(a, b, t) -> number` | stable | 1.0.0 |
| `koper.math.raycast(opts) -> {hit, ...}` | stable | 1.0.0 |

### koper.events

| Function | Tier | Since |
|---|---|---|
| `koper.events.on(name, fn(data) [, {priority}])` | stable | 1.0.0 |
| `koper.events.fire(name, data) -> cancelled` | stable | 1.0.0 |
| `koper.events.fire_json(name, json) -> cancelled` | stable | 1.0.0 |

### koper.world

| Function | Tier | Since |
|---|---|---|
| `koper.world.log(message)` | stable | 1.0.0 |
| `koper.world.get_block(x, y, z) -> {id, air, solid, hardness, light, x, y, z}` | stable | 1.0.0 |
| `koper.world.get_block_state(x, y, z) -> table` | stable | 1.0.0 |
| `koper.world.is_air(x, y, z) -> boolean` | stable | 1.0.0 |
| `koper.world.set_block(x, y, z, blockId)` | stable | 1.0.0 |
| `koper.world.get_time() -> number` | stable | 1.0.0 |
| `koper.world.set_time(ticks)` | stable | 1.0.0 |
| `koper.world.is_day() -> boolean` | stable | 1.0.0 |
| `koper.world.get_entities_in_radius(x, y, z, radius) -> {entity...}` | stable | 1.0.0 |
| `koper.world.play_sound(x, y, z, soundId, volume, pitch)` | stable | 1.0.0 |
| `koper.world.play_sound_at(x, y, z, soundId, volume, pitch)` | stable | 1.0.0 |
| `koper.world.spawn_particle(particleId, x, y, z [, count])` | stable | 1.0.0 |
| `koper.world.spawn_particles(particleId, x, y, z [, count])` | stable | 1.0.0 |
| `koper.world.summon(entityId, x, y, z)` | stable | 1.0.0 |
| `koper.world.explosion(x, y, z, power [, fire])` | stable | 1.0.0 |
| `koper.world.set_weather(name)` | stable | 1.0.0 |
| `koper.world.spawn_xp(x, y, z, amount)` | stable | 1.0.0 |
| `koper.world.drop_item(x, y, z, itemId [, count])` | stable | 1.0.0 |
| `koper.world.fill_blocks(x1, y1, z1, x2, y2, z2, blockId)` | experimental `fill_blocks` | 1.0.0 |
| `koper.world.fire_event(name, data)` | experimental `world_events` | 1.0.0 |
| `koper.world.get_events() -> {contains, get}` | experimental `world_events` | 1.0.0 |

### Entity

| Function | Tier | Since |
|---|---|---|
| `Entity:get_id() -> string` | stable | 1.0.0 |
| `Entity:get_entity_id() -> integer` | stable | 1.0.0 |
| `Entity:get_uuid() -> string` | stable | 1.0.0 |
| `Entity:get_name() -> string` | stable | 1.0.0 |
| `Entity:set_name(name)` | stable | 1.0.0 |
| `Entity:get_health() -> number` | stable | 1.0.0 |
| `Entity:get_max_health() -> number` | stable | 1.0.0 |
| `Entity:set_health(value)` | stable | 1.0.0 |
| `Entity:heal(amount)` | stable | 1.0.0 |
| `Entity:damage(amount [, source])` | stable | 1.0.0 |
| `Entity:kill()` | stable | 1.0.0 |
| `Entity:get_pos() -> {x, y, z}` | stable | 1.0.0 |
| `Entity:teleport(x, y, z [, dimension])` | stable | 1.0.0 |
| `Entity:get_look_dir() -> {x, y, z}` | stable | 1.0.0 |
| `Entity:get_look_direction() -> {x, y, z}` | legacy | 1.0.0 |
| `Entity:add_effect(effectId, ticks, amplifier)` | stable | 1.0.0 |
| `Entity:remove_effect(effectId)` | stable | 1.0.0 |
| `Entity:has_effect(effectId) -> boolean` | stable | 1.0.0 |
| `Entity:has_tag(tag) -> boolean` | stable | 1.0.0 |
| `Entity:add_tag(tag)` | stable | 1.0.0 |
| `Entity:remove_tag(tag)` | stable | 1.0.0 |
| `Entity:send_message(text)` | stable | 1.0.0 |
| `Entity:say(text [, opts])` | stable | 1.0.0 |
| `Entity:show_title(title [, subtitle])` | stable | 1.0.0 |
| `Entity:give(itemId [, count])` | stable | 1.0.0 |
| `Entity:give_item(itemId [, count])` | legacy | 1.0.0 |
| `Entity:get_inventory() -> {stack...}` | stable | 1.0.0 |
| `Entity:get_main_hand() -> stack` | stable | 1.0.0 |
| `Entity:get_off_hand() -> stack` | stable | 1.0.0 |
| `Entity:is_sneaking() -> boolean` | stable | 1.0.0 |
| `Entity:is_sprinting() -> boolean` | stable | 1.0.0 |
| `Entity:is_on_ground() -> boolean` | stable | 1.0.0 |
| `Entity:is_in_water() -> boolean` | stable | 1.0.0 |
| `Entity:is_player() -> boolean` | stable | 1.0.0 |
| `Entity:kick(reason)` | stable | 1.0.0 |
| `Entity:set_gamemode(mode)` | stable | 1.0.0 |
| `Entity:ignite(ticks)` | stable | 1.0.0 |
| `Entity:freeze(ticks)` | stable | 1.0.0 |
| `Entity:get_data(key) -> value` | stable | 1.0.0 |
| `Entity:set_data(key, value)` | stable | 1.0.0 |
| `Entity:remove_data(key)` | stable | 1.0.0 |
| `Entity:get_memory(uuid) -> value` | stable | 1.0.0 |
| `Entity:remember(uuid, value)` | stable | 1.0.0 |
| `Entity:get_target() -> entity\|nil` | experimental `ai` | 1.0.0 |
| `Entity:set_target(entity)` | experimental `ai` | 1.0.0 |
| `Entity:move_to(x, y, z [, speed])` | experimental `ai` | 1.0.0 |
| `Entity:attack(entity)` | experimental `ai` | 1.0.0 |
| `Entity:play_animation(name)` | experimental `kodel` | 1.0.0 |
| `Entity:get_bone_transforms() -> table` | experimental `kodel` | 1.0.0 |

### koper.Entity

| Function | Tier | Since |
|---|---|---|
| `koper.Entity.new(entityId) -> entity` | stable | 1.0.0 |

### koper.entity

| Function | Tier | Since |
|---|---|---|
| `koper.entity.get_pos(entity)` | legacy | 1.0.0 |
| `koper.entity.get_health(entity)` | legacy | 1.0.0 |
| `koper.entity.get_max_health(entity)` | legacy | 1.0.0 |
| `koper.entity.get_id(entity)` | legacy | 1.0.0 |
| `koper.entity.get_name(entity)` | legacy | 1.0.0 |
| `koper.entity.get_look_dir(entity)` | legacy | 1.0.0 |
| `koper.entity.apply_effect(entity, effectId, ticks, amplifier)` | legacy | 1.0.0 |
| `koper.entity.teleport(entity, x, y, z [, dimension])` | legacy | 1.0.0 |

### Item

| Function | Tier | Since |
|---|---|---|
| `Item:get_id() -> string` | stable | 1.0.0 |
| `Item:get_count() -> integer` | stable | 1.0.0 |
| `Item:get_durability() -> integer` | stable | 1.0.0 |
| `Item:set_durability(value)` | stable | 1.0.0 |
| `Item:get_holder() -> entity\|nil` | stable | 1.0.0 |
| `Item:get_data(key) -> value` | stable | 1.0.0 |
| `Item:set_data(key, value)` | stable | 1.0.0 |

### koper.physics

| Function | Tier | Since |
|---|---|---|
| `koper.physics.launch(entity, vx, vy, vz)` | experimental `physics` | 1.0.0 |
| `koper.physics.spawn_projectile({entity_type, x, y, z, vx, vy, vz})` | experimental `physics` | 1.0.0 |
| `koper.physics.spawn_ragdoll` | removed | 1.0.0 |
| `koper.physics.set_gravity_zone` | removed | 1.0.0 |

### koper.kontra

| Function | Tier | Since |
|---|---|---|
| `koper.kontra.apply_force(id, fx, fy, fz)` | experimental `kontra` | 1.0.0 |
| `koper.kontra.apply_impulse(id, ix, iy, iz)` | experimental `kontra` | 1.0.0 |
| `koper.kontra.self_right(id)` | experimental `kontra` | 1.0.0 |
| `koper.kontra.destroy(id)` | experimental `kontra` | 1.0.0 |
| `koper.kontra.restore(id)` | experimental `kontra` | 1.0.0 |

### koper.grab

| Function | Tier | Since |
|---|---|---|
| `koper.grab.start(player) -> nil \| reason` | experimental `grab` | 1.0.0 |
| `koper.grab.held(player) -> id \| nil` | experimental `grab` | 1.0.0 |
| `koper.grab.let_go(player)` | experimental `grab` | 1.0.0 |
| `koper.grab.throw(player)` | experimental `grab` | 1.0.0 |
| `koper.grab.pocket(player) -> nil \| reason` | experimental `grab` | 1.0.0 |
| `koper.grab.reach(player [, distance]) -> number \| nil` | experimental `grab` | 1.0.0 |
| `koper.grab.strength(player [, multiplier]) -> number \| nil` | experimental `grab` | 1.0.0 |
| `koper.grab.grip(player) -> {body, x, y, z} \| nil` | experimental `grab` | 1.0.0 |

### koper.particles

| Function | Tier | Since |
|---|---|---|
| `koper.particles.spawn(id, x, y, z [, count])` | stable | 1.0.0 |
| `koper.particles.burst(id, x, y, z, count, spread)` | stable | 1.0.0 |
| `koper.particles.line(id, x1, y1, z1, x2, y2, z2, steps)` | stable | 1.0.0 |

### koper.kfx

| Function | Tier | Since |
|---|---|---|
| `koper.kfx.spawn(effectId, sx, sy, sz, ex, ey, ez)` | experimental `kfx` | 1.0.0 |
| `koper.kfx.spawn_json(json, sx, sy, sz, ex, ey, ez)` | experimental `kfx` | 1.0.0 |
| `koper.kfx.spawn_program(spec, sx, sy, sz, ex, ey, ez)` | experimental `kfx` | 1.0.0 |
| `koper.kfx.cast(player, effectId [, range])` | experimental `kfx` | 1.0.0 |
| `koper.kfx.cast_json(player, json [, range])` | experimental `kfx` | 1.0.0 |
| `koper.kfx.cast_program(player, spec [, range])` | experimental `kfx` | 1.0.0 |
| `koper.kfx.graph(id) -> builder` | experimental `kfx` | 1.0.0 |
| `koper.kfx.declare(spec)` | experimental `kfx` | 1.0.0 |

### koper.network

| Function | Tier | Since |
|---|---|---|
| `koper.network.broadcast(message)` | stable | 1.0.0 |
| `koper.network.send_to_player(uuid, message)` | stable | 1.0.0 |
| `koper.network.send_title_all(title [, subtitle])` | stable | 1.0.0 |
| `koper.network.on_receive(channel, fn(data))` | stable | 1.0.0 |

### koper.ui

| Function | Tier | Since |
|---|---|---|
| `koper.ui.screen` | removed | 1.0.0 |

### koper.gui

| Function | Tier | Since |
|---|---|---|
| `koper.gui.open(player, pageId)` | stable | 1.0.0 |
| `koper.gui.close(player)` | stable | 1.0.0 |
| `koper.gui.set(widgetId, value)` | stable | 1.0.0 |
| `koper.gui.consume(slot [, count])` | stable | 1.0.0 |
| `koper.gui.clear_slot(slot)` | stable | 1.0.0 |
| `koper.gui.set_slot(slot, itemId [, count])` | stable | 1.0.0 |
| `koper.gui.clear_all()` | stable | 1.0.0 |
| `koper.gui.hud(player, pageId [, show])` | experimental `hud` | 1.0.0 |

### koper.commands

| Function | Tier | Since |
|---|---|---|
| `koper.commands.register(id, opts) -> live` | stable | 1.0.0 |
| `koper.commands.declared() -> {id...}` | stable | 1.0.0 |
| `koper.commands.run(command)` | stable | 1.0.0 |

### koper.mixin

| Function | Tier | Since |
|---|---|---|
| `koper.mixin.inject` | removed | 1.0.0 |
| `koper.mixin.override` | removed | 1.0.0 |

### koper.data

| Function | Tier | Since |
|---|---|---|
| `koper.data.set(key, value)` | stable | 1.0.0 |
| `koper.data.get(key [, default]) -> value` | stable | 1.0.0 |
| `koper.data.remove(key)` | stable | 1.0.0 |
| `koper.data.has(key) -> boolean` | stable | 1.0.0 |
| `koper.data.all() -> table` | stable | 1.0.0 |

### koper.addons

| Function | Tier | Since |
|---|---|---|
| `koper.addons.call(module, function, args) -> value` | experimental `addons` | 1.0.0 |

### koper.pstate

| Function | Tier | Since |
|---|---|---|
| `koper.pstate.get(player, ns, key [, default]) -> value` | stable | 1.0.0 |
| `koper.pstate.set(player, ns, key, value)` | stable | 1.0.0 |
| `koper.pstate.add(player, ns, key [, amount]) -> number` | stable | 1.0.0 |
| `koper.pstate.has(player, ns, key) -> boolean` | stable | 1.0.0 |
| `koper.pstate.remove(player, ns, key)` | stable | 1.0.0 |
| `koper.pstate.all(player [, ns]) -> table` | stable | 1.0.0 |

### koper.bstate

| Function | Tier | Since |
|---|---|---|
| `koper.bstate.get(pos, ns, key [, default]) -> value` | stable | 1.0.0 |
| `koper.bstate.set(pos, ns, key, value)` | stable | 1.0.0 |
| `koper.bstate.add(pos, ns, key [, amount]) -> number` | stable | 1.0.0 |
| `koper.bstate.has(pos, ns, key) -> boolean` | stable | 1.0.0 |
| `koper.bstate.remove(pos, ns, key)` | stable | 1.0.0 |
| `koper.bstate.all(pos, ns) -> table` | stable | 1.0.0 |

### koper.blocks

| Function | Tier | Since |
|---|---|---|
| `koper.blocks.set_state(property, value [, ctx])` | stable | 1.0.0 |
| `koper.blocks.toggle(property [, ctx])` | stable | 1.0.0 |
| `koper.blocks.connected([ctx]) -> {pos...}` | stable | 1.0.0 |
| `koper.blocks.connected_count([ctx]) -> integer` | stable | 1.0.0 |

### koper.items

| Function | Tier | Since |
|---|---|---|
| `koper.items.state(state [, ctx])` | stable | 1.0.0 |
| `koper.items.animation(name [, ctx])` | experimental `items.animation` | 1.0.0 |

### koper.calls

| Function | Tier | Since |
|---|---|---|
| `koper.calls.run(id, data, ctx) -> value` | stable | 1.0.0 |
| `koper.calls.action(data, ctx) -> value` | stable | 1.0.0 |
| `koper.calls.java(id, ctx) -> value` | experimental `calls.java` | 1.0.0 |

### koper.java

| Function | Tier | Since |
|---|---|---|
| `koper.java.call(id) -> value` | experimental `calls.java` | 1.0.0 |

### koper.quest

| Function | Tier | Since |
|---|---|---|
| `koper.quest.start(player, id) -> boolean` | stable | 1.0.0 |
| `koper.quest.complete(player, id)` | stable | 1.0.0 |
| `koper.quest.reset(player, id)` | stable | 1.0.0 |
| `koper.quest.status(player, id) -> "none"\|"active"\|"done"` | stable | 1.0.0 |
| `koper.quest.done(player, id) -> boolean` | stable | 1.0.0 |
| `koper.quest.active(player, id) -> boolean` | stable | 1.0.0 |
| `koper.quest.bump(player, id, goalId, by)` | stable | 1.0.0 |
| `koper.quest.progress(player, id, goalId) -> number` | stable | 1.0.0 |
| `koper.quest.list() -> {id...}` | stable | 1.0.0 |

*Claude AI used for documentation.*

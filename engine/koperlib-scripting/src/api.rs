//! Lua API tiers: the single table that says what is stable, experimental, legacy or removed,
//! plus the per pack policy that gates it. Docs, the stable snapshot test and the runtime gate
//! all read `LUA_API`, so a binding that is not listed here is a test failure, not a surprise.

use mlua::prelude::*;
use std::collections::HashSet;

use crate::{methods_table, ENTITY_METHODS, ITEM_METHODS};

/// Semver of the Lua and Java scripting API. A stable break bumps the major.
pub const API_VERSION: &str = "1.0.0";
/// Pack format generation this KoperLib reads natively. K1 = KoperLib 0.x.
pub const K_FORMAT: &str = "K1";

#[derive(Clone, Copy, PartialEq, Eq, Debug)]
pub enum Tier {
    Stable,
    /// opt-in feature key a pack lists under "experimental"
    Experimental(&'static str),
    /// still works in this K with a warning; the replacement goes here
    Legacy(&'static str),
    /// always raises; kept so the error can say why and where to go
    Removed,
}

#[derive(Clone, Copy, Debug)]
pub struct ApiEntry {
    /// `koper.a.b` for namespace functions, `Entity:x` and `Item:x` for object methods
    pub name: &'static str,
    pub sig: &'static str,
    pub tier: Tier,
    pub since: &'static str,
    /// installed by Fullpack's Java bridges rather than this crate
    pub java: bool,
}

const V1: &str = "1.0.0";

const fn st(name: &'static str, sig: &'static str) -> ApiEntry {
    ApiEntry { name, sig, tier: Tier::Stable, since: V1, java: false }
}
const fn ex(name: &'static str, sig: &'static str, feature: &'static str) -> ApiEntry {
    ApiEntry { name, sig, tier: Tier::Experimental(feature), since: V1, java: false }
}
const fn lg(name: &'static str, sig: &'static str, instead: &'static str) -> ApiEntry {
    ApiEntry { name, sig, tier: Tier::Legacy(instead), since: V1, java: false }
}
const fn rm(name: &'static str) -> ApiEntry {
    ApiEntry { name, sig: "", tier: Tier::Removed, since: V1, java: false }
}
const fn jv(e: ApiEntry) -> ApiEntry {
    ApiEntry { java: true, ..e }
}

pub static LUA_API: &[ApiEntry] = &[
    st("koper.log", "(level, message)"),
    st("koper.print", "(message)"),
    // ── math ──
    st("koper.math.vec3", "(x, y, z) -> {x, y, z}"),
    st("koper.math.distance", "(ax, ay, az, bx, by, bz) -> number"),
    st("koper.math.normalize", "(x, y, z) -> {x, y, z}"),
    st("koper.math.lerp", "(a, b, t) -> number"),
    jv(st("koper.math.raycast", "(opts) -> {hit, ...}")),
    // ── events ──
    st("koper.events.on", "(name, fn(data) [, {priority}])"),
    st("koper.events.fire", "(name, data) -> cancelled"),
    st("koper.events.fire_json", "(name, json) -> cancelled"),
    // ── timers ──
    ex("koper.later", "(ticks, fn) -> handle", "timers"),
    ex("koper.every", "(ticks, fn) -> handle", "timers"),
    // ── world ──
    st("koper.world.log", "(message)"),
    jv(st("koper.world.get_block", "(x, y, z) -> {id, air, solid, hardness, light, x, y, z}")),
    jv(st("koper.world.get_block_state", "(x, y, z) -> table")),
    jv(st("koper.world.is_air", "(x, y, z) -> boolean")),
    st("koper.world.set_block", "(x, y, z, blockId)"),
    st("koper.world.get_time", "() -> number"),
    st("koper.world.set_time", "(ticks)"),
    st("koper.world.is_day", "() -> boolean"),
    st("koper.world.get_entities_in_radius", "(x, y, z, radius) -> {entity...}"),
    st("koper.world.play_sound", "(x, y, z, soundId, volume, pitch)"),
    st("koper.world.play_sound_at", "(x, y, z, soundId, volume, pitch)"),
    st("koper.world.spawn_particle", "(particleId, x, y, z [, count])"),
    st("koper.world.spawn_particles", "(particleId, x, y, z [, count])"),
    st("koper.world.summon", "(entityId, x, y, z)"),
    st("koper.world.explosion", "(x, y, z, power [, fire])"),
    st("koper.world.set_weather", "(name)"),
    st("koper.world.spawn_xp", "(x, y, z, amount)"),
    st("koper.world.drop_item", "(x, y, z, itemId [, count])"),
    ex("koper.world.fill_blocks", "(x1, y1, z1, x2, y2, z2, blockId)", "fill_blocks"),
    ex("koper.world.fire_event", "(name, data)", "world_events"),
    ex("koper.world.get_events", "() -> {contains, get}", "world_events"),
    // ── entity object ──
    st("Entity:get_id", "() -> string"),
    st("Entity:get_entity_id", "() -> integer"),
    st("Entity:get_uuid", "() -> string"),
    st("Entity:get_name", "() -> string"),
    st("Entity:set_name", "(name)"),
    st("Entity:get_health", "() -> number"),
    st("Entity:get_max_health", "() -> number"),
    st("Entity:set_health", "(value)"),
    st("Entity:heal", "(amount)"),
    st("Entity:damage", "(amount [, source])"),
    st("Entity:kill", "()"),
    st("Entity:get_pos", "() -> {x, y, z}"),
    st("Entity:teleport", "(x, y, z [, dimension])"),
    st("Entity:get_look_dir", "() -> {x, y, z}"),
    lg("Entity:get_look_direction", "() -> {x, y, z}", "Entity:get_look_dir"),
    st("Entity:add_effect", "(effectId, ticks, amplifier)"),
    st("Entity:remove_effect", "(effectId)"),
    st("Entity:has_effect", "(effectId) -> boolean"),
    st("Entity:has_tag", "(tag) -> boolean"),
    st("Entity:add_tag", "(tag)"),
    st("Entity:remove_tag", "(tag)"),
    st("Entity:send_message", "(text)"),
    st("Entity:say", "(text [, opts])"),
    st("Entity:show_title", "(title [, subtitle])"),
    st("Entity:give", "(itemId [, count])"),
    lg("Entity:give_item", "(itemId [, count])", "Entity:give"),
    st("Entity:get_inventory", "() -> {stack...}"),
    st("Entity:get_main_hand", "() -> stack"),
    st("Entity:get_off_hand", "() -> stack"),
    st("Entity:is_sneaking", "() -> boolean"),
    st("Entity:is_sprinting", "() -> boolean"),
    st("Entity:is_on_ground", "() -> boolean"),
    st("Entity:is_in_water", "() -> boolean"),
    st("Entity:is_player", "() -> boolean"),
    st("Entity:kick", "(reason)"),
    st("Entity:set_gamemode", "(mode)"),
    st("Entity:ignite", "(ticks)"),
    st("Entity:freeze", "(ticks)"),
    st("Entity:get_data", "(key) -> value"),
    st("Entity:set_data", "(key, value)"),
    st("Entity:remove_data", "(key)"),
    st("Entity:get_memory", "(uuid) -> value"),
    st("Entity:remember", "(uuid, value)"),
    ex("Entity:get_target", "() -> entity|nil", "ai"),
    ex("Entity:set_target", "(entity)", "ai"),
    ex("Entity:move_to", "(x, y, z [, speed])", "ai"),
    ex("Entity:attack", "(entity)", "ai"),
    ex("Entity:play_animation", "(name)", "kodel"),
    ex("Entity:get_bone_transforms", "() -> table", "kodel"),
    st("koper.Entity.new", "(entityId) -> entity"),
    // ── koper.entity, duplicates of the object methods ──
    lg("koper.entity.get_pos", "(entity)", "Entity:get_pos"),
    lg("koper.entity.get_health", "(entity)", "Entity:get_health"),
    lg("koper.entity.get_max_health", "(entity)", "Entity:get_max_health"),
    lg("koper.entity.get_id", "(entity)", "Entity:get_id"),
    lg("koper.entity.get_name", "(entity)", "Entity:get_name"),
    lg("koper.entity.get_look_dir", "(entity)", "Entity:get_look_dir"),
    lg("koper.entity.apply_effect", "(entity, effectId, ticks, amplifier)", "Entity:add_effect"),
    lg("koper.entity.teleport", "(entity, x, y, z [, dimension])", "Entity:teleport"),
    // ── item stack ──
    st("Item:get_id", "() -> string"),
    st("Item:get_count", "() -> integer"),
    st("Item:get_durability", "() -> integer"),
    st("Item:set_durability", "(value)"),
    st("Item:get_holder", "() -> entity|nil"),
    st("Item:get_data", "(key) -> value"),
    st("Item:set_data", "(key, value)"),
    // ── physics ──
    ex("koper.physics.launch", "(entity, vx, vy, vz)", "physics"),
    ex("koper.physics.spawn_projectile", "({entity_type, x, y, z, vx, vy, vz})", "physics"),
    rm("koper.physics.spawn_ragdoll"),
    rm("koper.physics.set_gravity_zone"),
    ex("koper.kontra.apply_force", "(id, fx, fy, fz)", "kontra"),
    ex("koper.kontra.apply_impulse", "(id, ix, iy, iz)", "kontra"),
    ex("koper.kontra.self_right", "(id)", "kontra"),
    ex("koper.kontra.destroy", "(id)", "kontra"),
    ex("koper.kontra.restore", "(id)", "kontra"),
    jv(ex("koper.grab.start", "(player) -> nil | reason", "grab")),
    jv(ex("koper.grab.held", "(player) -> id | nil", "grab")),
    jv(ex("koper.grab.let_go", "(player)", "grab")),
    jv(ex("koper.grab.throw", "(player)", "grab")),
    jv(ex("koper.grab.pocket", "(player) -> nil | reason", "grab")),
    jv(ex("koper.grab.reach", "(player [, distance]) -> number | nil", "grab")),
    jv(ex("koper.grab.strength", "(player [, multiplier]) -> number | nil", "grab")),
    jv(ex("koper.grab.grip", "(player) -> {body, x, y, z} | nil", "grab")),
    // ── particles / kfx ──
    st("koper.particles.spawn", "(id, x, y, z [, count])"),
    st("koper.particles.burst", "(id, x, y, z, count, spread)"),
    st("koper.particles.line", "(id, x1, y1, z1, x2, y2, z2, steps)"),
    ex("koper.kfx.spawn", "(effectId, sx, sy, sz, ex, ey, ez)", "kfx"),
    ex("koper.kfx.spawn_json", "(json, sx, sy, sz, ex, ey, ez)", "kfx"),
    ex("koper.kfx.spawn_program", "(spec, sx, sy, sz, ex, ey, ez)", "kfx"),
    ex("koper.kfx.cast", "(player, effectId [, range])", "kfx"),
    ex("koper.kfx.cast_json", "(player, json [, range])", "kfx"),
    ex("koper.kfx.cast_program", "(player, spec [, range])", "kfx"),
    ex("koper.kfx.graph", "(id) -> builder", "kfx"),
    jv(ex("koper.kfx.declare", "(spec)", "kfx")),
    // ── network / ui / gui / commands ──
    st("koper.network.broadcast", "(message)"),
    st("koper.network.send_to_player", "(uuid, message)"),
    st("koper.network.send_title_all", "(title [, subtitle])"),
    st("koper.network.on_receive", "(channel, fn(data))"),
    rm("koper.ui.screen"),
    st("koper.gui.open", "(player, pageId)"),
    st("koper.gui.close", "(player)"),
    st("koper.gui.set", "(widgetId, value)"),
    st("koper.gui.consume", "(slot [, count])"),
    st("koper.gui.clear_slot", "(slot)"),
    st("koper.gui.set_slot", "(slot, itemId [, count])"),
    st("koper.gui.clear_all", "()"),
    ex("koper.gui.hud", "(player, pageId [, show])", "hud"),
    jv(st("koper.commands.register", "(id, opts) -> live")),
    jv(st("koper.commands.declared", "() -> {id...}")),
    st("koper.commands.run", "(command)"),
    rm("koper.mixin.inject"),
    rm("koper.mixin.override"),
    rm("koper.register_attribute"),
    // ── data and addons ──
    st("koper.data.set", "(key, value)"),
    st("koper.data.get", "(key [, default]) -> value"),
    st("koper.data.remove", "(key)"),
    jv(st("koper.data.has", "(key) -> boolean")),
    jv(st("koper.data.all", "() -> table")),
    ex("koper.addons.call", "(module, function, args) -> value", "addons"),
    // ── Java bridges ──
    jv(st("koper.pstate.get", "(player, ns, key [, default]) -> value")),
    jv(st("koper.pstate.set", "(player, ns, key, value)")),
    jv(st("koper.pstate.add", "(player, ns, key [, amount]) -> number")),
    jv(st("koper.pstate.has", "(player, ns, key) -> boolean")),
    jv(st("koper.pstate.remove", "(player, ns, key)")),
    jv(st("koper.pstate.all", "(player [, ns]) -> table")),
    jv(st("koper.bstate.get", "(pos, ns, key [, default]) -> value")),
    jv(st("koper.bstate.set", "(pos, ns, key, value)")),
    jv(st("koper.bstate.add", "(pos, ns, key [, amount]) -> number")),
    jv(st("koper.bstate.has", "(pos, ns, key) -> boolean")),
    jv(st("koper.bstate.remove", "(pos, ns, key)")),
    jv(st("koper.bstate.all", "(pos, ns) -> table")),
    jv(st("koper.blocks.set_state", "(property, value [, ctx])")),
    jv(st("koper.blocks.toggle", "(property [, ctx])")),
    jv(st("koper.blocks.connected", "([ctx]) -> {pos...}")),
    jv(st("koper.blocks.connected_count", "([ctx]) -> integer")),
    jv(st("koper.items.state", "(state [, ctx])")),
    jv(ex("koper.items.animation", "(name [, ctx])", "items.animation")),
    jv(st("koper.calls.run", "(id, data, ctx) -> value")),
    jv(st("koper.calls.action", "(data, ctx) -> value")),
    jv(ex("koper.calls.java", "(id, ctx) -> value", "calls.java")),
    jv(st("koper.call", "(id [, data]) -> value")),
    jv(st("koper.action", "(data) -> value")),
    jv(ex("koper.java.call", "(id) -> value", "calls.java")),
    jv(st("koper.quest.start", "(player, id) -> boolean")),
    jv(st("koper.quest.complete", "(player, id)")),
    jv(st("koper.quest.reset", "(player, id)")),
    jv(st("koper.quest.status", "(player, id) -> \"none\"|\"active\"|\"done\"")),
    jv(st("koper.quest.done", "(player, id) -> boolean")),
    jv(st("koper.quest.active", "(player, id) -> boolean")),
    jv(st("koper.quest.bump", "(player, id, goalId, by)")),
    jv(st("koper.quest.progress", "(player, id, goalId) -> number")),
    jv(st("koper.quest.list", "() -> {id...}")),
];

/// `koper.<name>` tables that exist for the bridges, not for packs. Never tiered, never documented.
pub const INTERNAL_NAMESPACES: &[&str] = &["mob"];

pub fn entry(name: &str) -> Option<&'static ApiEntry> {
    LUA_API.iter().find(|e| e.name == name)
}

/// The text the stable snapshot test compares against `development/api/lua-stable.txt`.
pub fn stable_snapshot() -> String {
    let mut lines: Vec<String> = LUA_API
        .iter()
        .filter(|e| e.tier == Tier::Stable)
        .map(|e| format!("{} {} since {}", e.name, e.sig, e.since))
        .collect();
    lines.sort();
    let mut out = format!("# KoperLib Lua stable API, apiver {API_VERSION}\n");
    for l in lines {
        out.push_str(&l);
        out.push('\n');
    }
    out
}

/// Where an entry is listed in the generated reference: `koper.world`, `Entity`, `Item`.
fn doc_group(name: &str) -> &str {
    match name.rfind(|c| c == '.' || c == ':') {
        Some(i) if name[..i].contains('.') || !name.starts_with("koper") => &name[..i],
        _ => "koper",
    }
}

fn doc_call(e: &ApiEntry) -> String {
    // a pipe inside a signature would end the table cell
    format!("`{}{}`", e.name, e.sig).replace('|', "\\|")
}

/// `docs/LUA_API_REFERENCE.md`, written from `LUA_API` so the tier lists cannot drift from the gate.
pub fn reference_markdown() -> String {
    let mut out = String::new();
    out.push_str("# Lua API reference\n\n");
    out.push_str("Generated from the tier table in `engine/koperlib-scripting/src/api.rs`. Do not edit by hand. ");
    out.push_str("[LUA_API.md](LUA_API.md) explains what each function does; this page is the complete list with its stability tier.\n\n");
    out.push_str(&format!("This is apiver **{API_VERSION}**, pack format **{K_FORMAT}**.\n\n"));

    let mut groups: Vec<&str> = Vec::new();
    for e in LUA_API {
        let g = doc_group(e.name);
        if !groups.contains(&g) {
            groups.push(g);
        }
    }

    out.push_str("## Experimental features\n\n");
    out.push_str("A pack lists the feature key under `experimental` in `pack.kopermeta`. Without it the call raises an error naming the key.\n\n");
    out.push_str("| Feature key | Functions |\n|---|---|\n");
    let mut keys: Vec<&str> = Vec::new();
    for e in LUA_API {
        if let Tier::Experimental(k) = e.tier {
            if !keys.contains(&k) {
                keys.push(k);
            }
        }
    }
    keys.sort();
    for k in &keys {
        let names: Vec<String> = LUA_API
            .iter()
            .filter(|e| e.tier == Tier::Experimental(k))
            .map(|e| format!("`{}`", e.name))
            .collect();
        out.push_str(&format!("| `{k}` | {} |\n", names.join(", ")));
    }

    out.push_str("\n## Legacy names\n\n");
    out.push_str("These work in this pack format with one warning per pack and are removed in the next one. `koperlib migrate` rewrites them.\n\n");
    out.push_str("| Legacy | Use instead |\n|---|---|\n");
    for e in LUA_API {
        if let Tier::Legacy(instead) = e.tier {
            out.push_str(&format!("| `{}` | `{instead}` |\n", e.name));
        }
    }

    let removed: Vec<&ApiEntry> = LUA_API.iter().filter(|e| e.tier == Tier::Removed).collect();
    if !removed.is_empty() {
        out.push_str("\n## Removed names\n\nCalling one of these raises an error.\n\n");
        for e in removed {
            out.push_str(&format!("* `{}`\n", e.name));
        }
    }

    out.push_str("\n## Every function\n");
    for g in groups {
        out.push_str(&format!("\n### {g}\n\n| Function | Tier | Since |\n|---|---|---|\n"));
        for e in LUA_API.iter().filter(|e| doc_group(e.name) == g) {
            let tier = match e.tier {
                Tier::Stable => "stable".to_string(),
                Tier::Experimental(k) => format!("experimental `{k}`"),
                Tier::Legacy(_) => "legacy".to_string(),
                Tier::Removed => "removed".to_string(),
            };
            out.push_str(&format!("| {} | {tier} | {} |\n", doc_call(e), e.since));
        }
    }
    out.push_str("\n*Claude AI used for documentation.*\n");
    out
}

// ── per pack policy ────────────────────────────────────────────────────────

#[derive(Clone, Debug, Default)]
pub struct ApiPolicy {
    pub pack: String,
    /// "api": "none". no tier checks at all
    pub noapi: bool,
    /// "experimental": true
    pub all_experimental: bool,
    pub features: HashSet<String>,
}

impl ApiPolicy {
    /// The policy a VM has before Java says anything: stable only. A pack that never gets a
    /// policy is treated as a plain stable pack, which is what an old pack without the new
    /// fields is.
    pub fn stable(pack: &str) -> Self {
        Self { pack: pack.to_string(), ..Self::default() }
    }

    pub fn from_json(raw: &str) -> Result<Self, String> {
        let v: serde_json::Value = serde_json::from_str(raw).map_err(|e| e.to_string())?;
        let mut p = Self::stable(v.get("pack").and_then(|x| x.as_str()).unwrap_or("?"));
        p.noapi = v.get("api").and_then(|x| x.as_str()) == Some("none");
        match v.get("experimental") {
            Some(serde_json::Value::Bool(b)) => p.all_experimental = *b,
            Some(serde_json::Value::Array(a)) => {
                p.features = a.iter().filter_map(|x| x.as_str()).map(str::to_string).collect()
            }
            _ => {}
        }
        Ok(p)
    }

    fn allows(&self, feature: &str) -> bool {
        self.noapi || self.all_experimental || self.features.contains(feature)
    }
}

pub fn experimental_features() -> Vec<&'static str> {
    let mut out: Vec<&'static str> = LUA_API
        .iter()
        .filter_map(|e| match e.tier {
            Tier::Experimental(f) => Some(f),
            _ => None,
        })
        .collect();
    out.sort();
    out.dedup();
    out
}

// ── gating ─────────────────────────────────────────────────────────────────

const GATE_SEEN: &str = "koper.gate_seen";

fn locate(lua: &Lua, name: &str) -> LuaResult<Option<(LuaTable, String)>> {
    if let Some(method) = name.strip_prefix("Entity:") {
        return Ok(Some((methods_table(lua, ENTITY_METHODS)?, method.to_string())));
    }
    if let Some(method) = name.strip_prefix("Item:") {
        return Ok(Some((methods_table(lua, ITEM_METHODS)?, method.to_string())));
    }
    let mut parts = name.split('.');
    let mut table: LuaTable = match parts.next() {
        Some(root) => match lua.globals().get::<LuaValue>(root)? {
            LuaValue::Table(t) => t,
            _ => return Ok(None),
        },
        None => return Ok(None),
    };
    let rest: Vec<&str> = parts.collect();
    let Some((last, path)) = rest.split_last() else { return Ok(None) };
    for key in path {
        table = match table.get::<LuaValue>(*key)? {
            LuaValue::Table(t) => t,
            _ => return Ok(None),
        };
    }
    Ok(Some((table, last.to_string())))
}

fn seen(lua: &Lua) -> LuaResult<LuaTable> {
    if let Ok(t) = lua.named_registry_value::<LuaTable>(GATE_SEEN) {
        return Ok(t);
    }
    let t = lua.create_table()?;
    let mt = lua.create_table()?;
    mt.set("__mode", "k")?;
    t.set_metatable(Some(mt));
    lua.set_named_registry_value(GATE_SEEN, t.clone())?;
    Ok(t)
}

const GATE_ORIGINAL: &str = "koper.gate_original";

fn registry_table(lua: &Lua, key: &str) -> LuaResult<LuaTable> {
    if let Ok(t) = lua.named_registry_value::<LuaTable>(key) {
        return Ok(t);
    }
    let t = lua.create_table()?;
    lua.set_named_registry_value(key, t.clone())?;
    Ok(t)
}

/// Puts every tiered function into the shape the policy asks for. Safe to run again with a
/// different policy (the originals are kept in the registry), and Java runs it again after
/// re-installing its modules: a function that is not one of our wrappers is the new original.
pub fn apply(lua: &Lua, policy: &ApiPolicy) -> LuaResult<()> {
    let seen = seen(lua)?;
    let originals = registry_table(lua, GATE_ORIGINAL)?;
    for e in LUA_API {
        let Some((table, key)) = locate(lua, e.name)? else { continue };
        let LuaValue::Function(current) = table.raw_get::<LuaValue>(key.as_str())? else { continue };
        let original: LuaFunction = if seen.contains_key(current.clone())? {
            match originals.get::<LuaValue>(e.name)? {
                LuaValue::Function(f) => f,
                _ => continue,
            }
        } else {
            originals.set(e.name, current.clone())?;
            current
        };
        let wrapped = match e.tier {
            Tier::Stable => None,
            Tier::Experimental(feature) if policy.allows(feature) => None,
            Tier::Experimental(feature) => {
                let msg = format!(
                    "{} is experimental (feature \"{feature}\"). add \"{feature}\" to \"experimental\" \
                     in pack.kopermeta, or set \"experimental\": true",
                    e.name
                );
                Some(lua.create_function(move |_, _: LuaMultiValue| -> LuaResult<()> {
                    Err(LuaError::RuntimeError(msg.clone()))
                })?)
            }
            Tier::Legacy(_) if policy.noapi => None,
            Tier::Legacy(instead) => {
                let name = e.name;
                let pack = policy.pack.clone();
                let warned = std::cell::Cell::new(false);
                Some(lua.create_function(move |_, args: LuaMultiValue| {
                    if !warned.replace(true) {
                        eprintln!(
                            "[KoperScript/WARN] {pack}: {name} is legacy in {K_FORMAT} and goes away in K2. \
                             use {instead}; `koperlib migrate` rewrites it"
                        );
                    }
                    original.call::<LuaMultiValue>(args)
                })?)
            }
            Tier::Removed => {
                let name = e.name;
                Some(lua.create_function(move |_, args: LuaMultiValue| {
                    original.call::<LuaMultiValue>(args).map_err(|err| {
                        LuaError::RuntimeError(format!(
                            "{err} [{name} is not part of apiver {API_VERSION}; \
                             `koperlib migrate` lists every call]"
                        ))
                    })
                })?)
            }
        };
        match wrapped {
            Some(w) => {
                seen.set(w.clone(), true)?;
                table.raw_set(key.as_str(), w)?;
            }
            None => {
                let LuaValue::Function(f) = originals.get::<LuaValue>(e.name)? else { continue };
                table.raw_set(key.as_str(), f)?;
            }
        }
    }
    lua.set_app_data(policy.clone());
    Ok(())
}

/// Re-applies whatever policy the VM already has (stable only if none was set).
pub fn reapply(lua: &Lua) -> LuaResult<()> {
    let policy = lua.app_data_ref::<ApiPolicy>().map(|p| p.clone()).unwrap_or_default();
    apply(lua, &policy)
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::*;

    const SNAPSHOT: &str = concat!(env!("CARGO_MANIFEST_DIR"), "/../../development/api/lua-stable.txt");
    const MIGRATIONS: &str = concat!(env!("CARGO_MANIFEST_DIR"), "/../../development/api/migrations.json");

    fn vm_with(policy: &str) -> i64 {
        let vm = scripting_create_vm();
        if !policy.is_empty() {
            assert_eq!(scripting_set_policy(vm, policy), 0);
        }
        vm
    }

    fn ok(vm: i64, code: &str) {
        assert_eq!(scripting_exec(vm, code), 0, "lua failed, see stderr:\n{code}");
    }

    fn major(v: &str) -> u64 {
        v.split('.').next().and_then(|m| m.parse().ok()).unwrap_or(0)
    }

    #[test]
    fn names_are_unique() {
        let mut seen = HashSet::new();
        for e in LUA_API {
            assert!(seen.insert(e.name), "{} is listed twice", e.name);
        }
    }

    // a binding nobody tiered would silently become api. this walks the real vm
    #[test]
    fn every_binding_in_the_vm_has_a_tier() {
        let vm = LuaVm::new().unwrap();
        let lua = &vm.lua;
        let mut found = Vec::new();
        let koper: LuaTable = lua.globals().get("koper").unwrap();
        for pair in koper.pairs::<String, LuaValue>() {
            let (k, v) = pair.unwrap();
            if k.starts_with('_') || INTERNAL_NAMESPACES.contains(&k.as_str()) {
                continue;
            }
            match v {
                LuaValue::Function(_) => found.push(format!("koper.{k}")),
                LuaValue::Table(t) => {
                    for inner in t.pairs::<String, LuaValue>() {
                        let (ik, iv) = inner.unwrap();
                        if !ik.starts_with('_') && matches!(iv, LuaValue::Function(_)) {
                            found.push(format!("koper.{k}.{ik}"));
                        }
                    }
                }
                _ => {}
            }
        }
        for (prefix, key) in [("Entity:", ENTITY_METHODS), ("Item:", ITEM_METHODS)] {
            let methods = methods_table(lua, key).unwrap();
            for pair in methods.pairs::<String, LuaValue>() {
                found.push(format!("{prefix}{}", pair.unwrap().0));
            }
        }
        let missing: Vec<_> = found.iter().filter(|n| entry(n).is_none()).collect();
        assert!(missing.is_empty(), "untiered bindings, add them to LUA_API: {missing:?}");

        let found: HashSet<_> = found.into_iter().collect();
        let ghosts: Vec<_> =
            LUA_API.iter().filter(|e| !e.java && !found.contains(e.name)).map(|e| e.name).collect();
        assert!(ghosts.is_empty(), "listed but not installed by this crate (mark java?): {ghosts:?}");
    }

    #[test]
    fn every_legacy_and_removed_name_has_a_migration_rule() {
        let raw = std::fs::read_to_string(MIGRATIONS).unwrap();
        let json: serde_json::Value = serde_json::from_str(&raw).unwrap();
        let from: HashSet<String> = json["rules"]
            .as_array()
            .unwrap()
            .iter()
            .map(|r| r["from"].as_str().unwrap().to_string())
            .collect();
        for e in LUA_API {
            if matches!(e.tier, Tier::Legacy(_) | Tier::Removed) {
                assert!(from.contains(e.name), "{} needs a rule in development/api/migrations.json", e.name);
            }
        }
    }

    // the freeze. stable lines may be added in a minor, but changing or dropping one needs a new
    // apiver major plus a migration rule. UPDATE_API_SNAPSHOT=1 rewrites the file once that holds
    #[test]
    fn stable_api_matches_the_committed_snapshot() {
        let current = stable_snapshot();
        let committed = std::fs::read_to_string(SNAPSHOT).unwrap_or_default();
        let committed_ver = committed
            .lines()
            .next()
            .and_then(|l| l.rsplit(' ').next())
            .unwrap_or(API_VERSION)
            .to_string();
        let now: HashSet<&str> = current.lines().skip(1).collect();
        let rules = std::fs::read_to_string(MIGRATIONS).unwrap();
        let broken: Vec<&str> = committed
            .lines()
            .skip(1)
            .filter(|l| !now.contains(l))
            .filter(|l| {
                let name = l.split(' ').next().unwrap();
                major(API_VERSION) <= major(&committed_ver) || !rules.contains(&format!("\"{name}\""))
            })
            .collect();
        assert!(
            broken.is_empty(),
            "stable api changed without an apiver major bump and a migration rule:\n{}",
            broken.join("\n")
        );
        if current != committed {
            if std::env::var("UPDATE_API_SNAPSHOT").is_ok() {
                std::fs::write(SNAPSHOT, &current).unwrap();
            } else {
                panic!("development/api/lua-stable.txt is out of date; rerun with UPDATE_API_SNAPSHOT=1");
            }
        }
    }

    // docs/LUA_API_REFERENCE.md is this table printed out. same switch as the snapshot rewrites it
    #[test]
    fn reference_doc_matches_the_table() {
        const DOC: &str = concat!(env!("CARGO_MANIFEST_DIR"), "/../../docs/LUA_API_REFERENCE.md");
        let current = reference_markdown();
        if std::fs::read_to_string(DOC).unwrap_or_default() != current {
            if std::env::var("UPDATE_API_SNAPSHOT").is_ok() {
                std::fs::write(DOC, &current).unwrap();
            } else {
                panic!("docs/LUA_API_REFERENCE.md is out of date; rerun with UPDATE_API_SNAPSHOT=1");
            }
        }
    }

    #[test]
    fn experimental_needs_an_opt_in() {
        let vm = vm_with("");
        assert_eq!(scripting_exec(vm, "koper.kontra.destroy(1)"), 1);
        ok(vm, r#"local okk, err = pcall(koper.later, 1, function() end)
                  assert(not okk and string.find(tostring(err), '"timers"', 1, true), tostring(err))"#);
        scripting_destroy_vm(vm);

        let vm = vm_with(r#"{"pack":"t","experimental":["timers"]}"#);
        ok(vm, "koper.later(1, function() end)");
        assert_eq!(scripting_exec(vm, "koper.kontra.destroy(1)"), 1);
        // a second policy on the same vm puts the real functions back
        assert_eq!(scripting_set_policy(vm, r#"{"pack":"t","experimental":true}"#), 0);
        ok(vm, "koper.kontra.destroy(1)");
        scripting_destroy_vm(vm);

        let vm = vm_with(r#"{"pack":"t","api":"none"}"#);
        ok(vm, "koper.kontra.destroy(1); koper.every(5, function() end)");
        scripting_destroy_vm(vm);
    }

    #[test]
    fn regate_catches_a_module_java_installed_later() {
        let vm = vm_with(r#"{"pack":"t"}"#);
        ok(vm, "koper.items = {} function koper.items.animation() return 1 end");
        assert_eq!(scripting_regate(vm), 0);
        assert_eq!(scripting_exec(vm, "koper.items.animation('x')"), 1);
        scripting_destroy_vm(vm);
    }

    #[test]
    fn legacy_still_works_and_removed_says_where_to_go() {
        let vm = vm_with(r#"{"pack":"t"}"#);
        ok(vm, r#"local e = koper.Entity.new("minecraft:pig")
                  assert(koper.entity.get_id(e) == "minecraft:pig")
                  assert(e:get_look_direction().z == 1)
                  local okk, err = pcall(koper.ui.screen, "x")
                  assert(not okk and string.find(tostring(err), "koperlib migrate", 1, true), tostring(err))"#);
        scripting_destroy_vm(vm);
    }

    #[test]
    fn entities_share_one_method_table() {
        let vm = vm_with("");
        ok(vm, r#"local a, b = koper.Entity.new("a"), koper.Entity.new("b")
                  assert(a.get_id == b.get_id and a:get_id() == "a" and b:get_id() == "b")
                  assert(rawget(a, "get_id") == nil)"#);
        scripting_destroy_vm(vm);
    }

    #[test]
    fn listeners_run_by_priority_and_can_cancel() {
        let vm = vm_with("");
        ok(vm, r#"
            local order = {}
            koper.events.on("t", function() order[#order+1] = "mid" end)
            koper.events.on("t", function() order[#order+1] = "low" end, { priority = -5 })
            koper.events.on("t", function(e) order[#order+1] = "high"; e.cancel = true end, { priority = 10 })
            koper.events.on("t", function() order[#order+1] = "mid2" end)
            koper.events.on("t", function() error("boom") end)
            local cancelled = koper.events.fire("t", {})
            assert(cancelled == true)
            assert(table.concat(order, ",") == "high,mid,mid2,low", table.concat(order, ","))
            assert(koper.events.fire("t", "not a table") == false)
            assert(koper.events.fire_json("nobody", "{}") == false)
        "#);
        assert_eq!(scripting_exec_flag(vm, "return koper.events.fire('t', {})"), 1);
        assert_eq!(scripting_exec_flag(vm, "return koper.events.fire('nobody', {})"), 0);
        scripting_destroy_vm(vm);
    }

    #[test]
    fn a_spinning_listener_still_kills_the_fire() {
        let vm = vm_with("");
        scripting_set_timeout(vm, 50);
        ok(vm, "koper.events.on('spin', function() while true do end end)");
        let started = std::time::Instant::now();
        assert_eq!(scripting_exec(vm, "koper.events.fire('spin', {})"), 1);
        assert!(started.elapsed() < std::time::Duration::from_secs(5));
        scripting_destroy_vm(vm);
    }

    #[test]
    fn timers_fire_on_their_tick_and_cancel() {
        let vm = vm_with(r#"{"pack":"t","experimental":["timers"]}"#);
        ok(vm, r#"
            hits, laps = 0, 0
            koper.later(3, function() hits = hits + 1 end)
            lap = koper.every(2, function() laps = laps + 1 end)
            local dead = koper.later(1, function() error("should not run") end)
            assert(dead:cancel() == true and dead:cancel() == false)
        "#);
        for _ in 0..2 {
            assert_eq!(scripting_tick(vm, 100, true), 0);
        }
        ok(vm, "assert(hits == 0 and laps == 1, hits .. ' ' .. laps)");
        assert_eq!(scripting_tick(vm, 101, true), 0);
        ok(vm, "assert(hits == 1 and laps == 1 and koper.world.get_time() == 101)");
        assert_eq!(scripting_tick(vm, 102, true), 0);
        ok(vm, "assert(laps == 2) lap:cancel()");
        for _ in 0..6 {
            assert_eq!(scripting_tick(vm, 103, true), 0);
        }
        ok(vm, "assert(hits == 1 and laps == 2)");
        scripting_destroy_vm(vm);
    }

    #[test]
    fn a_spinning_timer_is_killed_and_dropped() {
        let vm = vm_with(r#"{"pack":"t","experimental":true}"#);
        scripting_set_timeout(vm, 30);
        ok(vm, "spins = 0 koper.every(1, function() spins = spins + 1 while true do end end)");
        for _ in 0..3 {
            assert_eq!(scripting_tick(vm, 0, true), 0);
        }
        ok(vm, "assert(spins == 1, spins)");
        scripting_destroy_vm(vm);
    }

    #[test]
    fn a_pack_cannot_eat_the_servers_ram() {
        let vm = vm_with("");
        scripting_set_memory_limit(vm, 8 * 1024 * 1024);
        assert_eq!(scripting_exec(vm, "local t = {} for i = 1, 1e9 do t[i] = string.rep('x', 1e6) .. i end"), 1);
        assert_eq!(scripting_exec(vm, "big = string.rep('x', 64 * 1024 * 1024)"), 1);
        // the vm is still fine after the garbage goes
        ok(vm, "collectgarbage() local s = string.rep('y', 1000) assert(#s == 1000)");
        scripting_destroy_vm(vm);
    }

    #[test]
    fn only_a_trusted_vm_gets_files() {
        let vm = scripting_create_vm_with(false);
        ok(vm, "assert(io ~= nil and os.getenv ~= nil and koper.world ~= nil)");
        scripting_set_timeout(vm, 50);
        assert_eq!(scripting_exec(vm, "while true do end"), 1);
        scripting_destroy_vm(vm);
    }
}

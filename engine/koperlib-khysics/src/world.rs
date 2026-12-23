// KhysWorld — one Rapier physics world per MC dimension
// lives ONLY on the physics thread — Java never locks this directly
use glam::{Quat, Vec3};
use rapier3d::prelude::*;
use std::collections::{HashMap, HashSet, VecDeque};
use crate::obb::Obb;
use crate::hull::{self, HullBook, HullCell};
use crate::sections::{self, SectionStore};

// ── khys debug logger ────────────────────────────────────────────────────────
// Rust eprintln never shows in the runClient console, so we dump physics state to a file instead.
// lands in the game's working dir (run/koperlib_khys.log), truncated fresh on each launch, flushed
// per line so it survives a hard game close. read it after closing the game. compile out by flipping
// KHYS_DEBUG = false.
const KHYS_DEBUG: bool = false;

// Island bookkeeping check. Rapier keeps "which island is a body in" and "which islands are awake"
// in parallel arrays; when they drift apart the solver quietly simulates the wrong set of bodies and
// a joint stops being solved at all — the parts sag apart under gravity and the next solve that DOES
// see the joint fires them across the map. Flip this on and every broken invariant lands in
// run/koperlib_khys.log with the step number. Costs a full walk of every island per step, so it is a
// debugging switch, not something to ship.
const KHYS_VALIDATE_ISLANDS: bool = true;

// extra solver iterations for an island that contains a joint. this multiplies the WHOLE island's
// solver cost, so it is the first dial to turn when [KhysProfile] says "solver". 16 is what killed
// the visible bearing wobble; anything lower needs a wobble check on a real car
const JOINT_SOLVER_ITERS: usize = 16;
// sweeps over the joints per solver pass. a light part held between two joints (bearing rotor
// under a suspension) sags 6 degrees at 1, 1.5 at 4, 0.7 at 8, 0.3 at 16
const JOINT_SWEEPS: usize = 8;
// the most one blow (a fist, a hammer, a blast) may add to a body's speed, blocks/s. the callers size
// their impulse for whole blocks, and a scrap plate of 8 grams left at 1700
const MAX_BLOW_SPEED: f32 = 40.0;
// how far ahead of a moving body terrain is asked for, blocks
const LOOK_AHEAD_MAX: f32 = 96.0;
// sweeps do not replace mass: the same sag is 0.002 rad when that light part weighs 3 kg instead
// of 0.6, which no affordable sweep count reaches (32 sweeps cost a small ship 0.75 ms a step).
// a part that sits between two joints should not be much lighter than what it carries
static KHYS_LOG: std::sync::OnceLock<std::sync::Mutex<std::fs::File>> = std::sync::OnceLock::new();

// koperlib_khys_slow.log in the server folder, always on: it is written only when a step is slow
pub fn slow_terrain_log(args: std::fmt::Arguments) {
    static LOG: std::sync::OnceLock<Option<std::sync::Mutex<std::fs::File>>> = std::sync::OnceLock::new();
    let Some(cell) = LOG.get_or_init(|| std::fs::OpenOptions::new().create(true).append(true)
        .open("koperlib_khys_slow.log").ok().map(std::sync::Mutex::new)) else { return };
    if let Ok(mut f) = cell.lock() {
        use std::io::Write;
        let secs = std::time::SystemTime::now().duration_since(std::time::UNIX_EPOCH).map_or(0, |d| d.as_secs());
        let _ = writeln!(f, "{secs} {args}");
    }
}

pub fn khys_log(args: std::fmt::Arguments) {
    if !KHYS_DEBUG && !KHYS_VALIDATE_ISLANDS { return; }
    let cell = KHYS_LOG.get_or_init(|| {
        let f = std::fs::File::create("koperlib_khys.log")
            .or_else(|_| std::fs::File::create(std::env::temp_dir().join("koperlib_khys.log")))
            .expect("khys log file");
        std::sync::Mutex::new(f)
    });
    if let Ok(mut f) = cell.lock() {
        use std::io::Write;
        let _ = writeln!(f, "{}", args);
        let _ = f.flush();
    }
}

// ── PhysicsCmd (inlined from cmd.rs) ─────────────────────────────────────────

pub enum PhysicsCmd {
    SpawnKontra        { id: i64, positions: Vec<[i32; 3]>, masses: Vec<f32>, light_count: usize, spawn_pos: [f32; 3] },
    SpawnKontraOffsets { id: i64, offsets: Vec<[f32; 3]>, masses: Vec<f32>, light_count: usize, spawn_pos: [f32; 3] },
    DestroyKontra(i64),
    SetBreakMode { id: i64, mode: BreakMode },
    ApplyForce   { id: i64, f: [f32; 3] },
    ApplyTorque  { id: i64, t: [f32; 3] },
    ApplyImpulse { id: i64, imp: [f32; 3] },
    ApplyImpulseGroup { id: i64, imp: [f32; 3] },
    ApplyImpulseAtPoint { id: i64, imp: [f32; 3], point: [f32; 3] },
    ApplyLocalImpulseAtPoint { id: i64, imp: [f32; 3], point: [f32; 3] },
    SetBlockMaterials { id: i64, materials: Vec<[f32; 15]> },
    SetBlockShapes { id: i64, shapes: Vec<[f32; 11]> },
    SetVelocity  { id: i64, v: [f32; 3] },
    SetAngularVelocity { id: i64, v: [f32; 3] },
    SetAtmosphere { drag: f32 },
    SetFlightPolicy { enabled: bool, max_speed: f32, min_section_y: i32, max_section_y: i32 },
    Fence(std::sync::mpsc::Sender<WorldSnapshot>),
    SetDamping   { id: i64, linear: f32, angular: f32 },
    SetParked    { id: i64, parked: bool },
    SetTransform { id: i64, pos: [f32; 3], rot: [f32; 4] },
    AddBlock  { id: i64, offset: [f32; 3], mass: f32 },
    RemoveBlock { id: i64, local: [i32; 3] },
    RemoveBlockExact { id: i64, offset: [f32; 3] },
    SetFluids(Vec<[i32; 4]>),
    // full 16^3 occupancy bitset for one section — Java streams these when we report them missing.
    // upload BEFORE the spawn cmd in the same batch = terrain is there for the very first step.
    UploadSection { pos: [i32; 3], bits: Box<[u64; 64]>, shapes: HashMap<u16, Vec<[f32; 6]>> },
    // one world cell flipped (block placed/broken) — no-op if we don't cache that section
    SetTerrainBlock { pos: [i32; 3], solid: bool, boxes: Vec<[f32; 6]> },
    SelfRight { id: i64 },
    SetGravity { gx: f32, gy: f32, gz: f32 },
    SetSleepAllowed { id: i64, allowed: bool },
    // the kontra's aero elements (one per tagged block) — replaces the whole set each time Java resends
    SetAero { id: i64, surfaces: Vec<AeroSurface> },
    SetAeroMode { id: i64, mode: AeroMode },
    SetWind { v: [f32; 3] },
    // per body wind; a non-finite vector hands the body back to the world wind
    SetBodyWind { id: i64, v: [f32; 3] },
    // the dimension's air: density multiplier, sea level, scale height (blocks for e-fold), floor
    SetAir { density: f32, sea_level: f32, scale_height: f32, min_density: f32 },
    SetPropReaction(f32),
    // joints — bearing = revolute + motor, piston = prismatic + motor. anchors in each body's
    // local (block-offset) space, axis shared by both local frames (kontras spawn unrotated)
    CreateRevoluteJoint { joint_id: i64, a: i64, b: i64, anchor_a: [f32; 3], anchor_b: [f32; 3], axis: [f32; 3] },
    CreatePrismaticJoint { joint_id: i64, a: i64, b: i64, anchor_a: [f32; 3], anchor_b: [f32; 3], axis: [f32; 3] },
    CreateRopeJoint { joint_id: i64, a: i64, b: i64, anchor_a: [f32; 3], anchor_b: [f32; 3], length: f32 },
    JointSetBladeHandedness { joint_id: i64, hand: f32 },
    // body b's frame turned against body a's when they meet at this joint: v_b = turn * v_a. a joint is
    // born with both frames alike, a welder that turned a machine onto a body standing another way needs
    // this or the solver tears the joint across its axis on the first step
    JointSetTurn { joint_id: i64, turn: [f32; 4] },
    JointSetMotor { joint_id: i64, target_vel: f32, max_force: f32 },
    JointSetMotorPosition { joint_id: i64, target_pos: f32, stiffness: f32, damping: f32, max_force: f32, force_based: bool },
    JointSetLimits { joint_id: i64, min: f32, max: f32 },
    JointClearLimits { joint_id: i64 },
    DestroyJoint(i64),
    // water buoyancy volumes per block (jround key) — Java resends like aero. missing key = 1.0
    SetBuoyancy { id: i64, entries: Vec<([i32; 3], f32)> },
    // air a hull holds: `cells` displace water like a full block that weighs nothing, `mouths` are the
    // open cells right above them, where water comes in once they go under. body offsets, like blocks
    // `volume`: water one air cell displaces, in mass units like buoyancy volumes
    SetHullAir { id: i64, volume: f32, cells: Vec<[f32; 3]>, mouths: Vec<[f32; 3]> },
    SetWaterDensity(f32),
    // fluid occupancy bitset for one section — ONLY lands on already-uploaded sections, Java
    // sends it right after the solids upload of the same section
    UploadSectionFluids { pos: [i32; 3], bits: Box<[u64; 64]> },
    SetFluidBlock { pos: [i32; 3], fluid: bool },
    // surfaces of a section's ice, slime and honey: (bit index -> [friction, restitution])
    UploadSectionMaterials { pos: [i32; 3], materials: HashMap<u16, [f32; 2]> },
    SetTerrainMaterial { pos: [i32; 3], material: Option<[f32; 2]> },
    // ── steady pushes and per-body knobs, the vehicle toolkit ──
    // a force + torque (world frame, through the centre of mass) re-applied EVERY step until replaced.
    // apply_force only lasts one 60Hz step, which is useless from a 20Hz server tick
    SetHeldPush { id: i64, force: [f32; 3], torque: [f32; 3] },
    // spin kick, the angular twin of apply_impulse. used to need two opposite point impulses
    ApplyAngularImpulse { id: i64, imp: [f32; 3] },
    SetGravityScale { id: i64, scale: f32 },
    // multiplies what water pushes up on this body. 1 = normal, 0 = sinks like a stone
    SetBuoyancyScale { id: i64, scale: f32 },
    SetHullMinBlocks(i32),
    SetCellBuoyancy { id: i64, offset: [f32; 3], volume: f32 },
    SetCellMaterial { id: i64, material: [f32; 15], shapes: Vec<[f32; 11]> },
    SetFrozen { id: i64, frozen: bool },
    // hand this body to the Java pusher every step (see PUSHER)
    SetPushed { id: i64, on: bool },
    SetNoContact { a: i64, b: i64, on: bool },
    // the track a wagon runs on, world points of the rail base. deck = the kontra that carries it, 0 = world.
    // no points = off the rails
    SetRailBed { id: i64, deck: i64, up: f32, points: Vec<[f32; 3]> },
    // one block's weight changed without the block itself changing (ballast, a filled tank)
    SetBlockMass { id: i64, offset: [f32; 3], mass: f32 },
    SpawnRagdoll { id: i64, bones: Vec<RagdollBone>, joints: Vec<RagdollJoint>, vel: [f32; 3], spin: [f32; 3], center: [f32; 3] },
    RagdollImpulse { id: i64, vel: [f32; 3], spin: [f32; 3], center: [f32; 3] },
    DestroyRagdoll { id: i64 },
}

/// One rigid bone of a ragdoll: a box with world pose and mass in kg.
#[derive(Clone, Copy, Debug)]
pub struct RagdollBone { pub half: [f32; 3], pub pos: [f32; 3], pub rot: [f32; 4], pub mass: f32 }

/// Ball joint between two bones, anchors in each bone's local frame, swing limit in radians per axis.
#[derive(Clone, Copy, Debug)]
pub struct RagdollJoint { pub parent: usize, pub child: usize, pub anchor_parent: [f32; 3], pub anchor_child: [f32; 3], pub swing: f32 }

struct Ragdoll { bones: Vec<RigidBodyHandle> }

pub const IMPACT_STRIDE: usize = 12;
const IMPACT_MIN_SPEED: f32 = 1.2;
const MAX_PENDING_IMPACTS: usize = 64;

/// One real physical collision above {@code IMPACT_MIN_SPEED} closing speed.
/// {@code body_a} and {@code body_b} are positive kontra ids, negative ragdoll ids, or 0 for terrain.
#[derive(Clone, Copy, Debug)]
pub struct ImpactEvent {
    pub body_a: i64,
    pub body_b: i64,
    pub x: f32,
    pub y: f32,
    pub z: f32,
    pub nx: f32,
    pub ny: f32,
    pub nz: f32,
    pub impulse: f32,
    pub speed: f32,
}

/// How an awake body moved right before the solver ran.
#[derive(Clone, Copy)]
struct PreVelocity { handle: RigidBodyHandle, lin: Vec3, ang: Vec3, com: Vec3 }

#[derive(Default)]
struct ImpactScratch {
    awake: Vec<PreVelocity>,
    // arena index of a body -> its place in `awake` + 1, 0 when it slept or never moves
    slot:  Vec<u32>,
    // arena index of a body -> kontra id, -ragdoll id or 0. filled only in steps that hit something
    owner: Vec<i64>,
}

impl ImpactScratch {
    fn before(&self, handle: Option<RigidBodyHandle>) -> Option<&PreVelocity> {
        let slot = *self.slot.get(handle?.into_raw_parts().0 as usize)?;
        if slot == 0 { None } else { self.awake.get(slot as usize - 1) }
    }

    fn owner(&self, handle: Option<RigidBodyHandle>) -> i64 {
        handle.and_then(|h| self.owner.get(h.into_raw_parts().0 as usize).copied()).unwrap_or(0)
    }
}

/// floats per bone in a ragdoll snapshot: position, rotation xyzw, linear and angular velocity
pub const RAGDOLL_BONE_LEN: usize = 13;

// ── the pusher: a Java callback run ON the physics thread, once per step per pushed body ─────────
// ship mods are usually written around "physics calls me every physics tick with fresh state and I push". the
// 20Hz server tick can't do that: it reads a pose that's already a step old and its force dies after
// one of the three steps. the pusher is the same contract, native: fresh state in, force + torque out.
// signature: (kontra_id, state[BODY_STATE_LEN], out[6] = force xyz, torque xyz, world frame at COM)
pub type PushFn = extern "C" fn(i64, *const f32, *mut f32);
pub static PUSHER: std::sync::atomic::AtomicUsize = std::sync::atomic::AtomicUsize::new(0);

// one body's state as a flat float block — same layout for the pusher and for the snapshot readback
//  [0..3]   origin (what getAllTransforms reports)     [3..7]   rotation xyzw
//  [7..10]  linear velocity of the centre of mass      [10..13] angular velocity, world, rad/s
//  [13..16] centre of mass, world                      [16..19] centre of mass, body frame (from origin)
//  [19]     mass                                       [20..29] inertia about the COM, world, row-major
//  [29..32] gravity this body feels (scale included)   [32]     dt of the step (0 in snapshots)
//  [33]     share of blocks in water 0..1              [34]     flags: 1 sleeping, 2 aligned, 4 parked
//  [35..38] khysics' own force on it this step so far (water + aero + held push), world
//  [38]     gravity scale                              [39]     buoyancy scale
//  [40]     hull flood 0..1: how much of the open hull air has taken on water
pub const BODY_STATE_LEN: usize = 41;

pub struct KontraSnap {
    pub pos: [f32; 3],
    pub rot: [f32; 4],
    pub vel: [f32; 3],
    pub obb: Obb,
    // resting within a hair of the world grid (align-assist finished) — Java swaps SAT pushout
    // for real solid VoxelShapes while this is true
    pub aligned: bool,
    pub state: [f32; BODY_STATE_LEN],
}

pub struct WorldSnapshot {
    pub kontras: HashMap<i64, KontraSnap>,
    // sections the physics wants but Java hasn't uploaded yet — polled every server tick
    pub missing_sections: Vec<[i32; 3]>,
    // joint_id -> [angle_or_pos, velocity_along_axis] — wheels read spin speed off this
    pub joints: HashMap<i64, [f32; 3]>,
    // ragdoll_id -> RAGDOLL_BONE_LEN floats per bone, in spawn order
    pub ragdolls: HashMap<i64, Vec<f32>>,
    // physics steps taken when this snapshot was built
    pub step: u64,
}

impl Default for WorldSnapshot {
    fn default() -> Self {
        Self {
            kontras: HashMap::new(),
            missing_sections: Vec::new(),
            joints: HashMap::new(),
            ragdolls: HashMap::new(),
            step: 0,
        }
    }
}

// ── KontraKtion + Fragment (inlined from contraption.rs) ─────────────────────

#[derive(Clone, Copy, PartialEq, Eq, Debug)]
pub enum BreakMode { Bounce, Destructible }

#[derive(Clone, Copy, PartialEq, Eq, Debug)]
pub enum AeroMode { Low, Correct, Extreme }

impl AeroMode {
    pub fn from_i32(value: i32) -> Self {
        match value { 1 => Self::Low, 3 => Self::Extreme, _ => Self::Correct }
    }
}

pub struct Fragment {
    pub pos:    [f32; 3],
    pub vel:    [f32; 3],
    pub blocks: Vec<[i32; 3]>,
}

// contact filter: parts of one creation ignore each other, everything else collides as usual
struct AssemblyHooks<'a> {
    assembly: &'a HashMap<RigidBodyHandle, u32>,
    sections: &'a SectionStore,
    // tyre colliders: the tyre radius, for the ledge ramp
    wheels: &'a HashMap<ColliderHandle, f32>,
    street: &'a HashMap<ColliderHandle, WheelStreetSupport>,
    // wheels that met a ramp this step. the hook only reads, so the set sits behind a lock
    // wheel -> the flat way out of the step face it ramped on this step
    ramped: &'a std::sync::Mutex<HashMap<RigidBodyHandle, Vec3>>,
    // wagons on rails, with the body their track lies on (None = the world)
    rails: &'a HashMap<RigidBodyHandle, (Option<RigidBodyHandle>, &'a RailBed)>,
}

// the line of track under a wagon. its rails carry it, so nothing under that line can be in its way: the
// nose of a long floor ran into the bank of a ramp before the wheels got there to lift it
pub struct RailBed {
    pub deck: i64,
    pub up: f32,
    pub points: Vec<Vec3>,
}

// the track block itself and whatever stands no higher
const RAIL_BED_SLACK: f32 = 0.5;
// sideways reach from the line, wide enough for the bed under any wagon
const RAIL_BED_REACH: f32 = 6.0;

impl RailBed {
    fn carries(&self, point: Vec3) -> bool {
        let mut best = (RAIL_BED_REACH * RAIL_BED_REACH, None);
        for pair in self.points.windows(2) {
            let along = pair[1] - pair[0];
            let flat = along.x * along.x + along.z * along.z;
            let off = point - pair[0];
            let t = if flat < 1.0e-8 { 0.0 } else { ((off.x * along.x + off.z * along.z) / flat).clamp(0.0, 1.0) };
            let at = pair[0] + along * t;
            let away = (point.x - at.x).powi(2) + (point.z - at.z).powi(2);
            if away < best.0 { best = (away, Some(at.y)); }
        }
        best.1.is_some_and(|y| (point.y - y) * self.up < RAIL_BED_SLACK)
    }
}

// Prediction reaches the continuous street surface without changing the physical tyre radius.
const WHEEL_STREET_MARGIN: f32 = 0.56;

struct WheelStreetSupport {
    center: Vec3,
    point: Vec3,
    normal: Vec3,
    offset: Vec3,
}

fn terrain_column_top(sections: &SectionStore, x: f32, z: f32, low: f32, high: f32, obstacle_high: f32) -> Option<f32> {
    let wx = x.floor() as i32;
    let wz = z.floor() as i32;
    let mut top: Option<f32> = None;
    let mut occupied_top = f32::NEG_INFINITY;
    for wy in low.floor() as i32 - 1..=obstacle_high.floor() as i32 {
        let section = sections.sections.get(&[wx.div_euclid(16), wy.div_euclid(16), wz.div_euclid(16)])?;
        let (lx, ly, lz) = (wx.rem_euclid(16), wy.rem_euclid(16), wz.rem_euclid(16));
        let mut consider = |y: f32| {
            if y >= low && y <= high && !sections.solid_point_at(Vec3::new(x, y + 0.002, z)) {
                top = Some(top.map_or(y, |old| old.max(y)));
            }
        };
        if section.get(lx, ly, lz) {
            let y = wy as f32 + 1.0;
            if y >= low { occupied_top = occupied_top.max(y); }
            consider(y);
        }
        if let Some(boxes) = section.shapes.get(&(((ly * 16 + lz) * 16 + lx) as u16)) {
            let (ix, iz) = (x - wx as f32, z - wz as f32);
            for b in boxes {
                let (min_y, max_y) = (wy as f32 + b[1], wy as f32 + b[4]);
                if max_y >= low && min_y <= obstacle_high {
                    // Thin rails can miss every sample ray but still block the tyre.
                    if b[0] > 0.0 || b[2] > 0.0 || b[3] < 1.0 || b[5] < 1.0 { return None; }
                    occupied_top = occupied_top.max(max_y);
                }
                if ix >= b[0] && ix <= b[3] && iz >= b[2] && iz <= b[5] { consider(wy as f32 + b[4]); }
            }
        }
    }
    let top = top?;
    // A roof or overhang above this floor keeps its real side and underside contacts.
    if occupied_top > top + 0.002 { return None; }
    Some(top)
}

fn wheel_street_support(sections: &SectionStore, center: Vec3, axle: Vec3, radius: f32) -> Option<WheelStreetSupport> {
    let bottom = center.y - radius;
    let obstacle_high = (center.y + radius + 0.125 + WHEEL_STREET_MARGIN).max(bottom + 1.1);
    let (wx, wz) = (center.x.floor(), center.z.floor());
    let mut tops = [[0.0f32; 3]; 3];
    for x in 0..3 { for z in 0..3 {
        let (px, pz) = (wx + x as f32 - 0.5, wz + z as f32 - 0.5);
        tops[x][z] = terrain_column_top(sections, px, pz, bottom - 1.1, bottom + 1.1, obstacle_high)?;
    }}
    // Uniform ground keeps its ordinary shape contacts, including partial blocks and tilted tyres.
    if tops.iter().flatten().all(|height| (*height - tops[1][1]).abs() < 1.0e-4) { return None; }
    for x in 0..3 { for z in 0..3 {
        let (px, pz) = (wx + x as f32 - 0.5, wz + z as f32 - 0.5);
        // A broad slab/cube surface supports a street; narrow rails and posts keep their real shape.
        for (dx, dz) in [(-0.49, -0.49), (-0.49, 0.49), (0.49, -0.49), (0.49, 0.49)] {
            let side = terrain_column_top(sections, px + dx, pz + dz, bottom - 1.1, bottom + 1.1, obstacle_high)?;
            if (side - tops[x][z]).abs() > 0.02 { return None; }
        }

        if x > 0 && (tops[x][z] - tops[x - 1][z]).abs() > 0.51 { return None; }
        if z > 0 && (tops[x][z] - tops[x][z - 1]).abs() > 0.51 { return None; }
    }}
    let vertex = |x: usize, z: usize| (tops[x][z] + tops[x + 1][z] + tops[x][z + 1] + tops[x + 1][z + 1]) * 0.25;
    let (h00, h10, h01, h11) = (vertex(0, 0), vertex(1, 0), vertex(0, 1), vertex(1, 1));
    let (fx, fz) = (center.x - wx, center.z - wz);
    let height = (h00 * (1.0 - fx) + h10 * fx) * (1.0 - fz) + (h01 * (1.0 - fx) + h11 * fx) * fz;
    let dx = (h10 - h00) * (1.0 - fz) + (h11 - h01) * fz;
    let dz = (h01 - h00) * (1.0 - fx) + (h11 - h10) * fx;
    let normal = Vec3::new(-dx, 1.0, -dz).normalize();
    let axial = normal.dot(axle);
    let radial = normal - axle * axial;
    let offset = radial.try_normalize().unwrap_or(Vec3::ZERO) * radius
        + axle * if axial.abs() > 1.0e-5 { axial.signum() * 0.125 } else { 0.0 };
    Some(WheelStreetSupport { center, point: Vec3::new(center.x, height, center.z), normal, offset })
}

// the fastest a build goes up a ledge ramp. a 45 degree slope met at full speed turned the car's
// whole speed into height and threw it into the air
const LEDGE_CLIMB_SPEED: f32 = 3.0;
// ...and the most pitch or roll it keeps, radians a second, on everything but its wheels. the ramp
// pushes a wheel well ahead of the centre of mass, so capping the climb alone still left the car
// spinning nose up at 3 to 4 rad/s after a stair of a hill, and it went over backwards (2026-12-03,
// gametest aCarDrivesUpAStepAndAHill). turning is left alone, and wheels keep their spin
const LEDGE_TIP_SPIN: f32 = 1.0;
// ...until this many steps after its last ramp contact
const LEDGE_TIP_STEPS: u64 = 20;

// a slab and a little slack; and how far the ramp over one leans back: about 17 degrees
const HALF_STEP: f32 = 0.56;
const HALF_STEP_LEAN: f32 = 0.3;

// how high a ledge a wheel gets up: a standard wheel a full block, a large one two (owner 2026-11-07:
// front wheels managed half blocks, rear ones barely, and full blocks should work too)
fn wheel_climb(radius: f32) -> f32 {
    if radius >= 0.75 { 2.0 } else { 1.0 }
}

// an invisible ramp: a tyre pressed against the face of a terrain step it may climb meets that face as
// a 45 degree slope, so whatever pushes it (its own drive, or the car behind it) carries it up instead
// of into a wall. a step taller than its climb stays a wall. the radius alone (0.53, 0.81) climbs far less
fn ledge_ramp(sections: &SectionStore, bodies: &RigidBodySet, wheel: RigidBodyHandle, radius: f32,
              point: Vec3, outward: Vec3) -> Option<Vec3> {
    if outward.y > 0.7 || outward.y < -0.2 { return None; }
    let flat = Vec3::new(outward.x, 0.0, outward.z).try_normalize()?;
    let b = bodies.get(wheel)?;
    // moving away from the step already: leave it alone
    let v = b.linvel();
    if Vec3::new(v.x, 0.0, v.z).dot(-flat) < -0.5 { return None; }
    let bottom = b.translation().y - radius;
    let probe = point - flat * 0.03;
    let climb = wheel_climb(radius);
    let mut y = bottom + 0.02;
    let mut top = None;
    while y <= bottom + climb + 0.1 {
        if !sections.solid_point_at(Vec3::new(probe.x, y, probe.z)) { top = Some(y); break; }
        y += 1.0 / 32.0;
    }
    let height = top? - bottom;
    if height <= 0.05 || height > climb + 0.05 { return None; }
    // a step is something to stand on. a railing, a fence or a wall post is a face with nothing behind
    // it, and a tyre that took it for a step rolled up a bridge rail and over the side (owner 2026-11-10)
    let behind = point - flat * 0.6;
    if !sections.solid_point_at(Vec3::new(behind.x, top? - 0.06, behind.z)) { return None; }
    // a 45 degree face eats half the speed of whatever rolls into it. fine for a full block, that is
    // meant to be work, but a street is half steps all the way up a hill and every one of them was a
    // thump (owner 2026-11-10). up to half a block the ramp is a shallow one the car just rolls over
    let lean = if height <= HALF_STEP { HALF_STEP_LEAN } else { 1.0 };
    Some((flat * lean + Vec3::Y).normalize())
}

// a contact on a side of a terrain box that has another solid block right behind it is a contact with
// the inside of the ground. terrain is cut into 16^3 sections and merged into boxes, so a flat floor
// still has walls at every seam, and a body standing across one rams them: anything wider than a block
// stopped dead from any speed on flat ground. the boxes are a storage detail, the surface is the blocks
fn inner_terrain_face(sections: &SectionStore, point: Vec3, outward: Vec3) -> bool {
    let (ax, ay, az) = (outward.x.abs(), outward.y.abs(), outward.z.abs());
    let dominant = ax.max(ay).max(az);
    // a slanted normal says "box edge". it is a real edge only with air past it on every side it faces:
    // at a seam in a flat floor one side is more floor, and a slightly tilted body snags on it just the
    // same. the flat contact next to it keeps carrying the weight
    if dominant < 0.9 {
        let solid = |p: Vec3| sections.solid_point_at(p);
        let sides = [Vec3::X * outward.x.signum(), Vec3::Y * outward.y.signum(), Vec3::Z * outward.z.signum()];
        let facing = [ax > 0.2, ay > 0.2, az > 0.2];
        let mut inner = point;
        for (side, on) in sides.iter().zip(facing) { if on { inner -= *side * 0.02; } }
        // an axis the normal does not face can still sit right on a box edge: a vertical edge on the
        // floor line reads as air one way and ground the other
        let wiggle = |on: bool| if on { [0.0f32, 0.0] } else { [-0.02f32, 0.02] };
        let mut ground_seen = false;
        for dx in wiggle(facing[0]) { for dy in wiggle(facing[1]) { for dz in wiggle(facing[2]) {
            let spot = inner + Vec3::new(dx, dy, dz);
            if !solid(spot) { continue; }
            ground_seen = true;
            if !sides.iter().zip(facing).any(|(side, on)| on && solid(spot + *side * 0.5)) { return false; }
        }}}
        return ground_seen;
    }
    let axis = if ax == dominant { Vec3::X } else if ay == dominant { Vec3::Y } else { Vec3::Z };
    let across = axis * outward.dot(axis).signum() * 0.25;
    // the point sits on a box edge more often than not, so try each side of the edge. the face is real
    // as soon as one spot has ground behind it and air in front of it
    let (u, v) = if ax == dominant { (Vec3::Y, Vec3::Z) } else if ay == dominant { (Vec3::X, Vec3::Z) } else { (Vec3::X, Vec3::Y) };
    let solid = |p: Vec3| sections.solid_point_at(p);
    let mut ground_seen = false;
    for su in [-0.02f32, 0.02] { for sv in [-0.02f32, 0.02] {
        let spot = point + u * su + v * sv;
        if !solid(spot - across) { continue; }
        ground_seen = true;
        if !solid(spot + across) { return false; }
    }}
    ground_seen
}

// below this friction a surface is slippery, from this restitution on it is bouncy
const SLIPPERY: f32 = 0.25;
const BOUNCY: f32 = 0.6;

// two surfaces meeting, [friction, restitution] each. rapier averages them, so an ice block on stone
// still gripped at 0.36 and a slime block on the ground bounced at half strength. the slippery side
// wins, and so does the bouncy one; plain materials keep the average they always had
fn mix_surfaces(a: [f32; 2], b: [f32; 2]) -> [f32; 2] {
    let slick = a[0].min(b[0]);
    let spring = a[1].max(b[1]);
    [if slick < SLIPPERY { slick } else { (a[0] + b[0]) * 0.5 },
     if spring >= BOUNCY { spring } else { (a[1] + b[1]) * 0.5 }]
}

// the surface a contact touches: a body's collider or, without one, the world block under the point
fn contact_surfaces(context: &ContactModificationContext, sections: &SectionStore) -> Option<[f32; 2]> {
    let side = |handle: ColliderHandle| context.colliders.get(handle).map(|c| [c.friction(), c.restitution()]);
    let terrain = |outward: Vec3| -> [f32; 2] {
        let Some(first) = context.solver_contacts.first() else {
            return [sections::TERRAIN_FRICTION, sections::TERRAIN_RESTITUTION];
        };
        let p = (first.anchor1 + first.anchor2) * 0.5 - outward * 0.05;
        sections.material_at(p.x.floor() as i32, p.y.floor() as i32, p.z.floor() as i32)
            .unwrap_or([sections::TERRAIN_FRICTION, sections::TERRAIN_RESTITUTION])
    };
    match (context.rigid_body1, context.rigid_body2) {
        (Some(_), Some(_)) => Some(mix_surfaces(side(context.collider1)?, side(context.collider2)?)),
        (None, Some(_)) => Some(mix_surfaces(terrain(*context.normal), side(context.collider2)?)),
        (Some(_), None) => Some(mix_surfaces(side(context.collider1)?, terrain(-*context.normal))),
        (None, None) => None,
    }
}

impl PhysicsHooks for AssemblyHooks<'_> {
    fn modify_solver_contacts(&self, context: &mut ContactModificationContext) {
        if let Some([friction, restitution]) = contact_surfaces(context, self.sections) {
            *context.friction = friction;
            *context.restitution = restitution;
        }
        for (wagon, other) in [(context.rigid_body1, context.rigid_body2), (context.rigid_body2, context.rigid_body1)] {
            let Some((carrier, bed)) = wagon.and_then(|h| self.rails.get(&h)) else { continue };
            if *carrier == other {
                context.solver_contacts.retain(|contact| !bed.carries((contact.anchor1 + contact.anchor2) * 0.5));
            }
        }
        let margin = [context.collider1, context.collider2].into_iter()
            .filter(|c| self.wheels.contains_key(c)).count() as f32 * WHEEL_STREET_MARGIN;
        for contact in context.solver_contacts.iter_mut() { contact.dist += margin; }
        let outward = match (context.rigid_body1, context.rigid_body2) {
            (None, Some(_)) => *context.normal,
            (Some(_), None) => -*context.normal,
            _ => return,
        };
        let sections = self.sections;
        let tyre = if context.rigid_body1.is_some() { context.collider1 } else { context.collider2 };
        if outward.y >= -0.2 {
            if let Some(support) = self.street.get(&tyre) {
                if let Some(first) = context.solver_contacts.first().copied() {
                    let mut contact = first;
                    let wheel_point = support.center - support.offset;
                    let ground_point = support.center - support.normal * (support.center - support.point).dot(support.normal);
                    if context.rigid_body1.is_none() {
                        contact.anchor1 = ground_point;
                        contact.anchor2 = wheel_point;
                        *context.normal = support.normal;
                    } else {
                        contact.anchor1 = wheel_point;
                        contact.anchor2 = ground_point;
                        *context.normal = -support.normal;
                    }
                    contact.dist = (support.center - support.point - support.offset).dot(support.normal);
                    context.solver_contacts.clear();
                    context.solver_contacts.push(contact);
                    return;
                }
            }
        }
        context.solver_contacts.retain(|contact| !inner_terrain_face(sections, (contact.anchor1 + contact.anchor2) * 0.5, outward));
        let (tyre, wheel) = if context.rigid_body1.is_some() { (context.collider1, context.rigid_body1) }
            else { (context.collider2, context.rigid_body2) };
        let (Some(wheel), Some(&radius)) = (wheel, self.wheels.get(&tyre)) else { return };
        let Some(first) = context.solver_contacts.first() else { return };
        let point = (first.anchor1 + first.anchor2) * 0.5;
        if let Some(ramp) = ledge_ramp(sections, context.bodies, wheel, radius, point, outward) {
            // the normal points from collider 1 to collider 2: terrain first means outward as is
            *context.normal = if context.rigid_body1.is_none() { ramp } else { -ramp };
            let out = Vec3::new(ramp.x, 0.0, ramp.z).normalize_or_zero();
            if let Ok(mut ramped) = self.ramped.lock() { ramped.insert(wheel, out); }
        }
    }

    fn filter_contact_pair(&self, context: &PairFilterContext) -> Option<SolverFlags> {
        let (Some(a), Some(b)) = (context.rigid_body1, context.rigid_body2)
            else { return Some(SolverFlags::COMPUTE_IMPULSES) };
        match (self.assembly.get(&a), self.assembly.get(&b)) {
            (Some(x), Some(y)) if x == y => None,   // same creation — no contact at all
            _ => Some(SolverFlags::COMPUTE_IMPULSES),
        }
    }
}

pub struct KontraKtion {
    pub id:                i64,
    pub body:              RigidBodyHandle,
    // small body: one per block, parallel to block_offsets (same index).
    // body with a hull book: the chunk colliders, NOT parallel to anything. ask `hull` first
    pub colliders:         Vec<ColliderHandle>,
    pub hull:              Option<Box<HullBook>>,
    // how far blocks reach from the body origin. walking every block for this each step costs a
    // titan a millisecond for a number that only changes when a block does
    pub reach:             Vec3,
    pub reach_dirty:       bool,
    // false only once a full search proved this hull is one connected piece. two nearby pieces need
    // that search on every edit, a mined block can widen their gap past SPLIT_GAP
    pub multi_piece:       bool,
    // motion a frozen body gets back. None = not frozen
    pub frozen_motion:     Option<(Vec3, Vec3)>,
    pub block_offsets:     Vec<[f32; 3]>,
    pub block_set:         HashSet<[i32; 3]>,
    pub break_mode:        BreakMode,
    pub pending_fragments: Vec<Fragment>,
    pub obb:               Obb,
    pub last_impact_force: f32,
    pub light_block_count: usize,
    // tagged wings/fins/balloons. hull drag comes from the whole kontra geometry in every aero mode.
    pub aero:              Vec<AeroSurface>,
    pub aero_state:        Vec<AeroPanelState>,
    pub aero_mode:         AeroMode,
    // happens to rest exactly on the world grid (detection only, body never gets moved)
    pub aligned:           bool,
    // seconds it has stood still on the grid since it last moved, see REPARK_SECONDS
    pub rest_time:         f32,
    // water displaced per block (jround key) — from KhysWeightBook buoyancy_volume. missing = 1.0
    pub buoy_volumes:      HashMap<[i32; 3], f32>,
    // the air inside the hull (SetHullAir) and how much of it water has replaced, 0..1
    pub air_cells:         Vec<[f32; 3]>,
    pub air_mouths:        Vec<[f32; 3]>,
    pub air_volume:        f32,
    pub flood:             f32,
    // a wagon on its rails does not collide with what carries the track
    pub rail_bed:          Option<Box<RailBed>>,
    // a wheel block sets its local axle here. rapier friction is one scalar in every direction, so a
    // tyre slides sideways exactly as happily as it rolls — steered wheels turn and the car ploughs
    // straight on. this is what lets it bite. (local axle, share of sideways speed killed per step,
    // already weighted by how much of this body is actually tyre)
    pub wheel_axle:        Option<(Vec3, f32)>,
    // the tyre's collider and radius (small bodies only), for the ledge ramp
    pub wheel_radius:      f32,
    pub wheel_collider:    Option<ColliderHandle>,
    // SetHeldPush — world frame, through the COM, applied every step
    pub held_force:        Vec3,
    pub held_torque:       Vec3,
    // handed to PUSHER every step
    pub pushed:            bool,
    pub buoy_scale:        f32,
    // share of blocks sitting in water, written by apply_water
    pub submerged:         f32,
    // local wind this body flies in (weather, biome, gusts), set by the game a few times a second.
    // None = the world's global wind. the air the body feels eases toward it, never jumps
    pub wind_target:       Option<Vec3>,
    pub wind_now:          Vec3,
}

// blade pitch a flat plate gets while spinning in its own plane, rad. under the 0.30 stall
const ROTOR_PITCH: f32 = 0.2;
const REPARK_SECONDS: f32 = 0.5;

// the buzz gate (rapier fork, `RigidBodyActivation::buzz_gate`): a loaded stack rocks a hair every
// step and the strict gate refused it forever, so a standing tower paid full price until touched.
// a body whose per-step drift stays under K x the strict gate and that never leaves BUZZ_REACH
// blocks of where it started rocking earns the sleep timer at half rate. a pendulum or a slow
// floater walks out of the reach and stays awake.
// KHYS_BUZZ_K=<k> / KHYS_BUZZ_REACH=<blocks> override for A/B runs, K=0 = strict gate only
fn buzz_gate() -> (f32, f32) {
    static G: std::sync::OnceLock<(f32, f32)> = std::sync::OnceLock::new();
    *G.get_or_init(|| {
        let var = |name: &str, or: f32| std::env::var(name).ok().and_then(|v| v.parse().ok()).unwrap_or(or);
        (var("KHYS_BUZZ_K", 64.0), var("KHYS_BUZZ_REACH", BUZZ_REACH))
    })
}
const BUZZ_REACH: f32 = 0.2;
// blocks of forward travel per radian of prop spin: top speed a prop can pull to is PROP_PITCH * spin
const PROP_PITCH: f32 = 0.6;

// one aerodynamic element = one tagged block. untagged blocks make NONE of these → a plain build has
// an empty aero list and the whole aero pass skips it. the craft's lift/drag is just the sum over these.
#[derive(Clone, Copy)]
pub struct AeroSurface {
    pub off:    Vec3, // local position of the block center
    pub normal: Vec3, // local "up" of the surface — kept for future per-face use
    pub area:   f32,  // m² of lifting/drag surface (1 per block)
    pub cd:     f32,  // drag coefficient
    pub cl:     f32,  // WING lift coefficient (airfoil, lift only while moving; 0 = not a wing)
    pub propeller: f32, // axial blade coefficient, independent of wing lift
    pub buoy:   f32,  // BALLOON buoyancy (mass it lifts; rises to a density-altitude; 0 = not a balloon)
    pub chunky: bool, // a full block: no face of its own, normal is local up unless it's a prop blade
}

#[derive(Clone, Copy, Default)]
pub struct AeroPanelState {
    pub alpha: f32,
    pub separation: f32,
}

impl KontraKtion {
    pub fn sync_obb(&mut self, bodies: &RigidBodySet) {
        let body = match bodies.get(self.body) { Some(b) => b, None => return };
        let t = body.translation();
        let r = body.rotation();
        let center = Vec3::new(t.x, t.y, t.z);
        if self.reach_dirty {
            let mut max = Vec3::ZERO;
            for off in &self.block_offsets {
                max.x = max.x.max(off[0].abs() + 0.5);
                max.y = max.y.max(off[1].abs() + 0.5);
                max.z = max.z.max(off[2].abs() + 0.5);
            }
            self.reach = max;
            self.reach_dirty = false;
        }
        self.obb = Obb::new(center, self.reach, *r);
    }

    pub fn fragment(&self, bodies: &RigidBodySet, force: f32) -> Vec<Fragment> {
        if self.block_offsets.is_empty() { return Vec::new(); }
        let body = match bodies.get(self.body) { Some(b) => b, None => return Vec::new() };
        let pos  = body.translation();
        let vel  = body.linvel();
        let chunk_count = ((force / 5000.0).min(8.0) as usize).max(1);
        let blocks_per_chunk = (self.block_offsets.len() / chunk_count).max(1);
        self.block_offsets.chunks(blocks_per_chunk).enumerate().map(|(i, chunk)| {
            let cx: f32 = chunk.iter().map(|b| b[0]).sum::<f32>() / chunk.len() as f32;
            let cy: f32 = chunk.iter().map(|b| b[1]).sum::<f32>() / chunk.len() as f32;
            let cz: f32 = chunk.iter().map(|b| b[2]).sum::<f32>() / chunk.len() as f32;
            let scatter = (i as f32 / chunk_count as f32) * std::f32::consts::TAU;
            Fragment {
                pos: [pos.x + cx, pos.y + cy, pos.z + cz],
                vel: [vel.x + scatter.cos() * 2.0, vel.y + 1.5, vel.z + scatter.sin() * 2.0],
                blocks: chunk.iter().map(|b| {
                    [(b[0] - cx).round() as i32, (b[1] - cy).round() as i32, (b[2] - cz).round() as i32]
                }).collect(),
            }
        }).collect()
    }
}


// diagnostics: which commands the game sends, counted and printed every 600 steps when the
// environment has KOPER_CMD_LOG. a replay that behaves unlike the game is missing one of these
fn koper_cmd_name(cmd: &PhysicsCmd) -> &'static str {
    #[allow(unreachable_patterns)]
    match cmd {
            PhysicsCmd::SpawnKontra { .. } => "SpawnKontra",
            PhysicsCmd::SpawnKontraOffsets { .. } => "SpawnKontraOffsets",
            PhysicsCmd::DestroyKontra { .. } => "DestroyKontra",
            PhysicsCmd::SetBreakMode { .. } => "SetBreakMode",
            PhysicsCmd::ApplyForce { .. } => "ApplyForce",
            PhysicsCmd::ApplyTorque { .. } => "ApplyTorque",
            PhysicsCmd::ApplyImpulse { .. } => "ApplyImpulse",
            PhysicsCmd::ApplyImpulseGroup { .. } => "ApplyImpulseGroup",
            PhysicsCmd::ApplyImpulseAtPoint { .. } => "ApplyImpulseAtPoint",
            PhysicsCmd::ApplyLocalImpulseAtPoint { .. } => "ApplyLocalImpulseAtPoint",
            PhysicsCmd::SetBlockMaterials { .. } => "SetBlockMaterials",
            PhysicsCmd::SetBlockShapes { .. } => "SetBlockShapes",
            PhysicsCmd::SetVelocity { .. } => "SetVelocity",
            PhysicsCmd::SetDamping { .. } => "SetDamping",
            PhysicsCmd::SetParked { .. } => "SetParked",
            PhysicsCmd::SetTransform { .. } => "SetTransform",
            PhysicsCmd::AddBlock { .. } => "AddBlock",
            PhysicsCmd::RemoveBlock { .. } => "RemoveBlock",
            PhysicsCmd::RemoveBlockExact { .. } => "RemoveBlockExact",
            PhysicsCmd::SetFluids { .. } => "SetFluids",
            PhysicsCmd::UploadSection { .. } => "UploadSection",
            PhysicsCmd::SetTerrainBlock { .. } => "SetTerrainBlock",
            PhysicsCmd::SelfRight { .. } => "SelfRight",
            PhysicsCmd::SetGravity { .. } => "SetGravity",
            PhysicsCmd::SetSleepAllowed { .. } => "SetSleepAllowed",
            PhysicsCmd::SetAero { .. } => "SetAero",
            PhysicsCmd::SetAeroMode { .. } => "SetAeroMode",
            PhysicsCmd::SetWind { .. } => "SetWind",
            PhysicsCmd::SetBodyWind { .. } => "SetBodyWind",
            PhysicsCmd::SetAir { .. } => "SetAir",
            PhysicsCmd::SetPropReaction(..) => "SetPropReaction",
            PhysicsCmd::CreateRevoluteJoint { .. } => "CreateRevoluteJoint",
            PhysicsCmd::CreatePrismaticJoint { .. } => "CreatePrismaticJoint",
            PhysicsCmd::CreateRopeJoint { .. } => "CreateRopeJoint",
            PhysicsCmd::JointSetBladeHandedness { .. } => "JointSetBladeHandedness",
            PhysicsCmd::JointSetTurn { .. } => "JointSetTurn",
            PhysicsCmd::JointSetMotor { .. } => "JointSetMotor",
            PhysicsCmd::JointSetMotorPosition { .. } => "JointSetMotorPosition",
            PhysicsCmd::JointSetLimits { .. } => "JointSetLimits",
            PhysicsCmd::JointClearLimits { .. } => "JointClearLimits",
            PhysicsCmd::DestroyJoint { .. } => "DestroyJoint",
            PhysicsCmd::SetBuoyancy { .. } => "SetBuoyancy",
            PhysicsCmd::SetHullAir { .. } => "SetHullAir",
            PhysicsCmd::SetWaterDensity { .. } => "SetWaterDensity",
            PhysicsCmd::UploadSectionFluids { .. } => "UploadSectionFluids",
            PhysicsCmd::SetFluidBlock { .. } => "SetFluidBlock",
            PhysicsCmd::UploadSectionMaterials { .. } => "UploadSectionMaterials",
            PhysicsCmd::SetTerrainMaterial { .. } => "SetTerrainMaterial",
            PhysicsCmd::SetHeldPush { .. } => "SetHeldPush",
            PhysicsCmd::ApplyAngularImpulse { .. } => "ApplyAngularImpulse",
            PhysicsCmd::SetGravityScale { .. } => "SetGravityScale",
            PhysicsCmd::SetBuoyancyScale { .. } => "SetBuoyancyScale",
            PhysicsCmd::SetHullMinBlocks(..) => "SetHullMinBlocks",
            PhysicsCmd::SetCellBuoyancy { .. } => "SetCellBuoyancy",
            PhysicsCmd::SetCellMaterial { .. } => "SetCellMaterial",
            PhysicsCmd::SetFrozen { .. } => "SetFrozen",
            PhysicsCmd::SetPushed { .. } => "SetPushed",
            PhysicsCmd::SetNoContact { .. } => "SetNoContact",
            PhysicsCmd::SetRailBed { .. } => "SetRailBed",
            PhysicsCmd::SetBlockMass { .. } => "SetBlockMass",
            PhysicsCmd::SpawnRagdoll { .. } => "SpawnRagdoll",
            PhysicsCmd::RagdollImpulse { .. } => "RagdollImpulse",
            PhysicsCmd::DestroyRagdoll { .. } => "DestroyRagdoll",
        _ => "?",
    }
}

static KOPER_CMD_LOG: std::sync::OnceLock<bool> = std::sync::OnceLock::new();

pub static NEXT_KONTRA_ID: std::sync::atomic::AtomicI64 = std::sync::atomic::AtomicI64::new(1);

const GROUP_TERRAIN: Group = Group::GROUP_1;
const GROUP_KONTRA:  Group = Group::GROUP_2;
const GROUP_RAGDOLL: Group = Group::GROUP_3;
// disconnected pieces only break off into their own kontra once they're this many blocks apart —
// mining one block leaves a ~1-block gap so the structure stays welded as a single body
const SPLIT_GAP: i32 = 5;
// a tyre's rolling resistance coefficient: the share of its load it loses to rolling. a real tyre is
// around 0.015; blocky ones get twice that, 0.84 m/s2 under this world's gravity of 28
const TYRE_ROLLING_RESISTANCE: f32 = 0.03;

// one live joint. axis kept for the velocity readout, kind picks which motor axis to drive
#[derive(Clone, Copy)]
struct JointRec {
    handle: ImpulseJointHandle,
    a: i64,
    b: i64,
    anchor_a: Vec3,
    anchor_b: Vec3,
    axis: Vec3,
    prismatic: bool,
    anchor_body: Option<RigidBodyHandle>,
    // revolute angle unwrapped past +-pi, tracked every step so java never has to guess the way round
    last_angle: Option<f32>,
    turned: f32,
    // Fixed blade handedness. Changing the motor direction must not re-twist its blades.
    hand: f32,
}

/// How much of a blade works in the medium around it. A joint's blade code is +-1 for air blades and
/// +-2 for water blades, the sign is the hand. Air blades lose their pull as they go under, water
/// blades only pull under water: a plane can no longer fly into a lake and out again on its props,
/// and a boat screw does nothing in the air (owner 2026-11-16).
fn blade_medium(hand: f32, wet: f32) -> f32 {
    if hand.abs() > 1.5 { wet } else { 1.0 - wet }
}

pub struct KhysWorld {
    // body size where per-block colliders give way to chunk colliders. config, see hull.rs
    pub hull_min_blocks: usize,
    pipeline:         PhysicsPipeline,
    gravity:          Vec3,
    wind:             Vec3,   // global air velocity — relative wind = body vel - this. zero by default
    params:           IntegrationParameters,
    islands:          IslandManager,
    broad_phase:      BroadPhaseBvh,
    narrow_phase:     NarrowPhase,
    // last finite transform per body — the rollback target when a solver blow-up NaNs one
    last_good:        HashMap<RigidBodyHandle, ([f32; 3], [f32; 4])>,
    cmd_counts:       HashMap<&'static str, u64>,
    slow_terrain_logged: Option<std::time::Instant>,
    // what each held body was doing when its wait for terrain began, see step
    held_motion: HashMap<RigidBodyHandle, (Vec3, Vec3)>,
    // giants parked as Fixed until their terrain arrives, with the motion they get back then
    waiting_giants: HashMap<RigidBodyHandle, (Vec3, Vec3)>,
    bodies:           RigidBodySet,
    colliders:        ColliderSet,
    impulse_joints:   ImpulseJointSet,
    multibody_joints: MultibodyJointSet,
    ccd:              CCDSolver,
    kontras:          HashMap<i64, KontraKtion>,
    fluids:           HashMap<[i32; 3], f32>,
    sections:         SectionStore,
    atmosphere_scale: f32,
    // added to every height the air density is read at. 0 in the game; a replayed scene whose floor was
    // moved to y = 0 puts its real height back here
    air_altitude_offset: f32,
    // the dimension's air (SetAir). defaults are the overworld the aero was tuned in
    air_density: f32,
    air_sea_level: f32,
    air_scale_height: f32,
    air_min_density: f32,
    // share of a propeller's drag torque that reaches its airframe through the motor (SetPropReaction)
    prop_reaction: f32,
    fast_flight:      Option<f32>,
    terrain_y_bounds: Option<(i32,i32)>,
    step_count:       u64,
    // bodies of a build that met a ledge ramp, and the step their tipping cap runs out
    ledge_tip_until:  HashMap<RigidBodyHandle, u64>,
    // pending splits from block removal — drained by Java each tick
    pending_splits: Vec<(i64, Vec<Vec<[i32; 3]>>)>,
    // real collision impacts above IMPACT_MIN_SPEED — drained by Java each tick
    pending_impacts: Vec<ImpactEvent>,
    // scratch of collect_impacts, kept between steps: this runs every step on every awake body, and
    // hashing the handles instead cost 12% of the step at 4096 bodies
    impact_scratch: ImpactScratch,
    joints:           HashMap<i64, JointRec>,
    // pairs of kontras that never touch each other, as if jointed: the wagons of one train on its rails
    no_contact:       HashSet<(i64, i64)>,
    rope_joints:      HashMap<i64, (i64, i64, ImpulseJointHandle)>,
    ragdolls:         HashMap<i64, Ragdoll>,
    // joint topology cache — rebuilding the parent/child graph every step was allocating five
    // collections 60×/s and going quadratic on joint count. bump `joint_topology_dirty` whenever
    // the joint set changes and it gets rebuilt once instead
    joint_order:      Vec<JointRec>,
    joint_children:   HashMap<i64, Vec<i64>>,
    joint_subtrees:   HashMap<i64, Vec<i64>>,
    joint_topology_dirty: bool,
    joint_scratch:    Vec<i64>,
    // rolling per-phase step cost in ms: [total, sections, fluid+aero, pipeline, joint projection,
    // post passes]. costs two Instant reads per phase, and it is the only way anyone finds out
    // WHERE a phone is losing its frame instead of guessing
    profile_acc:      [f64; 6],
    profile_samples:  u32,
    profile_out:      [f32; 6],
    // the same six numbers for the step that just ran. an average hides the one step that ate 40 ms
    profile_last:     [f32; 6],
    water_density:    f32, // displaced mass per full block of water volume — buoyancy scale
    // last KHYS_VALIDATE_ISLANDS result, so only the transition into a broken state gets logged
    islands_were_broken: bool,
    // pairs already reported by the self-contact check, so it says it once instead of 60x a second
    self_contact_seen: HashSet<(RigidBodyHandle, RigidBodyHandle)>,
    // joint records already reported as having no rapier constraint behind them
    zombie_joints_seen: HashSet<(i64, i64)>,
}

impl KhysWorld {
    pub fn new() -> Self {
        let mut params = IntegrationParameters::default();
        // soften contact push-out: a terrain rebuild resets the resting contact, and the default 10 m/s
        // correction would punt a resting kontra up → it bobs / on a block-break it launched. 4 still
        // recovers real penetration fast, just doesn't fling.
        params.normalized_max_corrective_velocity = 4.0;
        // the same for bearings and slides. a bearing in the world holding a body jammed against the
        // ground asked for up to 1000 rad/s, the ground answered it, and the body left at thousands of
        // blocks/s. between two moving bodies the cap is loose: a loaded suspension arm needs 8 rad/s to
        // hold its shape
        params.static_max_joint_corrective_velocity = [4.0, 10.0];
        params.max_joint_corrective_velocity = [20.0, 30.0];
        // rapier 0.35 caps every body at 400 b/s and 45 degrees a step. fast flight runs at 1000 b/s
        // and propellers spin way past that; clamp_runaway_bodies is the cap khysics answers to
        params.normalized_max_linear_velocity = f32::MAX;
        // joints are swept this many times a pass, contacts once: see `solve_pass`. the override is
        // for benches only
        params.num_joint_sweeps = std::env::var("KOPER_JOINT_SWEEPS").ok()
            .and_then(|v| v.parse().ok()).unwrap_or(JOINT_SWEEPS);

        let bodies = RigidBodySet::new();
        Self {
            hull_min_blocks:    hull::HULL_MIN_BLOCKS,
            pipeline:           PhysicsPipeline::new(),
            gravity:            Vec3::new(0.0, -28.0, 0.0),
            wind:               Vec3::ZERO,
            params,
            islands:            IslandManager::new(),
            broad_phase:        BroadPhaseBvh::default(),
            narrow_phase:       NarrowPhase::new(),
            last_good:          HashMap::new(),
            cmd_counts:         HashMap::new(),
            slow_terrain_logged: None,
            held_motion: HashMap::new(),
            waiting_giants: HashMap::new(),
            joint_order:        Vec::new(),
            joint_children:     HashMap::new(),
            joint_subtrees:     HashMap::new(),
            joint_topology_dirty: true,
            joint_scratch:      Vec::new(),
            profile_acc:        [0.0; 6],
            profile_samples:    0,
            profile_out:        [0.0; 6],
            profile_last:       [0.0; 6],
            bodies,
            colliders:          ColliderSet::new(),
            impulse_joints:     ImpulseJointSet::new(),
            multibody_joints:   MultibodyJointSet::new(),
            ccd:                CCDSolver::new(),
            kontras:            HashMap::new(),
            fluids:             HashMap::new(),
            sections:           SectionStore::new(),
            atmosphere_scale: 1.0,
            air_altitude_offset: 0.0,
            air_density: 1.0,
            air_sea_level: 64.0,
            air_scale_height: 180.0,
            air_min_density: 0.001,
            prop_reaction: 1.0,
            fast_flight:        None,
            terrain_y_bounds:  None,
            step_count:         0,
            ledge_tip_until:    HashMap::new(),
            pending_splits:     Vec::new(),
            pending_impacts:    Vec::new(),
            impact_scratch:     ImpactScratch::default(),
            joints:             HashMap::new(),
            no_contact:         HashSet::new(),
            rope_joints:        HashMap::new(),
            ragdolls:           HashMap::new(),
            water_density:      1.0,
            islands_were_broken: false,
            self_contact_seen:   HashSet::new(),
            zombie_joints_seen:  HashSet::new(),
        }
    }

    pub fn process_cmd(&mut self, cmd: PhysicsCmd) {
        if *KOPER_CMD_LOG.get_or_init(|| std::env::var("KOPER_CMD_LOG").is_ok()) {
            *self.cmd_counts.entry(koper_cmd_name(&cmd)).or_insert(0) += 1;
        }
        match cmd {
            PhysicsCmd::SpawnKontra { id, positions, masses, light_count, spawn_pos } => {
                self.spawn_kontraktion_with_id(id, &positions, &masses, light_count, spawn_pos);
            }
            PhysicsCmd::SpawnKontraOffsets { id, offsets, masses, light_count, spawn_pos } => {
                self.spawn_kontraktion_from_offsets(id, offsets, &masses, light_count, spawn_pos);
            }
            PhysicsCmd::DestroyKontra(id)             => self.destroy_contraption(id),
            PhysicsCmd::SetBreakMode { id, mode }     => self.set_break_mode(id, mode),
            PhysicsCmd::ApplyForce { id, f }          => self.apply_force(id, f),
            PhysicsCmd::ApplyTorque { id, t }         => self.apply_torque(id, t),
            PhysicsCmd::ApplyImpulse { id, imp }      => self.apply_impulse(id, imp),
            PhysicsCmd::ApplyImpulseGroup { id, imp } => self.apply_impulse_group(id, imp),
            PhysicsCmd::ApplyImpulseAtPoint { id, imp, point } => self.apply_impulse_at_point(id, imp, point),
            PhysicsCmd::ApplyLocalImpulseAtPoint { id, imp, point } => self.apply_local_impulse_at_point(id, imp, point),
            PhysicsCmd::SetBlockMaterials { id, materials } => self.set_block_materials(id, &materials),
            PhysicsCmd::SetBlockShapes { id, shapes } => self.set_block_shapes(id, &shapes),
            PhysicsCmd::SetVelocity { id, v }         => self.set_velocity(id, v),
            PhysicsCmd::SetAngularVelocity { id, v } => {
                if let Some(k)=self.kontras.get(&id) { if let Some(b)=self.bodies.get_mut(k.body) {
                    let w=Vec3::from(v); if w.is_finite() { b.set_angvel(w,true); }
                }}
            },
            PhysicsCmd::Fence(reply) => { let _=reply.send(self.build_snapshot()); },
            PhysicsCmd::SetAtmosphere { drag } => {
                if drag.is_finite() && drag>=0.0 {
                    self.atmosphere_scale=(drag/0.01).min(1.0e6);
                    for k in self.kontras.values() { if let Some(b)=self.bodies.get_mut(k.body) {
                        let (linear,angular)=match k.aero_mode {
                            AeroMode::Low => (0.70,1.0), AeroMode::Correct => (0.06,0.12), AeroMode::Extreme => (0.02,0.05),
                        };
                        b.set_linear_damping(linear*self.atmosphere_scale);
                        b.set_angular_damping(angular*self.atmosphere_scale);
                    }}
                }
            },
            PhysicsCmd::SetFlightPolicy { enabled, max_speed, min_section_y, max_section_y } => {
                self.terrain_y_bounds=if min_section_y<=max_section_y {Some((min_section_y,max_section_y))} else {None};
                self.fast_flight=if enabled && max_speed.is_finite() && max_speed>0.0 && max_speed<=10000.0 {Some(max_speed)} else {None};
            },
            PhysicsCmd::SetDamping { id, linear, angular } => self.set_damping(id, linear, angular),
            PhysicsCmd::SetParked { id, parked } => self.set_parked(id, parked),
            PhysicsCmd::SetTransform { id, pos, rot } => self.set_transform(id, pos, rot),
            PhysicsCmd::AddBlock { id, offset, mass } => { self.add_block_at_local_offset(id, offset, mass); }
            PhysicsCmd::RemoveBlock { id, local }   => { self.remove_block_at_local_offset(id, local); }
            PhysicsCmd::RemoveBlockExact { id, offset } => { self.remove_block_at_exact_offset(id, offset); }
            PhysicsCmd::SetFluids(data)             => self.set_fluids_raw(&data),
            PhysicsCmd::UploadSection { pos, bits, shapes } => {
                self.sections.upload_shaped(pos, bits, shapes, self.step_count);
            }
            PhysicsCmd::SetTerrainBlock { pos, solid, boxes } => {
                self.sections.set_block_shaped(pos[0], pos[1], pos[2], solid, boxes);
            }
            PhysicsCmd::SetGravity { gx, gy, gz } => self.set_gravity(gx, gy, gz),
            PhysicsCmd::SetSleepAllowed { id, allowed } => self.set_sleep_allowed(id, allowed),
            PhysicsCmd::SetAero { id, surfaces } => {
                if let Some(k) = self.kontras.get_mut(&id) {
                    k.aero = surfaces;
                    k.aero_state.clear();
                }
            }
            PhysicsCmd::SetAeroMode { id, mode } => {
                if let Some(k) = self.kontras.get_mut(&id) {
                    k.aero_mode = mode;
                    if mode != AeroMode::Extreme { k.aero_state.clear(); }
                    if let Some(b) = self.bodies.get_mut(k.body) {
                        let (linear, angular) = match mode {
                            AeroMode::Low => (0.70, 1.0),
                            AeroMode::Correct => (0.06, 0.12),
                            AeroMode::Extreme => (0.02, 0.05),
                        };
                        b.set_linear_damping(linear*self.atmosphere_scale);
                        b.set_angular_damping(angular*self.atmosphere_scale);
                        b.wake_up(true);
                    }
                }
            }
            PhysicsCmd::SetWind { v } => { let v = Vec3::from(v); if v.is_finite() { self.wind = v; } }
            PhysicsCmd::SetBodyWind { id, v } => {
                if let Some(k) = self.kontras.get_mut(&id) {
                    let v = Vec3::from(v);
                    if v.is_finite() {
                        // a body that had no wind of its own starts from the one it was flying in
                        if k.wind_target.is_none() { k.wind_now = self.wind; }
                        // a resting body sleeps through aero, so a real change of its wind wakes it.
                        // the slurry of tiny gusts does not, or nothing in the open would ever sleep
                        let before = k.wind_target.unwrap_or(self.wind);
                        if (v - before).length() > 0.5 {
                            if let Some(b) = self.bodies.get_mut(k.body) { b.wake_up(true); }
                        }
                        k.wind_target = Some(v);
                    } else {
                        k.wind_target = None;
                    }
                }
            }
            PhysicsCmd::SetPropReaction(share) => {
                if share.is_finite() && (0.0..=1.0).contains(&share) { self.prop_reaction = share; }
            }
            PhysicsCmd::SetAir { density, sea_level, scale_height, min_density } => {
                if density.is_finite() && density >= 0.0 && sea_level.is_finite()
                    && scale_height.is_finite() && scale_height > 0.0
                    && min_density.is_finite() && min_density >= 0.0 {
                    self.air_density = density;
                    self.air_sea_level = sea_level;
                    self.air_scale_height = scale_height;
                    self.air_min_density = min_density;
                }
            }
            PhysicsCmd::CreateRevoluteJoint { joint_id, a, b, anchor_a, anchor_b, axis } => {
                self.create_joint(joint_id, a, b, anchor_a, anchor_b, axis, false);
            }
            PhysicsCmd::CreatePrismaticJoint { joint_id, a, b, anchor_a, anchor_b, axis } => {
                self.create_joint(joint_id, a, b, anchor_a, anchor_b, axis, true);
            }
            PhysicsCmd::JointSetBladeHandedness { joint_id, hand } => {
                // +-1 air blades, +-2 water blades; the sign is the blade hand (see blade_medium)
                if ![1.0, -1.0, 2.0, -2.0].contains(&hand) { return; }
                if let Some(rec) = self.joints.get_mut(&joint_id) {
                    if rec.prismatic { return; }
                    rec.hand = hand;
                }
                self.wake_joint(joint_id);
            }
            PhysicsCmd::JointSetTurn { joint_id, turn } => {
                if !turn.iter().all(|v| v.is_finite()) { return; }
                let q = Quat::from_xyzw(turn[0], turn[1], turn[2], turn[3]);
                if q.length_squared() < 1.0e-8 { return; }
                let q = q.normalize();
                let Some(rec) = self.joints.get(&joint_id) else { return };
                let handle = rec.handle;
                if let Some(joint) = self.impulse_joints.get_mut(handle, true) {
                    let frame1 = joint.data.local_frame1.rotation;
                    joint.data.local_frame2.rotation = (q * frame1).normalize();
                }
                self.wake_joint(joint_id);
            }
            PhysicsCmd::JointSetMotor { joint_id, target_vel, max_force } => {
                if !target_vel.is_finite() || !max_force.is_finite() || max_force < 0.0 {
                    return;
                }
                if let Some(rec) = self.joints.get_mut(&joint_id) {
                    if let Some(j) = self.impulse_joints.get_mut(rec.handle, true) {
                        let axis = if rec.prismatic { JointAxis::LinX } else { JointAxis::AngX };
                        // damping IS the motor's torque per unit of speed error — hardcoding 1.0 meant a
                        // wheel 16 rad/s off target asked for 16 Nm while max_force said it could have
                        // 26000. the cap was decoration and every motor crawled. tie it to max_force so
                        // the motor saturates its allowance past 1 rad/s of error and eases off near the
                        // target instead of chattering across it.
                        j.data.set_motor_velocity(axis, target_vel, max_force.max(1.0));
                        let spinner = if rec.b == 0 { rec.a } else { rec.b };
                        let rotor = !rec.prismatic && self.kontras.get(&spinner).is_some_and(|k|
                            k.wheel_axle.is_none() && k.aero.iter().any(|s| s.propeller > 0.0));
                        j.data.set_motor_model(axis, if rotor { MotorModel::ForceBased } else { MotorModel::AccelerationBased });
                        j.data.set_motor_max_force(axis, max_force);
                    }
                }
                self.wake_joint(joint_id);
            }
            PhysicsCmd::JointSetMotorPosition {
                joint_id, target_pos, stiffness, damping, max_force, force_based
            } => {
                if !target_pos.is_finite() || !stiffness.is_finite()
                    || !damping.is_finite() || !max_force.is_finite()
                    || stiffness < 0.0 || damping < 0.0 || max_force < 0.0 {
                    return;
                }
                if let Some(rec) = self.joints.get(&joint_id) {
                    if let Some(j) = self.impulse_joints.get_mut(rec.handle, true) {
                        let axis = if rec.prismatic { JointAxis::LinX } else { JointAxis::AngX };
                        j.data.set_motor_model(axis, if force_based {
                            MotorModel::ForceBased
                        } else {
                            MotorModel::AccelerationBased
                        });
                        j.data.set_motor_position(axis, target_pos, stiffness, damping);
                        j.data.set_motor_max_force(axis, max_force);
                    }
                }
                self.wake_joint(joint_id);
            }
            PhysicsCmd::JointSetLimits { joint_id, min, max } => {
                if !min.is_finite() || !max.is_finite() || min > max {
                    return;
                }
                if let Some(rec) = self.joints.get(&joint_id) {
                    if let Some(j) = self.impulse_joints.get_mut(rec.handle, true) {
                        let axis = if rec.prismatic { JointAxis::LinX } else { JointAxis::AngX };
                        j.data.set_limits(axis, [min, max]);
                    }
                }
            }
            PhysicsCmd::JointClearLimits { joint_id } => {
                if let Some(rec) = self.joints.get(&joint_id) {
                    if let Some(j) = self.impulse_joints.get_mut(rec.handle, true) {
                        let axis = if rec.prismatic { JointAxis::LinX } else { JointAxis::AngX };
                        j.data.limit_axes.remove(axis.into());
                        j.data.limits[axis as usize].impulse = 0.0;
                    }
                }
            }
            PhysicsCmd::CreateRopeJoint { joint_id, a, b, anchor_a, anchor_b, length } => {
                if a == b || !length.is_finite() || length <= 0.0 { return; }
                let (Some(a_body), Some(b_body)) = (self.kontras.get(&a), self.kontras.get(&b)) else { return };
                let rope = RopeJointBuilder::new(length)
                    .local_anchor1(Vec3::from(anchor_a))
                    .local_anchor2(Vec3::from(anchor_b))
                    .contacts_enabled(true)
                    .build();
                let handle = self.impulse_joints.insert(a_body.body, b_body.body, rope, true);
                self.rope_joints.insert(joint_id, (a, b, handle));
            }
            PhysicsCmd::DestroyJoint(joint_id) => {
                self.destroy_joint(joint_id);
            }
            PhysicsCmd::SetBuoyancy { id, entries } => {
                if let Some(k) = self.kontras.get_mut(&id) {
                    k.buoy_volumes = entries.into_iter().collect();
                    if let Some(book) = k.hull.as_mut() { book.forget_samples(); }
                }
            }
            PhysicsCmd::SetHullAir { id, volume, cells, mouths } => {
                if let Some(k) = self.kontras.get_mut(&id) {
                    k.air_volume = if volume.is_finite() { volume.max(0.0) } else { 1.0 };
                    // a hull with no way in left cannot hold water it took on through one
                    if mouths.is_empty() || cells.is_empty() { k.flood = 0.0; }
                    k.air_cells = cells;
                    k.air_mouths = mouths;
                }
            }
            PhysicsCmd::SetWaterDensity(d) => self.water_density = d.max(0.0),
            PhysicsCmd::SetCellBuoyancy { id, offset, volume } => {
                if let Some(k) = self.kontras.get_mut(&id) {
                    k.buoy_volumes.insert([jround(offset[0]), jround(offset[1]), jround(offset[2])], volume);
                    if let Some(book) = k.hull.as_mut() { book.forget_samples(); }
                }
            }
            PhysicsCmd::SetHullMinBlocks(blocks) => {
                self.hull_min_blocks = if blocks <= 0 { usize::MAX } else { blocks as usize };
            }
            PhysicsCmd::SetFrozen { id, frozen } => self.set_frozen(id, frozen),
            PhysicsCmd::SetCellMaterial { id, material, shapes } => self.set_cell_material(id, &material, &shapes),
            PhysicsCmd::UploadSectionFluids { pos, bits } => {
                if self.sections.upload_fluids(pos, bits) { self.wake_bodies_near_section(pos); }
            }
            PhysicsCmd::UploadSectionMaterials { pos, materials } => self.sections.upload_materials(pos, materials),
            PhysicsCmd::SetTerrainMaterial { pos, material } => self.sections.set_material(pos[0], pos[1], pos[2], material),
            PhysicsCmd::SetFluidBlock { pos, fluid } => {
                if self.sections.set_fluid(pos[0], pos[1], pos[2], fluid) {
                    let sec = [sections::sec_coord(pos[0]), sections::sec_coord(pos[1]), sections::sec_coord(pos[2])];
                    self.wake_bodies_near_section(sec);
                }
            }
            PhysicsCmd::SetHeldPush { id, force, torque } => {
                let (f, t) = (Vec3::from(force), Vec3::from(torque));
                if !f.is_finite() || !t.is_finite() { return; }
                if let Some(k) = self.kontras.get_mut(&id) {
                    k.held_force = f;
                    k.held_torque = t;
                    // a sleeping body never reads its forces, so a new push has to wake it
                    if f != Vec3::ZERO || t != Vec3::ZERO {
                        if let Some(b) = self.bodies.get_mut(k.body) { b.wake_up(true); }
                    }
                }
            }
            PhysicsCmd::ApplyAngularImpulse { id, imp } => {
                let imp = Vec3::from(imp);
                if !imp.is_finite() { return; }
                if let Some(k) = self.kontras.get(&id) {
                    if let Some(b) = self.bodies.get_mut(k.body) { b.apply_torque_impulse(imp, true); }
                }
            }
            PhysicsCmd::SetGravityScale { id, scale } => {
                if !scale.is_finite() { return; }
                if let Some(k) = self.kontras.get(&id) {
                    if let Some(b) = self.bodies.get_mut(k.body) { b.set_gravity_scale(scale, true); }
                }
            }
            PhysicsCmd::SetBuoyancyScale { id, scale } => {
                if !scale.is_finite() { return; }
                if let Some(k) = self.kontras.get_mut(&id) { k.buoy_scale = scale.max(0.0); }
            }
            PhysicsCmd::SetPushed { id, on } => {
                if let Some(k) = self.kontras.get_mut(&id) { k.pushed = on; }
            }
            PhysicsCmd::SetNoContact { a, b, on } => {
                let pair = (a.min(b), a.max(b));
                if on { self.no_contact.insert(pair); } else { self.no_contact.remove(&pair); }
                self.no_contact.retain(|(x, y)| self.kontras.contains_key(x) && self.kontras.contains_key(y));
            }
            PhysicsCmd::SetRailBed { id, deck, up, points } => {
                if let Some(k) = self.kontras.get_mut(&id) {
                    k.rail_bed = if points.len() < 2 { None }
                        else { Some(Box::new(RailBed { deck, up, points: points.into_iter().map(Vec3::from).collect() })) };
                }
            }
            PhysicsCmd::SetBlockMass { id, offset, mass } => {
                self.set_block_mass(id, offset, mass);
            }
            PhysicsCmd::SpawnRagdoll { id, bones, joints, vel, spin, center } => self.spawn_ragdoll(id, &bones, &joints, vel, spin, center),
            PhysicsCmd::RagdollImpulse { id, vel, spin, center } => self.ragdoll_impulse(id, vel, spin, center),
            PhysicsCmd::DestroyRagdoll { id } => self.destroy_ragdoll(id),
            PhysicsCmd::SelfRight { id } => {
                if let Some(k) = self.kontras.get(&id) {
                    if let Some(b) = self.bodies.get_mut(k.body) {
                        let mass = b.mass();
                        let r = b.rotation();
                        // rotate world Y by body quaternion to get body's current up vector
                        let q = Quat::from_xyzw(r.x, r.y, r.z, r.w);
                        let body_up = q * Vec3::new(0.0, 1.0, 0.0);
                        // cross product gives torque axis that rotates body_up toward world up
                        let world_up = Vec3::new(0.0, 1.0, 0.0);
                        let correction = body_up.cross(world_up);
                        b.wake_up(true);
                        b.apply_torque_impulse(correction * mass * 8.0, true);
                        b.apply_impulse(Vec3::new(0.0, mass * 3.0, 0.0), true);
                    }
                }
            }
        }
    }

    pub fn step(&mut self, dt: f32) -> Vec<(i64, Vec<Fragment>)> {
        self.step_count += 1;
        if self.step_count % 600 == 0 && !self.cmd_counts.is_empty() {
            let mut counts: Vec<_> = self.cmd_counts.drain().collect();
            counts.sort_by(|a, b| b.1.cmp(&a.1));
            eprintln!("[KhysCmds] last 600 steps: {:?}", counts);
        }
        let t_start = std::time::Instant::now();

        // re-mesh only the sections that changed — the rest keep their live contacts
        let (rebuilt, boxes) = self.sections.rebuild_dirty(
            &mut self.colliders, &mut self.islands, &mut self.bodies,
            InteractionGroups::new(GROUP_TERRAIN, GROUP_KONTRA | GROUP_RAGDOLL, InteractionTestMode::And));
        let t_rebuild = t_start.elapsed();
        let hulls: Vec<i64> = self.kontras.iter()
            .filter(|(_, k)| k.hull.as_ref().is_some_and(|h| !h.dirty.is_empty())).map(|(id, _)| *id).collect();
        let hull_chunks: usize = hulls.iter().filter_map(|id| self.kontras[id].hull.as_ref()).map(|h| h.dirty.len()).sum();
        let hull_count = hulls.len();
        for id in hulls { self.flush_hull(id); }
        let t_hulls = t_start.elapsed();
        // Topology/spawn bounds must be current BEFORE the first readiness check.
        for k in self.kontras.values_mut() { k.sync_obb(&self.bodies); }
        let t_obb = t_start.elapsed();
        // want-list housekeeping at 10Hz is plenty
        let mut wanted_count = 0;
        if self.fast_flight.is_some() || self.step_count % 6 == 0 {
            let wanted = self.wanted_sections();
            wanted_count = wanted.len();
            self.sections.update_wanted(&wanted, self.step_count,
                &mut self.colliders, &mut self.islands, &mut self.bodies);
        }

        let t_sections = t_start.elapsed();
        // the MechanikaCraft server (owner 2026-12-11) spent 3 s a step in this stage with 52 bodies and
        // no player, and nothing said which part. a slow one is written down, at most once a second
        if t_sections.as_secs_f64() > 0.05 && self.slow_terrain_logged.map_or(true, |t| t.elapsed().as_secs() >= 1) {
            self.slow_terrain_logged = Some(std::time::Instant::now());
            let ms = |d: std::time::Duration| d.as_secs_f64() * 1000.0;
            let (held, missing) = self.sections.count();
            let fastest = self.kontras.iter().filter_map(|(id, k)| self.bodies.get(k.body).map(|b| (*id, b)))
                .map(|(id, b)| (id, b.linvel().length(), b.translation()))
                .max_by(|a, b| a.1.total_cmp(&b.1));
            slow_terrain_log(format_args!(
                "step {} terrain stage {:.1} ms: section remesh {:.1} ({} sections, {} boxes), hull flush {:.1} ({} bodies, {} chunks), \
                 obb {:.1}, wanted {:.1} ({} wanted, {} held, {} missing, fast flight {}), {} bodies, {} colliders, fastest {:?}",
                self.step_count, ms(t_sections), ms(t_rebuild), rebuilt, boxes, ms(t_hulls) - ms(t_rebuild), hull_count, hull_chunks,
                ms(t_obb) - ms(t_hulls), ms(t_sections) - ms(t_obb), wanted_count, held, missing, self.fast_flight.is_some(),
                self.kontras.len(), self.colliders.len(), fastest));
        }
        self.params.dt = dt;
        self.apply_water(dt);
        self.apply_aero(dt);
        self.apply_pushes(dt);
        let t_fluid = t_start.elapsed();
        let mut held = self.hold_unprepared_flight(dt);
        held.extend(self.hold_ragdolls_without_terrain(dt));
        self.hold_giants_without_terrain();
        // a held body waits with the motion it had when the wait began. the server (owner 2026-12-11) had a plane
        // held for minutes while its parts' velocity crept up to the 10000 b/s cap; once let go it was thrown off
        let mut still_held = HashMap::new();
        for entry in held.iter_mut() {
            let kept = *self.held_motion.get(&entry.0).unwrap_or(&(entry.1, entry.2));
            entry.1 = kept.0; entry.2 = kept.1;
            still_held.insert(entry.0, kept);
        }
        self.held_motion = still_held;
        let assembly = self.assemblies();
        self.snapshot_awake_velocities();
        let wheels: HashMap<ColliderHandle, f32> = self.kontras.values()
            .filter_map(|k| k.wheel_collider.map(|tyre| (tyre, k.wheel_radius)))
            .collect();
        let street: HashMap<ColliderHandle, WheelStreetSupport> = wheels.iter().filter_map(|(handle, radius)| {
            let collider = self.colliders.get(*handle)?;
            let body = self.bodies.get(collider.parent()?)?;
            let pose = body.position() * *collider.position_wrt_parent()?;
            let axle = pose.rotation * Vec3::Y;
            wheel_street_support(&self.sections, pose.translation, axle, *radius).map(|support| (*handle, support))
        }).collect();
        let ramped = std::sync::Mutex::new(HashMap::new());
        let rails: HashMap<RigidBodyHandle, (Option<RigidBodyHandle>, &RailBed)> = self.kontras.values()
            .filter_map(|k| {
                let bed = k.rail_bed.as_deref()?;
                let carrier = if bed.deck == 0 { None } else { Some(self.kontras.get(&bed.deck)?.body) };
                Some((k.body, (carrier, bed)))
            }).collect();
        let hooks = AssemblyHooks { assembly: &assembly, sections: &self.sections, wheels: &wheels, street: &street, ramped: &ramped, rails: &rails };
        let hinged = self.hinged_before_step();
        self.pipeline.step(
            self.gravity, &self.params,
            &mut self.islands, &mut self.broad_phase, &mut self.narrow_phase,
            &mut self.bodies, &mut self.colliders,
            &mut self.impulse_joints, &mut self.multibody_joints,
            &mut self.ccd, &hooks, &(),
        );
        self.hold_flung_hinges(hinged);
        self.collect_impacts();
        // a build that met a ledge ramp climbs it, it does not take off from it
        let ramped = ramped.into_inner().unwrap_or_default();
        if !ramped.is_empty() {
            let groups: HashSet<u32> = ramped.keys().filter_map(|h| assembly.get(h).copied()).collect();
            for (handle, body) in self.bodies.iter_mut() {
                let mine = ramped.contains_key(&handle) || assembly.get(&handle).is_some_and(|g| groups.contains(g));
                if !mine { continue; }
                self.ledge_tip_until.insert(handle, self.step_count + LEDGE_TIP_STEPS);
                let mut v = body.linvel();
                // the ramp bounced the tyre back off the face at 2 to 3 blocks/s, ledge_ramp then took it for
                // backing away and dropped the ramp, and a rear wheel fell back against the wall 8 times in a
                // row while the front ones were already up (2026-12-06, aCarDrivesUpAStepAndAHill)
                if let Some(out) = ramped.get(&handle) {
                    let away = v.dot(*out);
                    if away > 0.0 { v -= *out * away; }
                }
                if v.y > LEDGE_CLIMB_SPEED { v.y = LEDGE_CLIMB_SPEED; }
                if v != body.linvel() { body.set_linvel(v, true); }
            }
        }
        // the tipping cap holds on the ramp and for a moment after: the kick reaches the chassis through the
        // wheel joints over the next steps, and with the cap on ramp steps only the car still reared to
        // 4.9 rad/s two steps after the last ramp contact (2026-12-06)
        if !self.ledge_tip_until.is_empty() {
            let now = self.step_count;
            self.ledge_tip_until.retain(|_, until| *until >= now);
            if std::env::var_os("KOPERLIB_NO_LEDGE_TIP").is_none() {
                let wheel_bodies: HashSet<RigidBodyHandle> = self.kontras.values()
                    .filter(|k| k.wheel_collider.is_some()).map(|k| k.body).collect();
                for handle in self.ledge_tip_until.keys() {
                    if wheel_bodies.contains(handle) { continue; }
                    let Some(body) = self.bodies.get_mut(*handle) else { continue };
                    let w = body.angvel();
                    let tip = Vec3::new(w.x, 0.0, w.z);
                    let spin = tip.length();
                    if spin > LEDGE_TIP_SPIN {
                        let kept = tip * (LEDGE_TIP_SPIN / spin);
                        body.set_angvel(Vec3::new(kept.x, w.y, kept.z), true);
                    }
                }
            }
        }
        for (h,v,w) in held {
            if let Some(b)=self.bodies.get_mut(h) {
                b.set_body_type(RigidBodyType::Dynamic,true);
                b.set_linvel(v,true); b.set_angvel(w,true);
            }
        }
        let t_pipeline = t_start.elapsed();
        self.koper_unwrap_joints();
        if !self.pipeline.quarantine().is_empty() {
            khys_log(format_args!("QUARANTINE step {} bodies {:?} colliders {:?}", self.step_count,
                self.pipeline.quarantine().bodies(), self.pipeline.quarantine().colliders()));
        }
        if self.step_count % 60 == 0 && std::env::var_os("KOPER_STEER_TRACE").is_some() {
            for id in [35, 36] {
                let Some(rec) = self.joints.get(&id) else { continue };
                let Some(j) = self.impulse_joints.get(rec.handle) else { continue };
                let a = &self.bodies[j.body1()];
                let b = &self.bodies[j.body2()];
                khys_log(format_args!("JOINT LIVE step {} id {} bodies {}/{} enabled {}/{}/{} type {:?}/{:?} motor {:?} limits {:?}", self.step_count, id, rec.a, rec.b, a.is_enabled(), b.is_enabled(), j.data.is_enabled(), a.body_type(), b.body_type(), j.data.motors[JointAxis::AngX as usize], j.data.limits[JointAxis::AngX as usize]));
            }
        }
        if KHYS_VALIDATE_ISLANDS {
            // Two parts of ONE creation must never touch: a bearing and its flush-mounted head share
            // a cell, so a single contact between them is a full block of penetration and the solver
            // shoves them apart with everything it has. The joint pulls back, they settle a metre
            // apart still "connected", and the projection pass then teleports the pair to hide it.
            // filter_contact_pair is supposed to make this impossible — prove whether it holds.
            for pair in self.narrow_phase.contact_pairs() {
                if !pair.has_any_active_contact() { continue; }
                let (Some(p1), Some(p2)) = (
                    self.colliders.get(pair.collider1).and_then(|c| c.parent()),
                    self.colliders.get(pair.collider2).and_then(|c| c.parent())) else { continue };
                let (Some(x), Some(y)) = (assembly.get(&p1), assembly.get(&p2))
                    else { continue };
                if x != y { continue; }
                let name = |h| self.kontras.iter().find(|(_, k)| k.body == h).map(|(id, _)| *id);
                if self.self_contact_seen.insert((p1, p2)) {
                    khys_log(format_args!(
                        "SELF-CONTACT LEAK: kontras {:?} and {:?} are one creation but are pushing \
                         each other apart — the contact filter did not hold",
                        name(p1), name(p2)));
                }
            }
            let problems = self.islands.island_state_problems(&self.bodies);
            // only the transition into a broken state is interesting — it repeats every step after
            if !problems.is_empty() && !self.islands_were_broken {
                khys_log(format_args!(
                    "step {}: island bookkeeping went inconsistent ({} problems)",
                    self.step_count, problems.len()));
                for problem in &problems { khys_log(format_args!("    {problem}")); }
            }
            self.islands_were_broken = !problems.is_empty();
        }
        self.project_joint_hierarchy();
        let t_project = t_start.elapsed();
        // This Rapier fork says user forces clear after step, but never actually clears them. Without
        // this every aero/helm force becomes permanent and stacks forever: hover, shake, free energy.
        // kontras only — they are the only bodies anything pushes, and `bodies.iter_mut()` flags the
        // WHOLE set as user-modified every step, which the next step then walks for nothing
        let kontra_bodies: Vec<RigidBodyHandle> = self.kontras.values().map(|k| k.body).collect();
        for handle in &kontra_bodies {
            if let Some(body) = self.bodies.get_mut(*handle) {
                body.reset_forces(false);
                body.reset_torques(false);
            }
        }
        self.apply_wheel_grip();
        self.rescue_nan_bodies();
        self.clamp_runaway_bodies();
        self.anti_clip();
        self.detect_grid_rest(dt);
        let t_end = t_start.elapsed();
        let ms = |d: std::time::Duration| d.as_secs_f64() * 1000.0;
        let last = [ms(t_end), ms(t_sections), ms(t_fluid) - ms(t_sections), ms(t_pipeline) - ms(t_fluid),
            ms(t_project) - ms(t_pipeline), ms(t_end) - ms(t_project)];
        for i in 0..6 {
            self.profile_acc[i] += last[i];
            self.profile_last[i] = last[i] as f32;
        }
        self.profile_samples += 1;
        if self.profile_samples >= 60 {
            for i in 0..6 {
                self.profile_out[i] = (self.profile_acc[i] / self.profile_samples as f64) as f32;
                self.profile_acc[i] = 0.0;
            }
            self.profile_samples = 0;
        }

        // ── debug dump to run/koperlib_khys.log (~3×/s per kontra) — see KHYS_DEBUG ──
        if KHYS_DEBUG {
            use std::sync::atomic::{AtomicU64, Ordering};
            static TICK: AtomicU64 = AtomicU64::new(0);
            let n = TICK.fetch_add(1, Ordering::Relaxed);
            if n % 20 == 0 {
                for (id, k) in &self.kontras {
                    if let Some(b) = self.bodies.get(k.body) {
                        let t = b.translation(); let v = b.linvel(); let a = b.angvel();
                        khys_log(format_args!(
                            "t={} k{} y={:.3} vy={:+.3} |v|={:.2} v=({:+.2},{:+.2},{:+.2}) |w|={:.2} sleep={} aero={} mass={:.2}",
                            n, id, t.y, v.y,
                            (v.x*v.x+v.y*v.y+v.z*v.z).sqrt(), v.x, v.y, v.z,
                            (a.x*a.x+a.y*a.y+a.z*a.z).sqrt(),
                            b.is_sleeping(), k.aero.len(), b.mass()));
                    }
                }
            }
        }

        let ids: Vec<i64> = self.kontras.keys().cloned().collect();

        for id in &ids {
            let k = match self.kontras.get_mut(id) { Some(k) => k, None => continue };
            k.sync_obb(&self.bodies);

            if k.break_mode == BreakMode::Destructible && k.last_impact_force > 2000.0 {
                let force = k.last_impact_force;
                let frags = k.fragment(&self.bodies, force);
                if !frags.is_empty() {
                    let mut pending = std::mem::take(&mut k.pending_fragments);
                    pending.extend(frags);
                    k.pending_fragments = pending;
                }
                k.last_impact_force = 0.0;
            }
        }

        let mut new_frags: Vec<(i64, Vec<Fragment>)> = Vec::new();
        for id in &ids {
            let k = match self.kontras.get_mut(id) { Some(k) => k, None => continue };
            if !k.pending_fragments.is_empty() {
                new_frags.push((*id, std::mem::take(&mut k.pending_fragments)));
            }
        }

        for (id, _) in &new_frags { self.destroy_contraption(*id); }
        new_frags
    }

    // hard safety net, runs every step: no body keeps a NaN or an insane velocity. without this a bad
    // contact or force spike sends a kontra to infinity → its position becomes NaN → Java's getEntities
    // packs that into a section long and overflows → server crash. clamp here = it simply can't happen.
    // A body whose position goes NaN is unrecoverable and Java culls it — that is somebody's build
    // deleted for good because a solver hiccuped. Keep the last sane transform and roll back to it
    // instead: the creation survives an explosion, it just gets put back where it was.
    fn rescue_nan_bodies(&mut self) {
        let mut lost: Vec<RigidBodyHandle> = Vec::new();
        for (handle, b) in self.bodies.iter() {
            if !b.is_dynamic() { continue; }
            let t = b.translation();
            let r = b.rotation();
            if t.x.is_finite() && t.y.is_finite() && t.z.is_finite()
                && r.x.is_finite() && r.y.is_finite() && r.z.is_finite() && r.w.is_finite() {
                self.last_good.insert(handle, ([t.x, t.y, t.z], [r.x, r.y, r.z, r.w]));
            } else {
                lost.push(handle);
            }
        }
        for handle in lost {
            let Some((pos, rot)) = self.last_good.get(&handle).copied() else { continue };
            if let Some(b) = self.bodies.get_mut(handle) {
                b.set_translation(Vec3::from(pos), false);
                b.set_rotation(Quat::from_xyzw(rot[0], rot[1], rot[2], rot[3]), false);
                b.set_linvel(Vec3::ZERO, false);
                b.set_angvel(Vec3::ZERO, false);
            }
        }
    }

    // bodies hanging on an undriven bearing in the world, and how fast they went before the solver ran
    fn hinged_before_step(&self) -> Vec<(RigidBodyHandle, Vec3)> {
        self.joints.values().filter(|rec| rec.b == 0 && !rec.prismatic).filter_map(|rec| {
            let motor = self.impulse_joints.get(rec.handle)?.data.motor(JointAxis::AngX);
            if motor.is_some_and(|m| m.max_force > 0.0) { return None; }
            let handle = self.kontras.get(&rec.a)?.body;
            let b = self.bodies.get(handle)?;
            (b.is_dynamic() && !b.is_sleeping()).then(|| (handle, b.linvel()))
        }).collect()
    }

    // the ground pressing such a body right next to its axle can only push it away by turning it, and a
    // hand's width of lever made that 100 rad/s: the far end of a refinebot left at 900 blocks/s. nothing
    // honest speeds a body up this much in one step, so it stops instead. putting it back where it was
    // kept it jammed, and it burst out harder a few steps later
    fn hold_flung_hinges(&mut self, before: Vec<(RigidBodyHandle, Vec3)>) {
        const MOST_IN_A_STEP: f32 = 60.0; // blocks/s
        for (handle, linvel) in before {
            let Some(b) = self.bodies.get_mut(handle) else { continue };
            if (b.linvel() - linvel).length() <= MOST_IN_A_STEP { continue; }
            b.set_linvel(Vec3::ZERO, false);
            b.set_angvel(Vec3::ZERO, false);
        }
    }

    fn clamp_runaway_bodies(&mut self) {
        // NOT a gameplay speed limit — koper decreed kontras may zapierdalac as fast as they
        // want. this only catches genuine physics explosions before they NaN the world.
        const V_MAX: f32 = 10_000.0; // blocks/s — nothing legit flies this fast
        const W_MAX: f32 = 120.0;    // rad/s — 40 strangled every propeller, a blowup spins way past this anyway
        let handles: Vec<RigidBodyHandle> = self.kontras.values().map(|k| k.body).collect();
        for handle in handles {
            let Some(b) = self.bodies.get_mut(handle) else { continue };
            if !b.is_dynamic() { continue; }
            let lv = b.linvel();
            let v = Vec3::new(lv.x, lv.y, lv.z);
            if !v.is_finite() { b.set_linvel(Vec3::ZERO, false); }
            else if v.length() > self.fast_flight.unwrap_or(V_MAX) { b.set_linvel(v.normalize() * self.fast_flight.unwrap_or(V_MAX), false); }
            let av = b.angvel();
            let w = Vec3::new(av.x, av.y, av.z);
            if !w.is_finite() { b.set_angvel(Vec3::ZERO, false); }
            else if w.length() > W_MAX { b.set_angvel(w.normalize() * W_MAX, false); }
        }
    }

    // last full second of per-phase averages, ms
    pub fn profile(&self) -> [f32; 6] { self.profile_out }

    // the step that just ran, same six phases, ms
    pub fn profile_last(&self) -> [f32; 6] { self.profile_last }

    // how much there is to simulate right now: bodies, awake bodies, joints, pairs in contact. walks
    // every contact pair, so it is for the slow-motion report and not for every step
    pub fn load_counts(&self) -> [f32; 4] {
        [
            self.kontras.len() as f32,
            self.islands.active_bodies().count() as f32,
            self.joints.len() as f32,
            self.narrow_phase.contact_pairs().filter(|p| p.has_any_active_contact()).count() as f32,
        ]
    }

    pub fn step_count(&self) -> u64 { self.step_count }

    // one step turns a joint way less than half a turn, so the shortest way round is the real one here
    fn koper_unwrap_joints(&mut self) {
        for rec in self.joints.values_mut() {
            if rec.prismatic { continue; }
            let Some(j) = self.impulse_joints.get(rec.handle) else { continue };
            let (Some(b1), Some(b2)) = (self.bodies.get(j.body1()), self.bodies.get(j.body2())) else { continue };
            let Some(angle) = j.data.as_revolute().map(|r| r.angle(b1.rotation(), b2.rotation())) else { continue };
            if !angle.is_finite() { continue; }
            if let Some(last) = rec.last_angle {
                let mut d = angle - last;
                if d > std::f32::consts::PI { d -= std::f32::consts::TAU; }
                else if d < -std::f32::consts::PI { d += std::f32::consts::TAU; }
                rec.turned += d;
            } else {
                rec.turned = angle;
            }
            rec.last_angle = Some(angle);
        }
    }

    pub fn take_pending_splits(&mut self) -> Vec<(i64, Vec<Vec<[i32; 3]>>)> {
        std::mem::take(&mut self.pending_splits)
    }

    pub fn take_pending_impacts(&mut self) -> Vec<ImpactEvent> {
        std::mem::take(&mut self.pending_impacts)
    }

    fn snapshot_awake_velocities(&mut self) {
        let scratch = &mut self.impact_scratch;
        scratch.awake.clear();
        scratch.slot.fill(0);
        for (handle, body) in self.bodies.iter() {
            if !body.is_dynamic() || body.is_sleeping() { continue; }
            let index = handle.into_raw_parts().0 as usize;
            if index >= scratch.slot.len() { scratch.slot.resize(index + 1, 0); }
            let (lv, av, com) = (body.linvel(), body.angvel(), body.center_of_mass());
            scratch.awake.push(PreVelocity {
                handle,
                lin: Vec3::new(lv.x, lv.y, lv.z),
                ang: Vec3::new(av.x, av.y, av.z),
                com: Vec3::new(com.x, com.y, com.z),
            });
            scratch.slot[index] = scratch.awake.len() as u32;
        }
    }

    fn map_impact_owners(&self, owner: &mut Vec<i64>) {
        owner.clear();
        let mut put = |handle: RigidBodyHandle, id: i64| {
            let index = handle.into_raw_parts().0 as usize;
            if index >= owner.len() { owner.resize(index + 1, 0); }
            owner[index] = id;
        };
        for (&id, k) in &self.kontras { put(k.body, id); }
        for (&rid, ragdoll) in &self.ragdolls {
            for &bone in &ragdoll.bones { put(bone, -rid); }
        }
    }

    fn collect_impacts(&mut self) {
        if self.impact_scratch.awake.is_empty() { return; }
        let mut scratch = std::mem::take(&mut self.impact_scratch);
        let mut owners_ready = false;
        let mut found: Vec<ImpactEvent> = Vec::new();
        let mut emitted: HashSet<i64> = HashSet::new();
        for pair in self.narrow_phase.contact_pairs() {
            if !pair.has_any_active_contact() { continue; }
            let (Some(c1), Some(c2)) = (self.colliders.get(pair.collider1), self.colliders.get(pair.collider2)) else { continue };
            let (h1, h2) = (c1.parent(), c2.parent());
            let (v1_opt, v2_opt) = (scratch.before(h1), scratch.before(h2));
            if v1_opt.is_none() && v2_opt.is_none() { continue; }

            let mut total_impulse = 0.0f32;
            let mut best_impulse = 0.0f32;
            let mut best_point = Vec3::ZERO;
            let mut best_normal = Vec3::Y;
            for manifold in &pair.manifolds {
                let n = manifold.data.normal;
                let normal = Vec3::new(n.x, n.y, n.z);
                let sub_pos = c1.shape().as_compound()
                    .and_then(|comp| comp.shapes().get(manifold.subshape1 as usize))
                    .map(|(iso, _)| *c1.position() * *iso)
                    .unwrap_or_else(|| *c1.position());
                for point in &manifold.points {
                    let imp = point.data.impulse.max(0.0);
                    if imp <= 0.0 { continue; }
                    total_impulse += imp;
                    if imp > best_impulse {
                        best_impulse = imp;
                        let wp = sub_pos.transform_point(point.local_p1);
                        best_point = Vec3::new(wp.x, wp.y, wp.z);
                        best_normal = normal;
                    }
                }
            }
            if total_impulse <= 0.0 || !total_impulse.is_finite() { continue; }

            let v1_p = v1_opt.map_or(Vec3::ZERO, |v| v.lin + v.ang.cross(best_point - v.com));
            let v2_p = v2_opt.map_or(Vec3::ZERO, |v| v.lin + v.ang.cross(best_point - v.com));
            let closing_speed = (v1_p - v2_p).dot(best_normal);
            if !closing_speed.is_finite() || closing_speed < IMPACT_MIN_SPEED { continue; }

            if !owners_ready { self.map_impact_owners(&mut scratch.owner); owners_ready = true; }
            let (id1, id2) = (scratch.owner(h1), scratch.owner(h2));
            // two unknown bodies, or two bones of one ragdoll
            if id1 == id2 { continue; }

            let (body_a, body_b, normal) = if id1 != 0 {
                (id1, id2, best_normal)
            } else {
                (id2, id1, -best_normal)
            };
            emitted.insert(body_a);
            if body_b != 0 { emitted.insert(body_b); }
            found.push(ImpactEvent {
                body_a, body_b,
                x: best_point.x, y: best_point.y, z: best_point.z,
                nx: normal.x, ny: normal.y, nz: normal.z,
                impulse: total_impulse,
                speed: closing_speed,
            });
        }
        // Fallback for fast CCD/bouncing impacts (e.g. small custom-shape parts) where the solver
        // reversed the body's velocity cleanly inside the step so no active contact impulse remained
        // in narrow_phase after the bounce.
        let dt = self.params.dt;
        for i in 0..scratch.awake.len() {
            let PreVelocity { handle, lin: v_before, .. } = scratch.awake[i];
            let Some(body) = self.bodies.get(handle) else { continue };
            let v_after = body.linvel();
            let v_free = v_before + self.gravity * (dt * body.gravity_scale());
            let dv = Vec3::new(v_after.x, v_after.y, v_after.z) - v_free;
            let dv_len = dv.length();
            if !dv_len.is_finite() || dv_len < 3.5 { continue; }
            if !owners_ready { self.map_impact_owners(&mut scratch.owner); owners_ready = true; }
            let id = scratch.owner(Some(handle));
            if id == 0 || emitted.contains(&id) { continue; }
            let touching = body.colliders().iter().any(|&c| self.narrow_phase.contact_pairs_with(c).next().is_some());
            if !touching { continue; }
            let normal = -dv / dv_len;
            let t = body.translation();
            let pt = Vec3::new(t.x, t.y, t.z) + normal * 0.5;
            emitted.insert(id);
            found.push(ImpactEvent {
                body_a: id, body_b: 0,
                x: pt.x, y: pt.y, z: pt.z,
                nx: normal.x, ny: normal.y, nz: normal.z,
                impulse: dv_len * body.mass(),
                speed: dv_len,
            });
        }
        self.impact_scratch = scratch;
        if found.is_empty() { return; }
        self.pending_impacts.extend(found);
        if self.pending_impacts.len() > MAX_PENDING_IMPACTS {
            self.pending_impacts.sort_by(|a, b| b.speed.total_cmp(&a.speed));
            self.pending_impacts.truncate(MAX_PENDING_IMPACTS);
        }
    }

    // every section any kontra could touch soon: OBB world box + margin + velocity lookahead,
    // and a fat pad straight down so a falling kontra always has a floor waiting
    fn wanted_sections(&self) -> HashSet<[i32; 3]> {
        let mut wanted: HashSet<[i32; 3]> = HashSet::new();
        for r in self.ragdolls.values() {
            for h in &r.bones {
                let Some(b) = self.bodies.get(*h) else { continue };
                let t = b.translation();
                let v = b.linvel() * 0.75;
                let lo = Vec3::new(t.x, t.y, t.z) - Vec3::splat(3.0) + Vec3::new(v.x, v.y, v.z).min(Vec3::ZERO) - Vec3::new(0.0, 4.0, 0.0);
                let hi = Vec3::new(t.x, t.y, t.z) + Vec3::splat(3.0) + Vec3::new(v.x, v.y, v.z).max(Vec3::ZERO);
                for sx in sections::sec_coord(lo.x.floor() as i32)..=sections::sec_coord(hi.x.floor() as i32) {
                    for sy in sections::sec_coord(lo.y.floor() as i32)..=sections::sec_coord(hi.y.floor() as i32) {
                        for sz in sections::sec_coord(lo.z.floor() as i32)..=sections::sec_coord(hi.z.floor() as i32) {
                            if self.terrain_y_bounds.map_or(true, |(min, max)| sy >= min && sy <= max) { wanted.insert([sx, sy, sz]); }
                        }
                    }
                }
            }
        }
        for k in self.kontras.values() {
            let b = match self.bodies.get(k.body) { Some(b) => b, None => continue };
            let t = b.translation();
            let v = b.linvel();
            let r = b.rotation();
            let m = glam::Mat3::from_quat(Quat::from_xyzw(r.x, r.y, r.z, r.w));
            let h = k.obb.half;
            // rotated half-extents projected onto world axes
            let ext = Vec3::new(
                m.x_axis.x.abs() * h.x + m.y_axis.x.abs() * h.y + m.z_axis.x.abs() * h.z,
                m.x_axis.y.abs() * h.x + m.y_axis.y.abs() * h.y + m.z_axis.y.abs() * h.z,
                m.x_axis.z.abs() * h.x + m.y_axis.z.abs() * h.y + m.z_axis.z.abs() * h.z,
            );
            let pos  = Vec3::new(t.x, t.y, t.z);
            if self.fast_flight.is_some() {
                let radius=k.obb.half.length()+2.0;
                let (keys,_) = flight_sections(pos,pos+Vec3::new(v.x,v.y,v.z)*(1.0/60.0),radius,512);
                wanted.extend(keys.into_iter().filter(|key| self.terrain_y_bounds.map_or(true, |(min,max)|key[1]>=min && key[1]<=max)));
                continue;
            }
            // the look-ahead is capped: a held body that had crept up to 10000 b/s asked for ten million
            // sections a step on the server (owner 2026-12-11), and the java side can never serve that many,
            // so the body never got its terrain and stayed held. 96 blocks is 0.75 s at 128 b/s
            let mut look = Vec3::new(v.x, v.y, v.z) * 0.75;
            if !look.is_finite() { look = Vec3::ZERO; }
            if look.length() > LOOK_AHEAD_MAX { look = look.normalize() * LOOK_AHEAD_MAX; }
            let min = pos - ext - Vec3::splat(4.0) + look.min(Vec3::ZERO) - Vec3::new(0.0, 12.0, 0.0);
            let max = pos + ext + Vec3::splat(4.0) + look.max(Vec3::ZERO);
            let (sx0, sy0, sz0) = (sections::sec_coord(min.x.floor() as i32),
                                   sections::sec_coord(min.y.floor() as i32),
                                   sections::sec_coord(min.z.floor() as i32));
            let (sx1, sy1, sz1) = (sections::sec_coord(max.x.floor() as i32),
                                   sections::sec_coord(max.y.floor() as i32),
                                   sections::sec_coord(max.z.floor() as i32));
            let (sy0, sy1) = self.terrain_y_bounds.map_or((sy0, sy1), |(lo, hi)| (sy0.max(lo), sy1.min(hi)));
            for sx in sx0..=sx1 { for sy in sy0..=sy1 { for sz in sz0..=sz1 {
                wanted.insert([sx, sy, sz]);
            }}}
        }
        wanted
    }

    // a ragdoll must not move into cells whose terrain the engine has not been given yet: it would
    // fall straight through the world. its bones wait, velocity kept, until those sections arrive
    // a giant reaches over terrain the game has not given us (not uploaded yet, or chunks nobody loaded)
    // and there is no floor in the engine there: it fell through the world and got culled. it waits with
    // its motion kept, its whole machine with it. real games only: terrain_y_bounds says where terrain
    // exists at all, and a bare engine world has no game feeding it sections
    // a giant over terrain that has not arrived would fall through the world. its whole assembly waits as
    // Fixed until the terrain is there and then goes on with the motion it had. it used to be made Fixed
    // for each step and woken again after it with its kept speed, so a plane that had wandered out of the
    // loaded chunks stayed awake for good: on MechanikaCraft (2026-12-15) one such parked plane kept the
    // solver at 7-10 ms a step with nobody near
    fn hold_giants_without_terrain(&mut self) {
        let Some((y_min, y_max)) = self.terrain_y_bounds else {
            self.release_waiting_giants(None);
            return;
        };
        let groups = self.assemblies();
        let group_of = |h: RigidBodyHandle| groups.get(&h).copied().unwrap_or(h.0.into_raw_parts().0);
        self.waiting_giants.retain(|h, _| self.bodies.get(*h).is_some_and(|b| b.is_fixed()));
        let mut blocked = HashSet::new();
        let mut waiting = HashSet::new();
        for k in self.kontras.values() {
            // every body, not just giants: a crate loaded with the world fell into the ground before the
            // chunks under it came in, and climbed out shaking once they did (owner 2026-12-18)
            let Some(b) = self.bodies.get(k.body) else { continue };
            let wait = self.waiting_giants.contains_key(&k.body);
            if wait { waiting.insert(group_of(k.body)); }
            else if !b.is_dynamic() || b.is_sleeping() { continue; }
            if !self.giant_has_terrain(k, b, y_min, y_max) { blocked.insert(group_of(k.body)); }
        }
        let released: HashSet<u32> = waiting.difference(&blocked).copied().collect();
        if !released.is_empty() { self.release_waiting_giants(Some(&released.iter().copied().collect())); }
        if blocked.is_empty() { return; }
        for k in self.kontras.values() {
            if !blocked.contains(&group_of(k.body)) || k.frozen_motion.is_some() { continue; }
            let Some(b) = self.bodies.get_mut(k.body) else { continue };
            if !b.is_dynamic() { continue; }
            self.waiting_giants.insert(k.body, (b.linvel(), b.angvel()));
            b.set_body_type(RigidBodyType::Fixed, true);
        }
    }

    // a giant is ready when most of the terrain around it is known. a titan is longer than a low render
    // distance is wide, and half of one past the loaded chunks is normal flight
    fn giant_has_terrain(&self, k: &KontraKtion, b: &RigidBody, y_min: i32, y_max: i32) -> bool {
        let t = b.translation();
        let r = b.rotation();
        let m = glam::Mat3::from_quat(Quat::from_xyzw(r.x, r.y, r.z, r.w));
        let h = k.obb.half;
        let ext = Vec3::new(
            m.x_axis.x.abs() * h.x + m.y_axis.x.abs() * h.y + m.z_axis.x.abs() * h.z,
            m.x_axis.y.abs() * h.x + m.y_axis.y.abs() * h.y + m.z_axis.y.abs() * h.z,
            m.x_axis.z.abs() * h.x + m.y_axis.z.abs() * h.y + m.z_axis.z.abs() * h.z,
        );
        let pos = Vec3::new(t.x, t.y, t.z);
        let (lo, hi) = (pos - ext - Vec3::splat(1.0), pos + ext + Vec3::splat(1.0));
        let (mut known, mut missing) = (0u32, 0u32);
        for sx in sections::sec_coord(lo.x.floor() as i32)..=sections::sec_coord(hi.x.floor() as i32) {
            for sz in sections::sec_coord(lo.z.floor() as i32)..=sections::sec_coord(hi.z.floor() as i32) {
                for sy in sections::sec_coord(lo.y.floor() as i32)..=sections::sec_coord(hi.y.floor() as i32) {
                    if sy < y_min || sy > y_max { continue; }
                    if self.sections.has(&[sx, sy, sz]) { known += 1; } else { missing += 1; }
                }
            }
        }
        // a giant may hang past the loaded chunks, a small body has nothing to stand on until all of it is there
        if k.hull.is_some() { missing <= known.saturating_mul(3) } else { missing == 0 }
    }

    // None lets every waiting giant go
    fn release_waiting_giants(&mut self, groups: Option<&HashSet<u32>>) {
        if self.waiting_giants.is_empty() { return; }
        let assembly = if groups.is_some() { self.assemblies() } else { HashMap::new() };
        let go: Vec<RigidBodyHandle> = self.waiting_giants.keys().copied().filter(|h| groups.map_or(true, |g|
            g.contains(&assembly.get(h).copied().unwrap_or(h.0.into_raw_parts().0)))).collect();
        for h in go {
            let Some((v, w)) = self.waiting_giants.remove(&h) else { continue };
            let Some(b) = self.bodies.get_mut(h) else { continue };
            if !b.is_fixed() { continue; }
            b.set_body_type(RigidBodyType::Dynamic, true);
            b.set_linvel(v, true);
            b.set_angvel(w, true);
        }
    }

    fn hold_ragdolls_without_terrain(&mut self, dt: f32) -> Vec<(RigidBodyHandle, Vec3, Vec3)> {
        let mut held = Vec::new();
        let ids: Vec<i64> = self.ragdolls.keys().copied().collect();
        for id in ids {
            let mut keys = HashSet::new();
            for h in &self.ragdolls[&id].bones {
                let Some(b) = self.bodies.get(*h) else { continue };
                let t = b.translation();
                let v = b.linvel();
                let p = Vec3::new(t.x, t.y, t.z);
                let end = p + Vec3::new(v.x, v.y, v.z) * dt * 2.0;
                let lo = p.min(end) - Vec3::splat(1.5);
                let hi = p.max(end) + Vec3::splat(1.5);
                for sx in sections::sec_coord(lo.x.floor() as i32)..=sections::sec_coord(hi.x.floor() as i32) {
                    for sy in sections::sec_coord(lo.y.floor() as i32)..=sections::sec_coord(hi.y.floor() as i32) {
                        for sz in sections::sec_coord(lo.z.floor() as i32)..=sections::sec_coord(hi.z.floor() as i32) {
                            if self.terrain_y_bounds.map_or(true, |(min, max)| sy >= min && sy <= max) { keys.insert([sx, sy, sz]); }
                        }
                    }
                }
            }
            let mut ready = true;
            for key in keys {
                if self.sections.sections.contains_key(&key) { continue; }
                ready = false;
                if !self.sections.missing.contains(&key) { self.sections.missing.push(key); }
            }
            if ready { continue; }
            for h in &self.ragdolls[&id].bones {
                if let Some(b) = self.bodies.get_mut(*h) {
                    if !b.is_dynamic() { continue; }
                    held.push((*h, b.linvel(), b.angvel()));
                    b.set_body_type(RigidBodyType::Fixed, true);
                }
            }
        }
        held
    }

    fn hold_unprepared_flight(&mut self, dt: f32) -> Vec<(RigidBodyHandle,Vec3,Vec3)> {
        let Some(max_speed)=self.fast_flight else {return Vec::new()};
        let groups=self.assemblies();
        let mut blocked=HashSet::new();
        for k in self.kontras.values() {
            let Some(b)=self.bodies.get(k.body) else {continue};
            if !b.is_dynamic() {continue;}
            let start=b.translation();
            let v=b.linvel();
            let acceleration=self.gravity*b.gravity_scale()+b.user_force()/b.mass().max(0.001);
            let end=start+(v+acceleration*dt)*dt;
            let (keys,complete)=flight_sections(start,end,k.obb.half.length()+2.0,512);
            let ready=complete && v.is_finite() && v.length()<=max_speed+0.01
                && keys.iter().all(|key|self.terrain_y_bounds.is_some_and(|(min,max)|key[1]<min || key[1]>max) || self.sections.sections.contains_key(key));
            if !ready {
                blocked.insert(groups.get(&k.body).copied().unwrap_or(k.body.0.into_raw_parts().0));
                for key in keys { if self.terrain_y_bounds.map_or(true,|(min,max)|key[1]>=min && key[1]<=max) && !self.sections.sections.contains_key(&key) && !self.sections.missing.contains(&key) {
                    self.sections.missing.push(key);
                }}
            }
        }
        let mut held=Vec::new();
        for k in self.kontras.values() {
            let group=groups.get(&k.body).copied().unwrap_or(k.body.0.into_raw_parts().0);
            if !blocked.contains(&group) {continue;}
            if let Some(b)=self.bodies.get_mut(k.body) {
                if b.is_dynamic() {
                    held.push((k.body,b.linvel(),b.angvel()));
                    b.set_body_type(RigidBodyType::Fixed,true);
                }
            }
        }
        held
    }

    // last-resort de-clipper: a block that ended up INSIDE cached solid terrain (missed CCD, monster
    // kontra, whatever) pushes the whole body back up and kills the downward velocity. resting contact
    // penetration is millimetres — this only wakes up past half a block, normal physics never trips it.
    fn anti_clip(&mut self) {
        if self.step_count % 5 != 0 { return; }
        // a body nailed to the world by a joint can't have fallen through anything, the joint holds
        // it. a bearing's turning half sits in the cell behind its plate ON PURPOSE, inside the wall
        // or floor the bearing stands on, and got lifted 0.35 every 5 steps and yanked back — the
        // "bearing loses its half" koper kept seeing
        let pinned: std::collections::HashSet<i64> = self.joints.values()
            .filter(|rec| rec.b == 0).map(|rec| rec.a).collect();
        let sections  = &self.sections;
        let kontras   = &self.kontras;
        let colliders = &self.colliders;
        let bodies    = &mut self.bodies;
        for (id, k) in kontras.iter() {
            // and a wagon's floor may dip into the bank its rails run over
            if pinned.contains(id) || k.rail_bed.is_some() { continue; }
            let b = match bodies.get_mut(k.body) { Some(b) => b, None => continue };
            if b.is_sleeping() { continue; }
            let lv = b.linvel();
            if lv.y > 0.05 { continue; }
            let t = b.translation();
            let r = b.rotation();
            let q = Quat::from_xyzw(r.x, r.y, r.z, r.w);
            let pos = Vec3::new(t.x, t.y, t.z);
            let mut worst = 0.0f32;
            if let Some(book) = k.hull.as_ref() {
                // a titan answers from the corners of its merged boxes, a slice of chunks per pass.
                // this is a rescue for something already gone wrong, a third of a second is fine,
                // and it never reads a chunk with nothing solid around it
                let slice = (self.step_count / 5) % 4;
                for (index, (key, chunk)) in book.chunks.iter().enumerate() {
                    if index as u64 % 4 != slice { continue; }
                    let middle = Vec3::new(key[0] as f32 + 0.5, key[1] as f32 + 0.5, key[2] as f32 + 0.5) * 16.0;
                    if !sections.any_solid_around(pos + q * middle, 15.0) { continue; }
                    for off in &chunk.probes {
                        let wp = pos + q * Vec3::from(*off);
                        let (cx, cy, cz) = (wp.x.floor() as i32, wp.y.floor() as i32, wp.z.floor() as i32);
                        if !sections.solid_at(cx, cy, cz) { continue; }
                        let depth = (cy as f32 + 1.0) - wp.y;
                        if depth > worst { worst = depth; }
                    }
                }
            }
            let plain_blocks: &[[f32; 3]] = if k.hull.is_some() { &[] } else { &k.block_offsets };
            for (i, off) in plain_blocks.iter().enumerate() {
                // a cell without collision (water the body carries) may sit in the ground: water spilled
                // beside the hull came down into it and this lifted the whole body every five steps
                if let Some(h) = k.colliders.get(i) {
                    if colliders.get(*h).map_or(false, |c| !c.is_enabled()) { continue; }
                }
                let wp = pos + q * Vec3::from(*off);
                let (cx, cy, cz) = (wp.x.floor() as i32, wp.y.floor() as i32, wp.z.floor() as i32);
                if !sections.solid_at(cx, cy, cz) { continue; }
                // how deep the block CENTRE sits below the cell's top face. measuring from the
                // block bottom was the levitating-ramp bug: a tipping corner grazing the ground
                // 5cm deep read as "buried" and got lifted+frozen every 5 steps → hovering ramp.
                let depth = (cy as f32 + 1.0) - wp.y;
                if depth > worst { worst = depth; }
            }
            // 0.45 = the centre is nearly half a block under the floor — genuinely clipped through,
            // something the contact solver never allows in normal play. tipping stays untouched.
            if worst > 0.45 {
                khys_log(format_args!("anticlip k{} depth={:.2} y={:.2}", k.id, worst, t.y));
                let lift = (worst - 0.40).min(0.5);
                b.set_translation(Vec3::new(t.x, t.y + lift, t.z), true);
                let v = b.linvel();
                if v.y < 0.0 { b.set_linvel(Vec3::new(v.x, 0.0, v.z), true); }
            }
        }
    }

    // a body that just moved has to stand still this long before it counts as parked again. a lift
    // reversing at its stop stood for a quarter second, turned into world blocks, and turned back: every
    // rider was dropped from the body and picked up again at each end, and the player sank into the plate
    // in between (KL-134). a body that never moved since it was made is parked at once, as before
    // DETECTION ONLY — never touches the body. a kontra that happens to rest exactly on the
    // world grid (freshly assembled ones do, until their first real move) gets served to vanilla
    // as real solid blocks; anything rotated or offset stays on the SAT path. a 40° ramp is a
    // ramp, it stays a 40° ramp — no snapping, no sliding, koper said so and koper is right.
    fn detect_grid_rest(&mut self, dt: f32) {
        for k in self.kontras.values_mut() {
            let b = match self.bodies.get(k.body) { Some(b) => b, None => continue };
            // keeps the state it fell asleep with. one still waiting out REPARK_SECONDS goes on counting
            if b.is_sleeping() && (k.aligned || k.rest_time >= REPARK_SECONDS) { continue; }
            let lv = b.linvel();
            let av = b.angvel();
            if Vec3::new(lv.x, lv.y, lv.z).length() > 0.03
                || Vec3::new(av.x, av.y, av.z).length() > 0.03 {
                k.aligned = false;
                k.rest_time = 0.0;
                continue;
            }
            k.rest_time = (k.rest_time + dt).min(REPARK_SECONDS);
            let r = b.rotation();
            let q = Quat::from_xyzw(r.x, r.y, r.z, r.w).normalize();
            let (qa, angle) = nearest_grid_quat(q);
            // hysteresis — a kontra balancing right on the threshold used to flicker between
            // solid-blocks and SAT every few ticks, which read as "collision randomly gone"
            let (ang_gate, eps) = if k.aligned { (0.035, 0.06) } else { (0.02, 0.03) };
            // angle error grows with distance from centre — the farthest block must stay in-cell
            let radius = k.obb.half.length().max(1.0);
            if angle * radius > ang_gate { k.aligned = false; continue; }
            let t = b.translation();
            let pos = Vec3::new(t.x, t.y, t.z);
            let off0 = match k.block_offsets.first() { Some(o) => Vec3::from(*o), None => continue };
            let w0 = pos + qa * off0; // qa not q — fp noise must not wobble the cell mapping
            let e = Vec3::new(frac01(w0.x) - 0.5, frac01(w0.y) - 0.5, frac01(w0.z) - 0.5);
            let on_grid = e.x.abs() < eps && e.y.abs() < eps && e.z.abs() < eps;
            k.aligned = on_grid && (k.aligned || k.rest_time >= REPARK_SECONDS);
        }
    }

    pub fn build_snapshot(&self) -> WorldSnapshot {
        let mut snap = WorldSnapshot::default();
        for (id, k) in &self.kontras {
            let b = match self.bodies.get(k.body) { Some(b) => b, None => continue };
            let t = b.translation();
            let r = b.rotation();
            let v = b.linvel();

            snap.kontras.insert(*id, KontraSnap {
                pos: [t.x, t.y, t.z],
                rot: [r.x, r.y, r.z, r.w],
                vel: [v.x, v.y, v.z],
                obb: k.obb.clone(),
                aligned: k.aligned,
                state: body_state(b, k, self.gravity, 0.0),
            });
        }
        snap.missing_sections = self.sections.missing.clone();
        snap.step = self.step_count;
        for (id, r) in &self.ragdolls {
            let mut out = Vec::with_capacity(r.bones.len() * RAGDOLL_BONE_LEN);
            for h in &r.bones {
                let Some(b) = self.bodies.get(*h) else { out.extend([0.0; RAGDOLL_BONE_LEN]); continue };
                let (t, q, v, w) = (b.translation(), b.rotation(), b.linvel(), b.angvel());
                out.extend([t.x, t.y, t.z, q.x, q.y, q.z, q.w, v.x, v.y, v.z, w.x, w.y, w.z]);
            }
            snap.ragdolls.insert(*id, out);
        }
        for (jid, rec) in &self.joints {
            let j = match self.impulse_joints.get(rec.handle) { Some(j) => j, None => continue };
            let (b1, b2) = match (self.bodies.get(j.body1()), self.bodies.get(j.body2())) {
                (Some(b1), Some(b2)) => (b1, b2),
                _ => continue,
            };
            if rec.prismatic {
                // slide distance along the axis + closing speed
                let q1 = *b1.rotation();
                let axis_w = Quat::from_xyzw(q1.x, q1.y, q1.z, q1.w) * rec.axis;
                let t1 = b1.translation(); let t2 = b2.translation();
                let d = Vec3::new(t2.x - t1.x, t2.y - t1.y, t2.z - t1.z);
                let v1 = b1.linvel(); let v2 = b2.linvel();
                let rel_v = Vec3::new(v2.x - v1.x, v2.y - v1.y, v2.z - v1.z);
                let position = d.dot(axis_w);
                let velocity = rel_v.dot(axis_w);
                if position.is_finite() && velocity.is_finite() {
                    snap.joints.insert(*jid, [position, velocity, position]);
                }
            } else {
                let angle = j.data.as_revolute()
                    .map(|r| r.angle(b1.rotation(), b2.rotation()))
                    .unwrap_or(0.0);
                let q1 = *b1.rotation();
                let axis_w = Quat::from_xyzw(q1.x, q1.y, q1.z, q1.w) * rec.axis;
                let w1 = b1.angvel(); let w2 = b2.angvel();
                let rel_w = Vec3::new(w2.x - w1.x, w2.y - w1.y, w2.z - w1.z);
                let velocity = rel_w.dot(axis_w);
                if angle.is_finite() && velocity.is_finite() {
                    snap.joints.insert(*jid, [angle, velocity, rec.last_angle.map_or(angle, |_| rec.turned)]);
                }
            }
        }
        snap
    }

    fn set_fluids_raw(&mut self, data: &[[i32; 4]]) {
        self.fluids.clear();
        for d in data {
            self.fluids.insert([d[0], d[1], d[2]], d[3] as f32 / 1000.0);
        }
    }

    fn aero_cl(base: f32, alpha: f32, extreme: bool, incidence: f32) -> f32 {
        let stall = if extreme { 0.26 } else { 0.30 };
        let signed = alpha + incidence;
        let a = signed.abs().min(std::f32::consts::FRAC_PI_2);
        let curve = if a <= stall {
            a / stall
        } else {
            let past = ((a - stall) / (std::f32::consts::FRAC_PI_2 - stall)).clamp(0.0, 1.0);
            1.0 - 0.75 * past
        };
        base * curve * signed.signum()
    }

    // Axial torque of the working blades alone, for a body turning at `ang`. Used twice per step with a
    // nudged spin to read how steeply the blade load changes with RPM.
    #[allow(clippy::too_many_arguments)]
    fn blade_axial_torque(
        aero: &[AeroSurface], qrot: Quat, local_com: Vec3, center: Vec3, lin: Vec3, ang: Vec3,
        wind: Vec3, axis: Vec3, hand: f32, density: f32, extreme: bool, wet: f32, cavitation: f32,
    ) -> f32 {
        let mut torque = 0.0f32;
        let medium = blade_medium(hand, wet);
        if medium <= 0.02 { return 0.0; }
        for s in aero {
            if s.propeller <= 0.0 || s.area <= 0.0 { continue; }
            let normal = if s.chunky { axis } else { qrot * s.normal };
            let along = normal.dot(axis);
            if along.abs() <= 0.97 { continue; }
            let arm = qrot * (s.off - local_com);
            let blade_arm = qrot * (s.off - center);
            let radius = (blade_arm - axis * blade_arm.dot(axis)).length().max(0.25);
            let incidence = (PROP_PITCH / radius).atan() * along.signum() * hand.signum();
            // the medium the force loop gave these blades: `wet` of water, out of the wind, cavitating
            let mut vel = lin + ang.cross(arm) - wind * (1.0 - wet);
            let speed = vel.length();
            if wet > 0.0 && speed > cavitation { vel *= 1.0 + (cavitation / speed - 1.0) * wet; }
            let force = Self::aero_panel_force(vel, normal, s.area, s.cd, 2.0 * medium,
                density, 1.0, extreme, None, 0.0, 1.0, incidence, s.propeller * medium);
            torque += arm.cross(force).dot(axis);
        }
        torque
    }

    fn aero_panel_force(
        point_air_vel: Vec3, normal: Vec3, area: f32, cd: f32, cl: f32,
        density: f32, aspect_ratio: f32, extreme: bool,
        alpha_override: Option<f32>, separation: f32, induced_scale: f32, incidence: f32,
        propeller: f32,
    ) -> Vec3 {
        let speed = point_air_vel.length();
        if speed < 0.05 || area <= 0.0 { return Vec3::ZERO; }
        let v_dir = point_air_vel / speed;
        let n = normal.try_normalize().unwrap_or(Vec3::Y);
        let alpha = alpha_override.unwrap_or_else(|| (-v_dir.dot(n)).clamp(-1.0, 1.0).asin());
        let mut cl_eff = if cl > 0.0 { Self::aero_cl(cl, alpha, extreme, incidence) } else { 0.0 };
        let wing = cl > 0.0;
        let mut cd_eff = if wing {
            (cd * if extreme { 0.045 } else { 0.07 }).clamp(0.015, 0.16)
        } else {
            cd.max(0.01)
        };

        if extreme {
            // one-block chord; Reynolds correction matters mainly near takeoff speed
            let reynolds = speed / 1.48e-5;
            let re_factor = (reynolds / 250_000.0).clamp(0.35, 1.15).sqrt();
            cl_eff *= re_factor;
            cd_eff /= re_factor.max(0.55);
            let mach = (speed / 343.0).min(0.75);
            cl_eff /= (1.0 - mach * mach).sqrt().max(0.66);
            cl_eff *= 1.0 - 0.68 * separation.clamp(0.0, 1.0);
            cd_eff += 0.72 * separation.clamp(0.0, 1.0) * alpha.sin().abs();
        }

        // Koper masses are much heavier than SI kilograms at one-block wing scale. This gain keeps the
        // coefficient curve useful without also multiplying hull/profile drag.
        let lift_gain = if extreme { 3.8 } else { 3.0 };
        cd_eff += cl_eff * cl_eff * lift_gain * induced_scale.clamp(0.35, 1.0)
            / (std::f32::consts::PI * aspect_ratio.clamp(1.0, 20.0) * if extreme { 0.90 } else { 0.82 });
        let q = 0.5 * density * speed * speed * area;
        let drag = -v_dir * (q * cd_eff);
        let lift_axis = n - v_dir * n.dot(v_dir);
        let lift = lift_axis.try_normalize().unwrap_or(Vec3::ZERO) * (q * cl_eff * lift_gain);
        // A blade material's coefficient stands for blade area and airfoil a block cannot show: lift takes
        // it in full, drag its square root. That makes a block prop far cleaner than a real one, and it
        // has to be: mechanics dream's gravity is about three times real and block airframes drag hard,
        // so with physically scaled blades (lift and drag both at the full gain) planes no longer left
        // the ground. What stood planes on their tails was the disk's normal force, see side_gain
        let blade_gain = if propeller > 0.0 { propeller / 2.0 } else { 1.0 };
        let lift = lift * blade_gain;
        let mut drag = drag * blade_gain.sqrt();
        // Past stall a block blade is a flat plate, which cannot beat lift/drag = cot(angle). Only the
        // angle that inflow adds beyond the blade's own twist counts, so the tuned polar at the design
        // point stays. Without it the material gain made a stalled blade a near-perfect autorotor and
        // air flowing in from the pressure side wound a prop up to the spin clamp, engine on or off.
        // The same holds for a wing: a block surface past stall kept most of its lift with almost no drag,
        // so a control surface swung into stall threw the plane around with several times the force a
        // stalled plate gives and none of the drag that should slow it
        // (extreme already models separation drag for wings, so there the floor stays on blades only)
        if propeller > 0.0 || (cl > 0.0 && !extreme) {
            let stall = if extreme { 0.26 } else { 0.30 };
            let angle = (alpha + incidence).abs();
            let design = incidence.abs().max(stall);
            if angle > design {
                let floor = lift.length() * angle.min(1.4).tan();
                let have = drag.length();
                if floor > have {
                    let blend = ((angle - design) / 0.1).clamp(0.0, 1.0);
                    drag = -v_dir * (have + (floor - have) * blend);
                }
            }
        }
        let force = drag + lift;
        if force.is_finite() { force } else { Vec3::ZERO }
    }

    // real water: per-block buoyancy + drag, force applied AT each submerged block, so hulls tip,
    // self-right and settle instead of the old whole-body up-shove. fluid cells stream in with the
    // section terrain (fluid bitset) — the legacy SetFluids map still counts as water on top.
    // displaced mass per block = water_density * buoyancy_volume (KhysWeightBook), so wood floats
    // and whatever the pack calls heavy sinks. drag is linear in point velocity — stable at 60Hz.
    fn apply_water(&mut self, dt: f32) {
        if dt <= 0.0 { return; }
        // the world's real gravity, not the 28 it used to be pinned to — a pack that sets a dimension
        // to moon gravity got earth-strength buoyancy and every boat there jumped out of the water
        let g_mag = self.gravity.length();
        const WATER_DRAG: f32 = 2.5;
        const HEAVE_DAMPING: f32 = 0.35;

        let fluids = &self.fluids;
        let sections = &self.sections;
        if fluids.is_empty() && !sections.any_fluid() {
            for k in self.kontras.values_mut() { k.submerged = 0.0; }
            return;
        }
        let rho = self.water_density;
        let kontras = &mut self.kontras;
        let bodies = &mut self.bodies;

        for k in kontras.values_mut() {
            let b = match bodies.get_mut(k.body) { Some(b) => b, None => continue };
            if b.is_sleeping() {
                // a hull asleep on the bottom still takes water through its mouths. without this the flood
                // froze where the body fell asleep: feet in water, eyes in the dry part (owner 2026-11-21).
                // a flood that moves wakes it, a flooded hull has less to float on
                let before = k.flood;
                let t = b.translation();
                let r = b.rotation();
                hull_flood(k, sections, fluids, Vec3::new(t.x, t.y, t.z), Quat::from_xyzw(r.x, r.y, r.z, r.w), dt);
                if (k.flood - before).abs() > 1.0e-4 { b.wake_up(true); }
                continue;
            }
            let mut wet_blocks = 0usize;
            let t = b.translation();
            let pos = Vec3::new(t.x, t.y, t.z);
            let r = b.rotation();
            let q = Quat::from_xyzw(r.x, r.y, r.z, r.w);

            // blades meet the water in apply_aero, as blades. the block drag below is for hulls: on a
            // spinning propeller it was a brake of 1.5 per block for every block a second of tip speed,
            // which stalled a submerged propeller and let one at the water line surge and stall in turns
            let block_drag = if k.aero.iter().any(|s| s.propeller > 0.0) { 0.0 } else { WATER_DRAG };
            hull_air_water(k, b, sections, fluids, pos, q, g_mag, rho, block_drag, dt);
            let slip = hull_slip(k.block_offsets.len());
            // one block's share of the body's weight, for the heave damping below
            let block_mass = b.mass() / (k.block_offsets.len().max(1) as f32);
            if k.hull.is_some() {
                k.submerged = hull_water(k, b, sections, fluids, pos, q, g_mag, rho, block_drag);
                continue;
            }
            for off in &k.block_offsets {
                let arm = q * Vec3::from(*off);
                let wp = pos + arm;
                // the block spans two cells up and down. it used to ask only the cell of its centre: a
                // floater (8x lift for its weight) floats with its centre in the dry cell over the water,
                // so up there it got nothing, fell in, got eight times its weight and jumped out again,
                // forever (owner 2026-12-16, "the floater jumps on the water by itself"). now the water
                // under its bottom face counts, from the lower of the two cells it reaches into
                let (cx, cz) = (wp.x.floor() as i32, wp.z.floor() as i32);
                let low = (wp.y - 0.5).floor() as i32;
                let wet_at = |y: i32| sections.fluid_at(cx, y, cz) || fluids.contains_key(&[cx, y, cz]);
                let surface = if wet_at(low + 1) {
                    // surface sits at the top of the highest wet cell; a wet cell above = fully under
                    if wet_at(low + 2) { f32::INFINITY } else { (low + 1) as f32 + 0.9 }
                } else if wet_at(low) {
                    low as f32 + 0.9
                } else {
                    continue;
                };
                let frac = (surface - (wp.y - 0.5)).clamp(0.0, 1.0);
                if frac > 0.0 { wet_blocks += 1; }
                if frac <= 0.0 { continue; }
                let key = [jround(off[0]), jround(off[1]), jround(off[2])];
                let vol = k.buoy_volumes.get(&key).copied().unwrap_or(1.0);
                if vol <= 0.0 { continue; }
                let v_pt = b.velocity_at_point(wp);
                let up = g_mag * rho * vol * frac * k.buoy_scale;
                // drag goes with the size of the block, not with what it displaces: on a pack's mass
                // scale a wooden block displaces five and a hull of them stood in the water like in tar
                let drag = -Vec3::new(v_pt.x * slip, v_pt.y, v_pt.z * slip) * (rho * vol.min(1.0) * frac * block_drag);
                // up and down, a block that lifts far more than it weighs (a floater: 8x) is a stiff
                // spring, and buoyancy read a step late pumps it: the drag above, sized for a plank,
                // could not take that out and a floater bobbed higher and higher (owner 2026-12-16).
                // so at least HEAVE_DAMPING of what would stop it dead in one swing
                let stiffness = g_mag * rho * vol * k.buoy_scale;
                let heave = 2.0 * HEAVE_DAMPING * (stiffness * block_mass).max(0.0).sqrt();
                let have = rho * vol.min(1.0) * frac * block_drag;
                let extra = if block_drag > 0.0 { (heave - have).max(0.0) } else { 0.0 };
                let f = Vec3::new(drag.x, up + drag.y - v_pt.y * extra, drag.z);
                // false: sleepers are skipped above, and a strong wake every step keeps a resting
                // floater from ever sleeping (see apply_aero)
                if f.is_finite() { b.add_force_at_point(f, wp, false); }
            }
            k.submerged = if k.block_offsets.is_empty() { 0.0 }
                else { wet_blocks as f32 / k.block_offsets.len() as f32 };
        }
    }

    // Every body reachable through joints from every other one, flattened to a single id per island.
    // Two parts of ONE creation must never push each other: in a chain of bearings the pieces that are
    // not directly jointed still overlap, and the contact solver blasts the whole build apart. That is
    // the "stack three joints and it explodes" bug, and no amount of solver iterations fixes it.
    fn assemblies(&self) -> HashMap<RigidBodyHandle, u32> {
        let mut root: HashMap<RigidBodyHandle, RigidBodyHandle> = HashMap::new();
        fn find(root: &mut HashMap<RigidBodyHandle, RigidBodyHandle>,
                h: RigidBodyHandle) -> RigidBodyHandle {
            let mut cur = h;
            while let Some(&up) = root.get(&cur) {
                if up == cur { break; }
                cur = up;
            }
            root.insert(h, cur);
            cur
        }
        for rec in self.joints.values() {
            // a world-anchored joint has b == 0 and kontras.get(&0) is None, which used to skip the
            // whole record — so a bearing pinned to the world never even entered this map, the
            // contact filter saw None and let everything collide. that is the same "stack joints and
            // it explodes" case the filter exists to stop, just through the world instead of a body.
            if let Some(ka) = self.kontras.get(&rec.a) { root.entry(ka.body).or_insert(ka.body); }
            if let Some(kb) = self.kontras.get(&rec.b) { root.entry(kb.body).or_insert(kb.body); }
            let (Some(ka), Some(kb)) = (self.kontras.get(&rec.a), self.kontras.get(&rec.b)) else { continue };
            let (ha, hb) = (ka.body, kb.body);
            root.entry(ha).or_insert(ha);
            root.entry(hb).or_insert(hb);
            let (ra, rb) = (find(&mut root, ha), find(&mut root, hb));
            if ra != rb { root.insert(ra, rb); }
        }
        for &(a, b) in &self.no_contact {
            let (Some(ka), Some(kb)) = (self.kontras.get(&a), self.kontras.get(&b)) else { continue };
            let (ha, hb) = (ka.body, kb.body);
            root.entry(ha).or_insert(ha);
            root.entry(hb).or_insert(hb);
            let (ra, rb) = (find(&mut root, ha), find(&mut root, hb));
            if ra != rb { root.insert(ra, rb); }
        }
        let handles: Vec<RigidBodyHandle> = root.keys().copied().collect();
        let mut out = HashMap::new();
        for h in handles {
            let r = find(&mut root, h);
            out.insert(h, r.0.into_raw_parts().0);
        }
        out
    }

    fn create_joint(&mut self, joint_id: i64, a: i64, b: i64,
                    anchor_a: [f32; 3], anchor_b: [f32; 3], axis: [f32; 3], prismatic: bool) {
        let ba = match self.kontras.get(&a) {
            Some(k) => k.body,
            None => return,
        };
        self.destroy_joint(joint_id);
        let (bb, local_anchor_b, anchor_body) = if b == 0 {
            // A world joint gets its own Rapier fixed body. Reusing the terrain body made
            // contacts_enabled(false) disable every terrain contact on the attached wheel.
            let fixed = self.bodies.insert(
                RigidBodyBuilder::fixed()
                    .translation(Vec3::from(anchor_b))
                    .build());
            (fixed, Vec3::ZERO, Some(fixed))
        } else {
            match self.kontras.get(&b) {
                Some(k) => (k.body, Vec3::from(anchor_b), None),
                None => return,
            }
        };
        // A joint must NEVER be born violated. If the two anchors do not already name the same world
        // point, the solver's first step yanks them together with a corrective impulse — and a light
        // build takes off like a rocket the instant it spawns, slams into the ground, and the anchor
        // error reads a perfect 0.0000 afterwards because the solver already won. Close the gap by
        // MOVING the body instead, and say so, because a violated joint means the caller's anchor
        // maths is wrong and that is worth knowing.
        {
            let world_a = self.bodies.get(ba).map(|body| {
                let t = body.translation();
                let r = body.rotation();
                Vec3::new(t.x, t.y, t.z)
                    + Quat::from_xyzw(r.x, r.y, r.z, r.w) * Vec3::from(anchor_a)
            });
            let world_b = if b == 0 {
                Some(Vec3::from(anchor_b))
            } else {
                self.bodies.get(bb).map(|body| {
                    let t = body.translation();
                    let r = body.rotation();
                    Vec3::new(t.x, t.y, t.z) + Quat::from_xyzw(r.x, r.y, r.z, r.w) * local_anchor_b
                })
            };
            if let (Some(wa), Some(wb)) = (world_a, world_b) {
                let gap = wb - wa;
                if gap.length() > 0.05 {
                    // eprintln never reaches the runClient console (see the note on khys_log at the
                    // top of this file), so this warning has never once been seen by anybody. A joint
                    // revived blind from kontras.bin with a pose that no longer matches its anchors
                    // lands here, and "the build took off like a rocket on world load" is exactly the
                    // symptom. Put it where it can actually be read.
                    let pa = self.bodies.get(ba).map(|x| x.translation()).unwrap_or(Vec3::ZERO);
                    let pb = self.bodies.get(bb).map(|x| x.translation()).unwrap_or(Vec3::ZERO);
                    khys_log(format_args!(
                        "JOINT BORN VIOLATED: joint {joint_id} ({a}->{b}) born {:.3} apart | \
                         bodyA=({:.3},{:.3},{:.3}) anchorA_local=({:.3},{:.3},{:.3}) worldA=({:.3},{:.3},{:.3}) | \
                         bodyB=({:.3},{:.3},{:.3}) anchorB_local=({:.3},{:.3},{:.3}) worldB=({:.3},{:.3},{:.3})",
                        gap.length(),
                        pa.x, pa.y, pa.z, anchor_a[0], anchor_a[1], anchor_a[2], wa.x, wa.y, wa.z,
                        pb.x, pb.y, pb.z, local_anchor_b.x, local_anchor_b.y, local_anchor_b.z,
                        wb.x, wb.y, wb.z));
                    // Move the CHILD, never the parent. Body A is the thing everything else hangs
                    // off — a car chassis carries a joint per wheel plus the steering — so nudging it
                    // to satisfy one joint silently violates every joint already attached to it. Each
                    // following joint then moves the chassis again to fix ITS anchor, and the error
                    // compounds until the car is scattered. Body B is a leaf (a wheel, a mounted
                    // head): moving it disturbs nothing else. A world joint has no body B, so there
                    // the kontra is still the only end that can move.
                    let (to_move, shift) = if b == 0 { (ba, gap) } else { (bb, -gap) };
                    if let Some(body) = self.bodies.get_mut(to_move) {
                        let t = body.translation();
                        body.set_translation(
                            Vec3::new(t.x + shift.x, t.y + shift.y, t.z + shift.z), true);
                        body.set_linvel(Vec3::ZERO, true);
                        body.set_angvel(Vec3::ZERO, true);
                    }
                }
            }
        }

        let ax = Vec3::from(axis).try_normalize().unwrap_or(Vec3::Y);
        // Tiny bearing heads amplify the normal six-iteration joint error into visible side wobble,
        // and a car at speed stretches its bearings enough that the mounted part visibly floats up and
        // settles back. More iterations is the only real lever — and it costs nothing until a body
        // actually joins a mechanism.
        // both ends MUST be awake before the joint lands. rapier merges the two islands next step
        // and asserts they share a sleeping status, so jointing a fresh body onto something that
        // already fell asleep (a lift that sat there a second) aborts the whole process with
        // "cannot merge two island with different sleeping statuses". SIGABRT, no stacktrace, gone.
        if let Some(body) = self.bodies.get_mut(ba) {
            body.set_additional_solver_iterations(
                body.additional_solver_iterations().max(JOINT_SOLVER_ITERS));
            body.wake_up(true);
        }
        if b != 0 {
            if let Some(body) = self.bodies.get_mut(bb) {
                body.set_additional_solver_iterations(
                    body.additional_solver_iterations().max(JOINT_SOLVER_ITERS));
                body.wake_up(true);
            }
        }
        let handle = if prismatic {
            let j = PrismaticJointBuilder::new(ax)
                .local_anchor1(Vec3::from(anchor_a))
                .local_anchor2(local_anchor_b)
                .contacts_enabled(false)
                .build();
            self.impulse_joints.insert(ba, bb, j, true)
        } else {
            let j = RevoluteJointBuilder::new(ax)
                .local_anchor1(Vec3::from(anchor_a))
                .local_anchor2(local_anchor_b)
                .contacts_enabled(false)
                .build();
            self.impulse_joints.insert(ba, bb, j, true)
        };
        self.joint_topology_dirty = true;
        self.joints.insert(joint_id, JointRec {
            handle, a, b,
            anchor_a: Vec3::from(anchor_a),
            anchor_b: local_anchor_b,
            axis: ax, prismatic, anchor_body,
            last_angle: None, turned: 0.0, hand: 1.0,
        });
    }

    // Rapier solves every body independently, so an impulse joint is allowed a small positional
    // error. On a 1px bearing that error is the whole visible part. Treat joint direction as a
    // parent/child hierarchy and move the complete child subtree by the residual after each solve.
    // Rotation still belongs to Rapier; this only removes translation that a bearing never permits.
    fn project_joint_hierarchy(&mut self) {
        if self.joints.is_empty() { return; }
        if self.joint_topology_dirty { self.rebuild_joint_topology(); }

        // anything under this is far below one screen pixel at any sane view distance. it used to be
        // 1e-10, which meant every jointed body got set_translation EVERY step — and each of those
        // re-transforms all of that body's colliders and dirties the broad-phase. that was the joint tax.
        const MIN_CORRECTION_SQ: f32 = 1.0e-6;
        for index in 0..self.joint_order.len() {
            let rec = self.joint_order[index];
            let Some(a_handle) = self.kontras.get(&rec.a).map(|k| k.body) else { continue };
            let Some(a_body) = self.bodies.get(a_handle) else { continue };
            let at = a_body.translation();
            let ar = a_body.rotation();
            let aq = Quat::from_xyzw(ar.x, ar.y, ar.z, ar.w);
            let anchor_a = Vec3::new(at.x, at.y, at.z) + aq * rec.anchor_a;

            let (anchor_b, moving_root, axis_world) = if rec.b == 0 {
                let Some(fixed) = rec.anchor_body.and_then(|h| self.bodies.get(h)) else { continue };
                let bt = fixed.translation();
                (Vec3::new(bt.x, bt.y, bt.z) + rec.anchor_b, rec.a, aq * rec.axis)
            } else {
                let Some(b_handle) = self.kontras.get(&rec.b).map(|k| k.body) else { continue };
                let Some(b_body) = self.bodies.get(b_handle) else { continue };
                let bt = b_body.translation();
                let br = b_body.rotation();
                let bq = Quat::from_xyzw(br.x, br.y, br.z, br.w);
                (Vec3::new(bt.x, bt.y, bt.z) + bq * rec.anchor_b, rec.b, aq * rec.axis)
            };
            let mut correction = anchor_a - anchor_b;
            if rec.b == 0 { correction = -correction; }
            if rec.prismatic {
                let axis = axis_world.try_normalize().unwrap_or(Vec3::Y);
                correction -= axis * correction.dot(axis);
            }
            if !correction.is_finite() || correction.length_squared() < MIN_CORRECTION_SQ { continue; }

            // This pass exists to erase sub-pixel joint error, and a settled bearing sits under 0.005
            // blocks. Anything approaching a whole block is not solver noise — the joint is genuinely
            // violated, and teleporting the ENTIRE child subtree by that much is how a whole car ends
            // up in orbit with all of its joints still reading perfect: nothing here touches velocity,
            // so damping cannot bleed it off and the anchors look fine afterwards. Hand those back to
            // the solver, which is what it is for, and say so.
            // A JointRec whose Rapier constraint is gone is a zombie: rapier removes every joint
            // attached to a body when that body is removed, but this map keeps its record. Nothing
            // then constrains the two bodies — gravity pulls the child away, this pass drags it back,
            // and the pair settles at a CONSTANT gap that never converges. That is exactly what the
            // log shows: the same "wanted 1.472 blocks" for thousands of steps in a row.
            if KHYS_VALIDATE_ISLANDS && self.zombie_joints_seen.insert((rec.a, rec.b)) {
                match self.impulse_joints.get(rec.handle) {
                    None => khys_log(format_args!(
                        "ZOMBIE JOINT: {}->{} still in the khysics joint map but its rapier \
                         constraint is gone", rec.a, rec.b)),
                    Some(joint) => {
                        // The rapier constraint is alive and rapier is happy with it, yet this pass
                        // measures a gap that never closes. Then the two disagree about WHERE the
                        // anchors are: rapier enforces local_frame1/2, this pass uses JointRec. Print
                        // both so the mismatch is a number, not a theory.
                        let r1 = joint.data.local_frame1.translation;
                        let r2 = joint.data.local_frame2.translation;
                        khys_log(format_args!(
                            "ANCHOR CHECK {}->{}: rec_a=({:.3},{:.3},{:.3}) rapier_a=({:.3},{:.3},{:.3}) \
                             rec_b=({:.3},{:.3},{:.3}) rapier_b=({:.3},{:.3},{:.3})",
                            rec.a, rec.b,
                            rec.anchor_a.x, rec.anchor_a.y, rec.anchor_a.z, r1.x, r1.y, r1.z,
                            rec.anchor_b.x, rec.anchor_b.y, rec.anchor_b.z, r2.x, r2.y, r2.z));
                    }
                }
            }
            // subtree of the moving end, precomputed with the topology
            let subtree = match self.joint_subtrees.get(&moving_root) {
                Some(list) => { self.joint_scratch.clear(); self.joint_scratch.extend_from_slice(list); &self.joint_scratch }
                None => { self.joint_scratch.clear(); self.joint_scratch.push(moving_root); &self.joint_scratch }
            };
            for i in 0..subtree.len() {
                let id = self.joint_scratch[i];
                let Some(handle) = self.kontras.get(&id).map(|k| k.body) else { continue };
                if let Some(body) = self.bodies.get_mut(handle) {
                    let at = body.translation();
                    body.set_translation(Vec3::new(
                        at.x + correction.x, at.y + correction.y, at.z + correction.z), true);
                }
            }
        }
    }

    // parent/child order + per-root subtree, built once per joint-set change instead of per step
    fn rebuild_joint_topology(&mut self) {
        self.joint_topology_dirty = false;
        self.joint_order.clear();
        self.joint_children.clear();
        self.joint_subtrees.clear();
        if self.joints.is_empty() { return; }

        let records: Vec<JointRec> = self.joints.values().copied().collect();
        let mut incoming: HashSet<i64> = HashSet::new();
        for rec in &records {
            if rec.b == 0 { continue; }
            self.joint_children.entry(rec.a).or_default().push(rec.b);
            incoming.insert(rec.b);
        }

        let mut queued: HashSet<(i64, i64)> = HashSet::new();
        let mut queue: VecDeque<JointRec> = VecDeque::new();
        for rec in &records {
            if rec.b == 0 || !incoming.contains(&rec.a) {
                if queued.insert((rec.a, rec.b)) { queue.push_back(*rec); }
            }
        }
        while let Some(rec) = queue.pop_front() {
            self.joint_order.push(rec);
            if rec.b == 0 { continue; }
            for child in records.iter().filter(|next| next.a == rec.b && next.b != 0) {
                if queued.insert((child.a, child.b)) { queue.push_back(*child); }
            }
        }
        for rec in &records {
            if queued.insert((rec.a, rec.b)) { self.joint_order.push(*rec); }
        }

        // every body that hangs off a given root, so the per-step pass is just a copy
        let roots: Vec<i64> = self.joint_order.iter()
            .map(|rec| if rec.b == 0 { rec.a } else { rec.b }).collect();
        for root in roots {
            if self.joint_subtrees.contains_key(&root) { continue; }
            let mut seen: HashSet<i64> = HashSet::new();
            let mut walk: VecDeque<i64> = VecDeque::from([root]);
            let mut out: Vec<i64> = Vec::new();
            while let Some(id) = walk.pop_front() {
                if !seen.insert(id) { continue; }
                out.push(id);
                if let Some(children) = self.joint_children.get(&id) {
                    for child in children { walk.push_back(*child); }
                }
            }
            self.joint_subtrees.insert(root, out);
        }
    }

    // a parked body is asleep, and telling a joint to move does not by itself wake it — the motor
    // then does absolutely nothing until something else bumps the body. a lift platform sitting still
    // is exactly that case, so every motor command has to knock on the door.
    fn wake_joint(&mut self, joint_id: i64) {
        let Some(rec) = self.joints.get(&joint_id) else { return };
        let (a, b) = (rec.a, rec.b);
        for id in [a, b] {
            if id == 0 { continue; }
            let Some(k) = self.kontras.get(&id) else { continue };
            let handle = k.body;
            if let Some(body) = self.bodies.get_mut(handle) { body.wake_up(true); }
        }
    }

    // Rapier warm-starts motors/limits with last step's impulse. That impulse is only valid for the
    // old mass: removing 10 kg of cargo from a 0.01 kg suspension head otherwise replays the loaded
    // spring force into the tiny head, and adding the cargo back replays the unloaded solution.
    fn clear_joint_warmstarts_for_body(&mut self, kontra_id: i64) {
        let handles: Vec<ImpulseJointHandle> = self.joints.values()
            .filter(|rec| rec.a == kontra_id || rec.b == kontra_id)
            .map(|rec| rec.handle)
            .collect();
        for handle in handles {
            if let Some(joint) = self.impulse_joints.get_mut(handle, true) {
                for motor in &mut joint.data.motors { motor.impulse = 0.0; }
                for limit in &mut joint.data.limits { limit.impulse = 0.0; }
            }
        }
    }

    fn destroy_joint(&mut self, joint_id: i64) {
        if let Some((_, _, handle)) = self.rope_joints.remove(&joint_id) {
            self.impulse_joints.remove(handle, true);
            return;
        }
        let Some(rec) = self.joints.remove(&joint_id) else { return };
        self.joint_topology_dirty = true;
        self.impulse_joints.remove(rec.handle, true);
        if let Some(anchor) = rec.anchor_body {
            self.bodies.remove(
                anchor,
                &mut self.islands,
                &mut self.colliders,
                &mut self.impulse_joints,
                &mut self.multibody_joints,
                true,
            );
        }
        // create_joint bumps both ends to JOINT_SOLVER_ITERS and nothing ever put it back, so a body
        // that held a joint once kept paying for 16 extra solver iterations forever — and every
        // respawned build inherited another one. hand it back when the last joint is gone.
        for id in [rec.a, rec.b] {
            if id == 0 { continue; }
            if self.joints.values().any(|other| other.a == id || other.b == id) { continue; }
            let Some(k) = self.kontras.get(&id) else { continue };
            if let Some(b) = self.bodies.get_mut(k.body) {
                b.set_additional_solver_iterations(0);
            }
        }
    }

    // Three per-kontraktion costs. None of them adds fake self-righting or vertical damping.
    // Low is a cheap lumped wing, Correct is one proper craft airfoil, Extreme is per-block panels.
    fn apply_aero(&mut self, dt: f32) {
        if self.atmosphere_scale==0.0 { return; }
        if dt <= 0.0 { return; }
        // real gravity magnitude (was a hard 28) — lift caps and balloon force scale with the world
        #[allow(non_snake_case)]
        let G: f32 = self.gravity.length();
        const RHO0: f32 = 0.08; // khysics mass scale, not kilograms
        // water against sea level air for wings, fins and blades. real water is 800 times air and
        // nothing built from blocks would survive that; this is enough for a propeller to push a
        // hull through water drag and for a rudder to turn it
        const WATER_AERO: f32 = 6.0;
        // a blade in water stops gaining force past this speed, like a propeller that cavitates. the
        // force goes with speed squared, and a propeller that spun up in the air at a hundred radians
        // a second and then dipped threw its boat out of the water (owner's outrigger boat, 2026-11-11)
        const CAVITATION_SPEED: f32 = 10.0;
        let cavitate = |vel: Vec3, wet: f32| -> Vec3 {
            let speed = vel.length();
            if wet <= 0.0 || speed <= CAVITATION_SPEED { return vel; }
            vel * (1.0 + (CAVITATION_SPEED / speed - 1.0) * wet)
        };

        let wind = self.wind;
        let self_up = (-self.gravity).try_normalize().unwrap_or(Vec3::Y);
        // the aero caps below scale with mass. a light rotor on a bearing pulls the whole machine, so
        // it is capped by what it is jointed to, not by its own four plates. world joints (b = 0) do
        // not count, a rotor on a static bearing is holding the planet
        let mut assembly_mass: HashMap<i64, f32> = HashMap::new();
        // where the whole jointed machine balances: a tail on its own bearing is still a tail
        let mut assembly_com: HashMap<i64, Vec3> = HashMap::new();
        {
            let mut parent: HashMap<i64, i64> = self.kontras.keys().map(|id| (*id, *id)).collect();
            fn root(parent: &mut HashMap<i64, i64>, mut id: i64) -> i64 {
                while let Some(&up) = parent.get(&id) {
                    if up == id { break; }
                    id = up;
                }
                id
            }
            for rec in self.joints.values() {
                if rec.a == 0 || rec.b == 0 { continue; }
                let (ra, rb) = (root(&mut parent, rec.a), root(&mut parent, rec.b));
                if ra != rb { parent.insert(ra, rb); }
            }
            let mut totals: HashMap<i64, f32> = HashMap::new();
            let mut moments: HashMap<i64, Vec3> = HashMap::new();
            for (id, k) in &self.kontras {
                let (m, c) = self.bodies.get(k.body).map(|b| (b.mass(), b.center_of_mass())).unwrap_or((0.0, Vec3::ZERO));
                let r = root(&mut parent, *id);
                *totals.entry(r).or_insert(0.0) += m;
                *moments.entry(r).or_insert(Vec3::ZERO) += c * m;
            }
            for id in self.kontras.keys() {
                let r = root(&mut parent, *id);
                let total = totals.get(&r).copied().unwrap_or(0.0);
                assembly_mass.insert(*id, total);
                if total > 0.0 { assembly_com.insert(*id, moments[&r] / total); }
            }
        }
        // Bearing axes are expressed in end a's frame. Blade handedness stays fixed when the motor
        // reverses, so opposite actual spins produce opposite axial thrust.
        let mut rotor_axis: HashMap<i64, (Vec3, f32)> = HashMap::new();
        let mut rotor_centers: HashMap<i64, Vec3> = HashMap::new();
        let mut rotor_relative_spin: HashMap<i64, f32> = HashMap::new();
        let mut rotor_drive: HashMap<i64, (Vec3, f32, f32)> = HashMap::new();
        // the body each rotor's motor reacts on (none for a rotor on a world bearing)
        let mut rotor_parent: HashMap<i64, i64> = HashMap::new();
        for rec in self.joints.values() {
            if rec.prismatic { continue; }
            let spinner = if rec.b == 0 { rec.a } else { rec.b };
            let Some(frame) = self.kontras.get(&rec.a).and_then(|k| self.bodies.get(k.body)) else { continue };
            let r = frame.rotation();
            let axis = Quat::from_xyzw(r.x, r.y, r.z, r.w) * rec.axis;
            let parent_spin = if rec.b == 0 { Vec3::ZERO } else { frame.angvel() };
            let Some(rotating) = self.kontras.get(&spinner).and_then(|k| self.bodies.get(k.body)) else { continue };
            rotor_relative_spin.insert(spinner, (rotating.angvel() - parent_spin).dot(axis));
            rotor_axis.insert(spinner, (axis, rec.hand));
            if rec.b != 0 { rotor_parent.insert(spinner, rec.a); }
            rotor_centers.insert(spinner, if rec.b == 0 { rec.anchor_a } else { rec.anchor_b });
            if let Some(motor) = self.impulse_joints.get(rec.handle).and_then(|j| j.data.motor(JointAxis::AngX)) {
                if motor.model == MotorModel::ForceBased && motor.stiffness == 0.0
                    && motor.target_vel.abs() > 1.0 && motor.max_force > 0.0 {
                    let direction = motor.target_vel.signum() * if rec.b == 0 { -1.0 } else { 1.0 };
                    let parent_spin = if rec.b == 0 { Vec3::ZERO } else { frame.angvel() };
                    let target = axis * direction * motor.target_vel.abs() + parent_spin;
                    rotor_drive.insert(spinner, (target, motor.damping, motor.max_force));
                }
            }
        }
        let sections = &self.sections;
        let fluids = &self.fluids;
        // a surface under water works in water: thicker than air and out of the wind. that is all a
        // boat propeller, a rudder and a keel are, the same blades and fins as on a plane
        // 0 in air, 1 under water, the share of the surface's own height that is under in between.
        // all or nothing by cell made every blade that crossed the water line hit a wall of six times
        // the density, and a propeller half out of the water shook its boat (owner 2026-11-11)
        let wet_at = |at: Vec3| -> f32 {
            let (x, y, z) = (at.x.floor() as i32, at.y.floor() as i32, at.z.floor() as i32);
            let wet = |x: i32, y: i32, z: i32| sections.fluid_at(x, y, z) || fluids.contains_key(&[x, y, z]);
            if !wet(x, y, z) { return 0.0; }
            if wet(x, y + 1, z) { return 1.0; }
            (y as f32 + 0.9 - (at.y - 0.5)).clamp(0.0, 1.0)
        };
        let prop_reaction = self.prop_reaction;
        // part of each working rotor's drag torque handed back to the body its motor pushes against
        let mut counter_torque: Vec<(i64, Vec3)> = Vec::new();
        let kontras = &mut self.kontras;
        let bodies = &mut self.bodies;

        for (kontra_id, k) in kontras.iter_mut() {
            let b = match bodies.get_mut(k.body) { Some(b) => b, None => continue };
            if b.is_sleeping() { continue; }
            // local weather: eases toward what the game last said over about half a second, so a
            // 20 Hz update or a gust never lands as a step in force
            let wind = match k.wind_target {
                Some(target) => {
                    k.wind_now += (target - k.wind_now) * (dt / 0.5).min(1.0);
                    k.wind_now
                }
                None => wind,
            };

            let mass = b.mass().max(0.01);
            let cap_mass = assembly_mass.get(kontra_id).copied().unwrap_or(mass).max(mass);
            let r = b.rotation();
            let qrot = Quat::from_xyzw(r.x, r.y, r.z, r.w);
            // Rapier velocities and accumulated torque are measured at the center of mass.
            let t = b.center_of_mass();
            let pos = Vec3::new(t.x, t.y, t.z);
            let local_com = b.local_center_of_mass();
            let lv = b.linvel();
            let lin = Vec3::new(lv.x, lv.y, lv.z);
            let av = b.angvel();
            let ang = Vec3::new(av.x, av.y, av.z);

            let density_at = |y: f32| {
                let y = y + self.air_altitude_offset;
                RHO0 * self.atmosphere_scale * self.air_density
                    * (-(y - self.air_sea_level) / self.air_scale_height).exp().clamp(self.air_min_density, 1.25)
            };
            // how wet a propeller is, as one number for all its blades. blade by blade, each one that
            // came round into the water stopped the propeller and the next let it go: a propeller on
            // the water line shook at its blade rate and walked its boat sideways like a paddle wheel
            let prop_wet = if rotor_axis.contains_key(kontra_id) {
                let (mut sum, mut blades) = (0.0f32, 0.0f32);
                for s in &k.aero {
                    if s.propeller <= 0.0 || s.area <= 0.0 { continue; }
                    sum += wet_at(pos + qrot * (s.off - local_com));
                    blades += 1.0;
                }
                if blades > 0.0 { Some(sum / blades) } else { None }
            } else { None };
            let mut net_force = Vec3::ZERO;
            let mut net_torque = Vec3::ZERO;
            let mut radius = 1.0f32;
            let mut wing_area = 0.0f32;
            let mut wing_strength = 0.0f32;
            let mut wing_min = Vec3::splat(f32::INFINITY);
            let mut wing_max = Vec3::splat(f32::NEG_INFINITY);
            for s in &k.aero {
                if s.cl <= 0.0 { continue; }
                wing_area += s.area;
                wing_strength += s.cl * s.area;
                wing_min = wing_min.min(s.off);
                wing_max = wing_max.max(s.off);
            }
            let wing_size = wing_max - wing_min;
            let span = wing_size.x.max(wing_size.z) + 1.0;
            let aspect_ratio = if wing_area > 0.0 {
                (span * span / wing_area).clamp(1.0, 20.0)
            } else { 1.0 };
            // Heavy mode treats disconnected lifting regions as separate wings/tailplanes.
            let mut cluster_id: Vec<usize> = Vec::new();
            let mut cluster_area: Vec<f32> = Vec::new();
            let mut cluster_min: Vec<Vec3> = Vec::new();
            let mut cluster_max: Vec<Vec3> = Vec::new();
            let mut global_span_x = true;
            let mut main_chord = 0.0f32;
            let mut cluster_span: Vec<f32> = Vec::new();
            let mut cluster_span_x: Vec<bool> = Vec::new();
            let mut cluster_mid: Vec<f32> = Vec::new();
            let mut cluster_aspect: Vec<f32> = Vec::new();
            let mut cluster_elliptic: Vec<f32> = Vec::new();
            if k.aero_mode == AeroMode::Extreme {
                cluster_id = vec![usize::MAX; k.aero.len()];
                if k.aero_state.len() != k.aero.len() {
                    k.aero_state.resize(k.aero.len(), AeroPanelState::default());
                }
                for start in 0..k.aero.len() {
                    if k.aero[start].cl <= 0.0 || cluster_id[start] != usize::MAX { continue; }
                    let id = cluster_area.len();
                    cluster_area.push(0.0);
                    cluster_min.push(Vec3::splat(f32::INFINITY));
                    cluster_max.push(Vec3::splat(f32::NEG_INFINITY));
                    let mut queue = VecDeque::from([start]);
                    cluster_id[start] = id;
                    while let Some(i) = queue.pop_front() {
                        let surface = k.aero[i];
                        cluster_area[id] += surface.area;
                        cluster_min[id] = cluster_min[id].min(surface.off);
                        cluster_max[id] = cluster_max[id].max(surface.off);
                        for j in 0..k.aero.len() {
                            if k.aero[j].cl <= 0.0 || cluster_id[j] != usize::MAX { continue; }
                            let d = (k.aero[j].off - surface.off).abs();
                            if d.x + d.y + d.z <= 1.01 {
                                cluster_id[j] = id;
                                queue.push_back(j);
                            }
                        }
                    }
                }
                let main_cluster = cluster_area.iter().enumerate()
                    .max_by(|a, b| a.1.partial_cmp(b.1).unwrap_or(std::cmp::Ordering::Equal))
                    .map(|(i, _)| i).unwrap_or(usize::MAX);
                global_span_x = wing_size.x >= wing_size.z;
                main_chord = if main_cluster != usize::MAX {
                    if global_span_x {
                        (cluster_min[main_cluster].z + cluster_max[main_cluster].z) * 0.5
                    } else {
                        (cluster_min[main_cluster].x + cluster_max[main_cluster].x) * 0.5
                    }
                } else {
                    0.0
                };
                cluster_span = vec![1.0f32; cluster_area.len()];
                cluster_span_x = vec![true; cluster_area.len()];
                cluster_mid = vec![0.0f32; cluster_area.len()];
                cluster_aspect = vec![1.0f32; cluster_area.len()];
                cluster_elliptic = vec![0.0f32; cluster_area.len()];
                for id in 0..cluster_area.len() {
                    let size = cluster_max[id] - cluster_min[id];
                    cluster_span_x[id] = size.x >= size.z;
                    cluster_span[id] = if cluster_span_x[id] { size.x } else { size.z } + 1.0;
                    cluster_mid[id] = if cluster_span_x[id] {
                        (cluster_min[id].x + cluster_max[id].x) * 0.5
                    } else {
                        (cluster_min[id].z + cluster_max[id].z) * 0.5
                    };
                    cluster_aspect[id] = (cluster_span[id] * cluster_span[id] / cluster_area[id].max(0.01))
                        .clamp(1.0, 20.0);
                }
                for (i, surface) in k.aero.iter().enumerate() {
                    let id = cluster_id[i];
                    if id == usize::MAX { continue; }
                    let coord = if cluster_span_x[id] { surface.off.x } else { surface.off.z };
                    let u = (2.0 * (coord - cluster_mid[id]) / cluster_span[id]).clamp(-1.0, 1.0);
                    cluster_elliptic[id] += (1.0 - u * u).sqrt().max(0.20) * surface.area;
                }
            }

            // the way the blades turn is the rotor's turn on its own bearing, not the whole body's spin.
            // an airframe that rolls or yaws added its own rate in, so a slow prop on a turning plane
            // tilted its "spin axis", dropped out of propeller mode or flipped its pitch
            let rel_spin = rotor_relative_spin.get(kontra_id).copied().unwrap_or(0.0);
            let blade_axis = match rotor_axis.get(kontra_id) {
                Some(&(mount, _)) if rel_spin.abs() > 1.0 => mount * rel_spin.signum(),
                _ => Vec3::ZERO,
            };
            // only a body whose blades actually work as a propeller this step has rotor drag to solve
            let mut blades_working = false;
            // what the material gain added to the blades' sideways resultant, taken back after the loop.
            // the gain stands for blade area a block cannot show; a real blade that thin feels a crossflow
            // like an ungained one, so the disk's normal force stays that of plain blocks. with the gain in,
            // a prop ahead of the centre of mass outweighed any tail and stood the plane on its tail
            let mut blade_side = Vec3::ZERO;
            let side_gain = |force: Vec3, axis: Vec3, propeller: f32| -> Vec3 {
                let gain = propeller / 2.0;
                if gain <= 1.0 || axis == Vec3::ZERO { return Vec3::ZERO; }
                (force - axis * force.dot(axis)) * (1.0 - gain.recip())
            };
            match k.aero_mode {
                AeroMode::Low => {
                    // Cheap arcade glide: one upward term, capped well below weight so it cannot hover.
                    let air_vel = lin - wind;
                    let speed = air_vel.length();
                    let bulk = (k.block_offsets.len() as f32).cbrt().max(1.0);
                    net_force -= air_vel * (mass * (0.55 + speed * 0.045) + bulk * 0.18);
                    let horizontal_sq = air_vel.x * air_vel.x + air_vel.z * air_vel.z;
                    net_force.y += (wing_strength * horizontal_sq * 0.0125).min(mass * G * 0.38);
                    net_torque -= ang * (mass * 1.8);
                    // Low keeps its lumped wing but still transfers motor power through propeller blades.
                    if let Some(&(mount, hand)) = rotor_axis.get(kontra_id) {
                        let medium = blade_medium(hand, prop_wet.unwrap_or(0.0));
                        if blade_axis != Vec3::ZERO && medium > 0.02 {
                            let spin_axis = blade_axis;
                            for surface in &k.aero {
                                if surface.propeller <= 0.0 || surface.area <= 0.0 { continue; }
                                let normal = if surface.chunky { mount } else { qrot * surface.normal };
                                let along = normal.dot(spin_axis);
                                if along.abs() <= 0.97 { continue; }
                                let arm = qrot * (surface.off - local_com);
                                radius = radius.max(arm.length());
                                let blade_arm = qrot * (surface.off - rotor_centers[kontra_id]);
                                let blade_radius = (blade_arm-mount*blade_arm.dot(mount)).length().max(0.25);
                                let incidence = (PROP_PITCH/blade_radius).atan()*along.signum()*hand.signum();
                                let force = Self::aero_panel_force(
                                    lin+ang.cross(arm)-wind, normal, surface.area, surface.cd, 2.0 * medium,
                                    density_at(pos.y+arm.y), 1.0, false, None, 0.0, 1.0, incidence, surface.propeller * medium,
                                );
                                net_force += force;
                                net_torque += spin_axis * arm.cross(force).dot(spin_axis);
                                blade_side += side_gain(force, spin_axis, surface.propeller);
                                blades_working = true;
                            }
                        }
                    }
                }
                AeroMode::Correct => {
                    let body_air = lin - wind;
                    let body_speed = body_air.length();
                    if body_speed > 0.05 {
                        let dir = body_air / body_speed;
                        let local_dir = qrot.conjugate() * dir;
                        let h = k.obb.half;
                        let projected = 4.0 * (
                            h.y * h.z * local_dir.x.abs()
                            + h.x * h.z * local_dir.y.abs()
                            + h.x * h.y * local_dir.z.abs()
                        );
                        let body_drag = 0.5 * density_at(pos.y) * body_speed * body_speed
                            * projected.max(1.0) * 0.15;
                        net_force -= dir * body_drag;
                    }

                    // every panel feels the air at its OWN point, spin included, along its OWN normal.
                    // this used to be one averaged panel on the body's centre: a spinning rotor has its
                    // centre on the axis, so it felt no spin at all, and a wing tilted on a bearing
                    // got averaged back to flat. balloons are an envelope, handled further down
                    // Propeller blades keep axial drag; bearing-mounted wings retain their moments.
                    let spin = ang.length();
                    let spin_axis = if blade_axis != Vec3::ZERO { blade_axis }
                        else if spin > 1.0 { ang / spin } else { Vec3::ZERO };
                    let mut spin_torque = 0.0f32;
                    let rotor = rotor_axis.get(kontra_id).map(|r| r.0);
                    let hand = rotor_axis.get(kontra_id).map_or(1.0, |r| r.1);
                    for s in &k.aero {
                        if s.buoy > 0.0 && s.cl <= 0.0 { continue; }
                        if s.area <= 0.0 { continue; }
                        let arm = qrot * (s.off - local_com);
                        radius = radius.max(arm.length());
                        let in_water = match prop_wet { Some(wet) if s.propeller > 0.0 => wet, _ => wet_at(pos + arm) };
                        let point_vel = lin + ang.cross(arm) - wind * (1.0 - in_water);
                        let point_vel = cavitate(point_vel, in_water);
                        // a plate lying flat in the plane it spins in is a propeller blade. blocks
                        // can't be twisted, so it gets a fixed blade pitch, signed so the push always
                        // runs along the spin axis: spin it the other way and it pulls instead.
                        // anything else that spins gets no incidence at all, the 3 degrees a flat
                        // wing uses would be a twist that makes one spin direction stronger
                        // a full block on a spinning prop is a blade lying in the spin plane: that
                        // is how everyone builds a prop out of cubes. as local up it was a paddle
                        // that only fought the motor. a slow one (a flap on a bearing) stays a wing
                        let normal = match rotor {
                            Some(mount) if s.chunky && rotor_relative_spin[kontra_id].abs() > 5.0 => mount,
                            _ => qrot * s.normal,
                        };
                        let along = normal.dot(spin_axis);
                        // a blade is twisted like a real helical prop: the angle falls off with the
                        // radius so every piece of it runs out of pull at the same forward speed,
                        // PROP_PITCH blocks per radian of spin. a flat 0.2 rad plate one block out ran
                        // out at ~12 m/s, slower than any wing needs, so nothing ever took off
                        let medium = blade_medium(hand, in_water);
                        let propelling = rotor.is_some() && rotor_relative_spin[kontra_id].abs() > 1.0
                            && along.abs() > 0.97 && s.propeller > 0.0 && medium > 0.02;
                        // tailplane decalage: a surface well behind the machine's centre of mass along the
                        // flight path flies a bit flatter than the wing. with both at the same angle a flat
                        // tail trims the plane at zero lift and it just dives. measured from the whole
                        // jointed machine: a tail elevator on its own bearing got wing incidence before
                        // and pressed the nose down whatever the stick said
                        let behind = if body_speed > 1.0 {
                            (pos + arm - assembly_com.get(kontra_id).copied().unwrap_or(pos)).dot(body_air / body_speed)
                        } else { 0.0 };
                        let surface_angle = if behind < -1.5 { -0.02 } else { 0.06 };
                        let incidence = match rotor {
                            // a fin or any upright surface gets no built-in angle, that was a constant
                            // sideways push and the plane slowly turned off course
                            None if normal.dot(self_up).abs() < 0.7 => 0.0,
                            None => surface_angle,
                            Some(_) if !propelling => if normal.dot(self_up).abs() < 0.7 { 0.0 } else { surface_angle },
                            Some(_) if along.abs() > 0.97 => {
                                // twisted for the way the motor drives it: turning that way it pushes
                                // out of its bearing, dragged the other way it pushes back in
                                let blade_arm = qrot * (s.off - rotor_centers[kontra_id]);
                                let mount = rotor.unwrap();
                                let radius = (blade_arm - mount * blade_arm.dot(mount)).length().max(0.25);
                                (PROP_PITCH / radius).atan() * along.signum() * hand.signum()
                            }
                            Some(_) => 0.0,
                        };
                        let force = Self::aero_panel_force(
                            point_vel, normal, s.area, s.cd,
                            if propelling { 2.0 * medium } else { s.cl },
                            { let air = density_at(pos.y + arm.y); air + (RHO0 * WATER_AERO - air) * in_water }, aspect_ratio, false, None, 0.0, 1.0, incidence,
                            if propelling { s.propeller * medium } else { 0.0 },
                        );
                        net_force += force;
                        // an airframe feels every panel's lever arm: the tail keeps the nose into the
                        // wind and an elevator on a bearing can lift it. a rotor keeps only the drag
                        // about its own axle, its blades' off-axis pulls cancel round the turn anyway
                        if propelling {
                            spin_torque += arm.cross(force).dot(spin_axis);
                            blade_side += side_gain(force, spin_axis, s.propeller);
                            blades_working = true;
                        }
                        else { net_torque += arm.cross(force); }
                    }
                    net_torque += spin_axis * spin_torque;
                }
                AeroMode::Extreme => {
                    // a body on a bearing that spins it is a rotor, same rules as Correct: its blades lie
                    // across the axle, carry a pitch for the way the motor drives them, and only the part
                    // of its torque along the axle is kept. without them a propeller of full blocks was a
                    // stack of flat plates facing up: next to no pull, and a wobble that turned the plane
                    let spin = ang.length();
                    let spin_axis = if blade_axis != Vec3::ZERO { blade_axis }
                        else if spin > 1.0 { ang / spin } else { Vec3::ZERO };
                    let rotor = rotor_axis.get(kontra_id).map(|r| r.0);
                    let spinning_rotor = rotor.is_some() && rotor_relative_spin[kontra_id].abs() > 5.0;
                    let hand = rotor_axis.get(kontra_id).map_or(1.0, |r| r.1);
                    let mut spin_torque = 0.0f32;
                    const FACE_DIRS: [([i32; 3], Vec3); 6] = [
                        ([1, 0, 0], Vec3::X), ([-1, 0, 0], Vec3::NEG_X),
                        ([0, 1, 0], Vec3::Y), ([0, -1, 0], Vec3::NEG_Y),
                        ([0, 0, 1], Vec3::Z), ([0, 0, -1], Vec3::NEG_Z),
                    ];
                    // a spinning rotor's blocks are blades, which the blade panels below already treat as
                    // thin airfoils. pressing on their faces like a brick's added a bluff disk's drag that
                    // ate the thrust: in extreme a prop pulled backwards at 28 b/s and no plane climbed
                    if let Some(book) = k.hull.as_mut() {
                        if !spinning_rotor {
                            let keys: Vec<[i32; 3]> = book.chunks.keys().copied().collect();
                            for key in keys {
                                for patch in book.chunk_faces(key, &k.block_offsets, &k.block_set) {
                                    let arm = qrot * (patch.off - local_com);
                                    radius = radius.max(arm.length());
                                    let in_water = wet_at(pos + arm);
                                    let point_vel = lin + ang.cross(arm) - wind * (1.0 - in_water);
                                    let rho = density_at(pos.y + arm.y);
                                    let normal = qrot * patch.normal;
                                    let normal_speed = point_vel.dot(normal);
                                    let tangent = point_vel - normal * normal_speed;
                                    let face_cd = if normal_speed >= 0.0 { 0.62 } else { 0.08 };
                                    let pressure = -normal * (0.5 * rho * normal_speed * normal_speed.abs() * face_cd);
                                    let skin = -tangent * (0.5 * rho * tangent.length() * 0.008);
                                    let force = (pressure + skin) * patch.faces;
                                    if force.is_finite() {
                                        net_force += force;
                                        net_torque += arm.cross(force);
                                    }
                                }
                            }
                        }
                    }
                    let plain_blocks: &[[f32; 3]] = if k.hull.is_some() { &[] } else { &k.block_offsets };
                    for off in plain_blocks {
                        if spinning_rotor { break; }
                        let key = [jround(off[0]), jround(off[1]), jround(off[2])];
                        let arm = qrot * (Vec3::from(*off) - local_com);
                        radius = radius.max(arm.length());
                        let in_water = wet_at(pos + arm);
                        let point_vel = lin + ang.cross(arm) - wind * (1.0 - in_water);
                        let rho = density_at(pos.y + arm.y);
                        for (step, local_normal) in FACE_DIRS {
                            let neighbour = [key[0] + step[0], key[1] + step[1], key[2] + step[2]];
                            if k.block_set.contains(&neighbour) { continue; }
                            let normal = qrot * local_normal;
                            let normal_speed = point_vel.dot(normal);
                            let tangent = point_vel - normal * normal_speed;
                            let face_cd = if normal_speed >= 0.0 { 0.62 } else { 0.08 };
                            let pressure = -normal * (0.5 * rho * normal_speed * normal_speed.abs() * face_cd);
                            let skin = -tangent * (0.5 * rho * tangent.length() * 0.008);
                            let force = pressure + skin;
                            if force.is_finite() {
                                net_force += force;
                                if spinning_rotor { spin_torque += arm.cross(force).dot(spin_axis); }
                                else { net_torque += arm.cross(force); }
                            }
                        }
                    }

                    let (surfaces, states) = (&k.aero, &mut k.aero_state);
                    for (index, s) in surfaces.iter().enumerate() {
                        let normal = match rotor {
                            Some(mount) if s.chunky && rotor_relative_spin[kontra_id].abs() > 5.0 => mount,
                            _ => (qrot * s.normal).try_normalize().unwrap_or(Vec3::Y),
                        };
                        let base_arm = qrot * (s.off - local_com);
                        let base_vel = lin + ang.cross(base_arm) - wind;
                        let instant_alpha = if base_vel.length_squared() > 1.0e-5 {
                            let dir = base_vel.normalize();
                            (-dir.dot(normal)).clamp(-1.0, 1.0).asin()
                        } else { 0.0 };

                        let state = &mut states[index];
                        let alpha_response = (dt / 0.09).clamp(0.0, 1.0);
                        state.alpha += (instant_alpha - state.alpha) * alpha_response;
                        let separation_target = if s.cl > 0.0 {
                            ((state.alpha.abs() - 0.22) / 0.38).clamp(0.0, 1.0)
                        } else { 0.0 };
                        let separation_tau = if separation_target > state.separation { 0.07 } else { 0.28 };
                        state.separation += (separation_target - state.separation)
                            * (dt / separation_tau).clamp(0.0, 1.0);

                        // Pressure moves aft as the flow separates. Recompute point velocity at the same
                        // point where force is applied so the wrench keeps the correct energy balance.
                        let flow = (-base_vel).try_normalize().unwrap_or(Vec3::ZERO);
                        let chord = (flow - normal * flow.dot(normal)).try_normalize().unwrap_or(Vec3::ZERO);
                        let arm = base_arm + chord * (0.16 * state.separation);
                        radius = radius.max(arm.length());
                        let in_water = match prop_wet { Some(wet) if s.propeller > 0.0 => wet, _ => wet_at(pos + arm) };
                        let point_vel = lin + ang.cross(arm) - wind * (1.0 - in_water);
                        let point_vel = cavitate(point_vel, in_water);

                        let cluster = cluster_id[index];
                        let panel_span = if cluster != usize::MAX { cluster_span[cluster] } else { 1.0 };
                        let panel_aspect = if cluster != usize::MAX { cluster_aspect[cluster] } else { 1.0 };
                        let coord = if cluster != usize::MAX && cluster_span_x[cluster] { s.off.x } else { s.off.z };
                        let mid = if cluster != usize::MAX { cluster_mid[cluster] } else { 0.0 };
                        let u = (2.0 * (coord - mid) / panel_span).clamp(-1.0, 1.0);
                        let elliptic = if cluster != usize::MAX && cluster_elliptic[cluster] > 0.0 {
                            (1.0 - u * u).sqrt().max(0.20)
                                * cluster_area[cluster] / cluster_elliptic[cluster]
                        } else { 1.0 };

                        let wp = pos + arm;
                        let max_scan = ((panel_span.ceil() as i32) * 2).clamp(2, 16);
                        let mut ground_height = f32::INFINITY;
                        for down in 1..=max_scan {
                            if sections.solid_at(wp.x.floor() as i32, wp.y.floor() as i32 - down, wp.z.floor() as i32) {
                                ground_height = down as f32;
                                break;
                            }
                        }
                        let ground_ratio = (ground_height / panel_span).clamp(0.0, 1.0);
                        let induced_scale = 0.45 + 0.55 * ground_ratio * ground_ratio;
                        let cluster_chord = if cluster != usize::MAX {
                            if global_span_x {
                                (cluster_min[cluster].z + cluster_max[cluster].z) * 0.5
                            } else {
                                (cluster_min[cluster].x + cluster_max[cluster].x) * 0.5
                            }
                        } else { main_chord };
                        // Split left/right wing halves share their chord station and remain main wings.
                        // A smaller region well fore/aft becomes a stabilizer with a little downforce.
                        let along = normal.dot(spin_axis);
                        let medium = blade_medium(hand, in_water);
                        let propelling = rotor.is_some() && rotor_relative_spin[kontra_id].abs() > 1.0
                            && along.abs() > 0.97 && s.propeller > 0.0 && medium > 0.02;
                        // a stabilizer is a smaller region well fore/aft of the main wing ON THIS BODY, or, as in
                        // correct, a surface well behind the body's centre along the flight path. a plane whose
                        // wings sit on their own jointed bodies has only the tailplane on its fuselage, and that
                        // tailplane was taken for the main wing: wing incidence on the tail and a dive
                        let body_air = lin - wind;
                        let behind = if body_air.length() > 1.0 {
                            (pos + base_arm - assembly_com.get(kontra_id).copied().unwrap_or(pos)).dot(body_air.normalize())
                        } else { 0.0 };
                        let stabilizer = (cluster_chord - main_chord).abs() > 1.5 || behind < -1.5;
                        let incidence = match rotor {
                            None => if stabilizer { -0.055 } else { 0.06 },
                            Some(_) if !propelling => if normal.dot(self_up).abs() < 0.7 { 0.0 }
                                else if behind < -1.5 { -0.055 } else { 0.06 },
                            Some(_) if along.abs() > 0.97 => {
                                let blade_arm = qrot * (s.off - rotor_centers[kontra_id]);
                                let mount = rotor.unwrap();
                                let blade_radius = (blade_arm - mount * blade_arm.dot(mount)).length().max(0.25);
                                (PROP_PITCH / blade_radius).atan() * along.signum() * hand.signum()
                            }
                            Some(_) => 0.0,
                        };
                        let force = Self::aero_panel_force(
                            point_vel, normal, s.area * elliptic, s.cd,
                            if propelling { 2.0 * medium } else { s.cl },
                            { let air = density_at(pos.y + arm.y); air + (RHO0 * WATER_AERO - air) * in_water }, panel_aspect, true,
                            // the lagged angle is a wing's dynamic stall. a blade sweeps round fifty times a
                            // second and spun up into its own lag: the prop chattered between 0 and 46 rad/s
                            if propelling { None } else { Some(state.alpha) }, state.separation, induced_scale, incidence,
                            if propelling { s.propeller * medium } else { 0.0 },
                        );
                        net_force += force;
                        if propelling {
                            spin_torque += arm.cross(force).dot(spin_axis);
                            blade_side += side_gain(force, spin_axis, s.propeller);
                            blades_working = true;
                        }
                        else { net_torque += arm.cross(force); }
                    }
                    net_torque += spin_axis * spin_torque;
                }
            }

            // The material gain is there for thrust and the drag the motor pays, both taken per blade above.
            // The sideways resultant of a disk meeting the air at an angle is only the asymmetry between
            // blades, and multiplying it by the full lift gain made a nine block prop push sideways as
            // hard as a whole wing: 36% of its thrust at 8 degrees, a canard on the nose that looped every
            // tractor plane. It keeps the gain profile drag gets, about thrust times angle like a real prop
            net_force -= blade_side;

            // Balloon blocks are a bulky envelope, not a flat wing. This damps vertical bobbing and
            // sideways drift without inventing a fake stabilizing force.
            let mut balloon_area = 0.0f32;
            let mut balloon_volume = 0.0f32;
            let mut balloon_cd_area = 0.0f32;
            let mut balloon_center = Vec3::ZERO;
            for s in &k.aero {
                if s.buoy <= 0.0 || s.area <= 0.0 { continue; }
                balloon_area += s.area;
                balloon_volume += s.buoy * s.area;
                balloon_cd_area += s.cd.max(0.15) * s.area;
                balloon_center += s.off * s.area;
            }
            if balloon_area > 0.0 {
                let arm = qrot * (balloon_center / balloon_area - local_com);
                radius = radius.max(arm.length());
                let envelope_vel = lin + ang.cross(arm) - wind;
                let speed = envelope_vel.length();
                if speed > 0.05 {
                    let cd = (balloon_cd_area / balloon_area).clamp(0.15, 1.5);
                    let cross_section = balloon_area.max(balloon_volume.powf(2.0 / 3.0));
                    let drag = -envelope_vel / speed
                        * (0.5 * density_at(pos.y + arm.y) * speed * speed * cross_section * cd);
                    net_force += drag;
                    if k.aero_mode != AeroMode::Low { net_torque += arm.cross(drag); }
                }
            }

            // With no balloon the aerodynamic wrench must be passive. Lift may redirect motion and drag
            // may remove it, but numerical aggregation is never allowed to manufacture kinetic energy.
            let aero_power = net_force.dot(lin - wind) + net_torque.dot(ang);
            if aero_power > 1.0e-4 {
                let denom = (lin - wind).length_squared() + ang.length_squared();
                if denom > 1.0e-6 {
                    let correction = aero_power / denom;
                    net_force -= (lin - wind) * correction;
                    net_torque -= ang * correction;
                }
            }

            // A light rotor's blade load changes steeply with RPM. Applied explicitly it overshoots every
            // step and the prop flips between two speeds (54/66, 39/105 rad/s): the thrust shakes and a
            // windmilling prop never settles. Integrate the axial part linearly implicit instead: read
            // the slope dτ/dω from a second look at the blades with a nudged spin and take the step the
            // end-of-step load allows. Only a stabilising slope is used, it can never add energy.
            if blades_working && rel_spin.abs() > 1.0 {
                if let Some(&(_, hand)) = rotor_axis.get(kontra_id) {
                    // the turning direction's own axis: spin is positive along it and the blade twist
                    // is read the same way the force loop above reads it
                    let axis = blade_axis;
                    let center = rotor_centers[kontra_id];
                    let extreme = k.aero_mode == AeroMode::Extreme;
                    // in water the load is six times steeper. read with air's density the slope was a sixth
                    // of the real one, the step overshot, and a propeller in water flipped between a
                    // standstill and ten radians a second every four ticks (owner's boat, 2026-11-11)
                    let wet = prop_wet.unwrap_or(0.0);
                    let rho = { let air = density_at(pos.y); air + (RHO0 * WATER_AERO - air) * wet };
                    let nudge = (rel_spin.abs() * 0.02).max(0.5);
                    let base = Self::blade_axial_torque(&k.aero, qrot, local_com, center, lin, ang,
                        wind, axis, hand, rho, extreme, wet, CAVITATION_SPEED);
                    let nudged = Self::blade_axial_torque(&k.aero, qrot, local_com, center, lin,
                        ang + axis * nudge, wind, axis, hand, rho, extreme, wet, CAVITATION_SPEED);
                    // a rising slope is left explicit: it is the stalled blade braking harder as it slows,
                    // which the zero guard below keeps from overshooting
                    let slope = ((nudged - base) / nudge).min(0.0);
                    let inv_inertia = axis.dot(b.mass_properties().effective_world_inv_inertia * axis);
                    if inv_inertia > 0.0 {
                        // end-of-step spin with the blades linearised and the engine's velocity motor
                        // (target, torque per rad/s, torque cap) acting on the same axis. at a steady
                        // speed the correction is zero, so the real load is untouched
                        let spin = ang.dot(axis);
                        let (target, damping, max_force) = rotor_drive.get(kontra_id)
                            .map_or((0.0, 0.0, 0.0), |d| (d.0.dot(axis), d.1, d.2));
                        let along = net_torque.dot(axis);
                        let rate = (inv_inertia * dt).recip();
                        let residual = |next: f32| {
                            let motor = (damping * (target - next)).clamp(-max_force, max_force);
                            rate * (next - spin) - along - slope * (next - spin) - motor
                        };
                        let reach = along.abs() * inv_inertia * dt + max_force * inv_inertia * dt + 1.0;
                        let (mut low, mut high) = (spin - reach, spin + reach);
                        for _ in 0..30 {
                            let mid = 0.5 * (low + high);
                            if residual(mid) > 0.0 { high = mid; } else { low = mid; }
                        }
                        // the blade twist follows the spin's sign, so the linear model ends at zero. it may
                        // brake the prop to a stop, never carry it through into the other direction
                        let next = 0.5 * (low + high);
                        // the blade load that lands the rotor on that end-of-step speed
                        let blades = if next * spin < 0.0 {
                            let motor = (damping * target).clamp(-max_force, max_force);
                            -rate * spin - motor
                        } else {
                            along + slope * (next - spin)
                        };
                        net_torque += axis * (blades - along);
                    }
                }
            }

            let force_cap = cap_mass * G * 12.0;
            let torque_cap = cap_mass * G * radius * 8.0;
            let aero_scale = (force_cap / net_force.length().max(force_cap))
                .min(torque_cap / net_torque.length().max(torque_cap));
            net_force *= aero_scale;
            net_torque *= aero_scale;

            let mut buoy_force = 0.0f32;
            let mut buoy_center = Vec3::ZERO;
            for s in &k.aero {
                let capacity = s.buoy * s.area;
                if capacity <= 0.0 { continue; }
                let arm = qrot * (s.off - local_com);
                let force = G * capacity * (density_at(pos.y + arm.y) / RHO0);
                buoy_force += force;
                buoy_center += arm * force;
            }
            if buoy_force > 0.0 {
                let force = Vec3::Y * buoy_force;
                let arm = buoy_center / buoy_force;
                net_force += force;
                if k.aero_mode != AeroMode::Low { net_torque += arm.cross(force); }
            }

            // One scale preserves the force/torque relationship. Clamping them separately can turn a
            // zero-work lift force into a positive-work motor.
            let final_scale = (force_cap / net_force.length().max(force_cap))
                .min(torque_cap / net_torque.length().max(torque_cap));
            net_force *= final_scale;
            net_torque *= final_scale;
            // wake_up false: the body is already awake (sleepers are skipped above), and a strong wake
            // here would restart rapier's sleep timer every step. a floater resting on water or a hull
            // standing in wind then never sleeps and costs a full solve forever. a body the force
            // really moves stays awake on its own velocity
            if net_force.is_finite() { b.add_force(net_force, false); }
            if net_torque.is_finite() { b.add_torque(net_torque, false); }
            // the motor turns the prop against this drag and pushes the airframe the other way just as
            // hard. game props turn several times slower than real ones for the same power, so that
            // reaction is several times larger than on a real aircraft and ate half the ailerons.
            // prop_reaction keeps that share of it (1 = all); the rest is handed back to the airframe
            // only while the motor really drives the prop its own way: an unpowered prop has no motor
            // reaction to soften, and the hand-back never exceeds what the motor can push
            if prop_reaction < 1.0 && blades_working && blade_axis != Vec3::ZERO {
                if let (Some(&parent), Some(&(target, _, max_force))) = (rotor_parent.get(kontra_id), rotor_drive.get(kontra_id)) {
                    let load = (-net_torque.dot(blade_axis)).clamp(0.0, max_force);
                    if target.dot(blade_axis) > 0.0 && load.is_finite() {
                        counter_torque.push((parent, blade_axis * load * (1.0 - prop_reaction)));
                    }
                }
            }
        }
        for (parent, torque) in counter_torque {
            if let Some(b) = kontras.get(&parent).and_then(|k| bodies.get_mut(k.body)) {
                b.add_torque(torque, true);
            }
        }
    }

    // real airfoil aerodynamics, per tagged block (flight-sim grade), plus a hot-air balloon.
    //   WING (cl>0): each block is a little wing. it feels the air at ITS OWN point (body vel + spin×arm),
    //     derives an angle of attack from its facing, a lift coefficient that STALLS past ~45° (so lift is
    //     bounded — no runaway), lift ⟂ to the flow + quadratic drag, applied AT the block → the craft
    //     pitches/rolls by HOW you place the wings. lift magnitude scales with the BODY's airspeed² (not the
    //     per-point speed) so a spin can't pump it. zero airspeed → zero lift (a parked wool build just sits).
    //   BALLOON (buoy>0): hot-air style. steady up-force = G·capacity·airDensity(y), NOT capped → it RISES,
    //     but the air thins with altitude so it slows and STOPS at the density-altitude where lift == weight.
    //   STABILITY (the part that was missing): net aero force/torque are clamped each step so they can't
    //     out-muscle the body's momentum (kinetic clamp + hard cap), plus self-right + spin-kill, plus the
    //     velocity clamp in step(). it can glide and tilt, but it can't launch to space or spin out.
    #[allow(dead_code)]
    fn apply_aero_old(&mut self, dt: f32) {
        if dt <= 0.0 { return; }
        const G:          f32 = 28.0;  // = world gravity magnitude
        const LIFT_K:     f32 = 0.8;   // wing lift per (area·Cl·bodySpeed²)
        const DRAG_K:     f32 = 0.15;  // air resistance per (area·cd·pointSpeed²)
        const BIAS:       f32 = 0.12;  // ~7° built-in wing incidence → some lift in level flight
        const VDAMP:      f32 = 2.0;   // vertical velocity damping → settles the bob / eases the balloon
        const RIGHT:      f32 = 2.0;   // GENTLE self-right — lets the wing pitch into a glide, just stops tumbling
        const SPIN_KILL:  f32 = 7.0;   // angular damping → the airfoil torque can't wind into a spin-out
        const SEA_Y:      f32 = 64.0;  // altitude where air is "full"
        const AIR_SPAN:   f32 = 320.0; // blocks over which air density thins to MIN_AIR
        const MIN_AIR:    f32 = 0.10;  // thin but never zero

        let wind    = self.wind;
        let kontras = &self.kontras;       // disjoint field borrows — immutable kontras + mutable bodies
        let bodies  = &mut self.bodies;

        for k in kontras.values() {
            // aero ONLY. buoyancy used to live here too as a whole-body up-shove of 1.0 displaced
            // mass per submerged block — blind to the block's actual mass, to buoyancy_volume and to
            // water_density. apply_water already does it properly per block, so every wet build was
            // getting buoyancy TWICE and the dumb copy won: grass (mass 0.506, displaced 1.0) got
            // about two gravities upward and shot out of the water like a cannon.
            if k.aero.is_empty() { continue; }

            let b = match bodies.get_mut(k.body) { Some(b) => b, None => continue };
            if b.is_sleeping() { continue; }

            let mass = b.mass().max(0.01);
            let r = b.rotation();
            let q = Quat::from_xyzw(r.x, r.y, r.z, r.w);
            let t = b.translation();
            let lv = b.linvel(); let lin = Vec3::new(lv.x, lv.y, lv.z);
            let av = b.angvel(); let ang = Vec3::new(av.x, av.y, av.z);
            let pos = Vec3::new(t.x, t.y, t.z);

            let rel_body   = lin - wind;          // the craft's airspeed (drives lift magnitude)
            let body_speed = rel_body.length();
            let alt = (1.0 - (pos.y - SEA_Y).max(0.0) / AIR_SPAN).clamp(MIN_AIR, 1.0); // air density up high

            let mut r_max = 1.0f32;

            // ── WING: the WHOLE wool region as ONE airfoil (per-wing, not per-block) ──
            // aggregate every aero block into a single wing: total area, area-weighted CENTRE (= centre of
            // lift), and averaged facing. the lift is one force at that centre — and add_force_at_point
            // turns its offset from the body's CENTER OF MASS (built from the per-block masses) into
            // pitch/roll → the craft trims and GLIDES (descends drifting forward) instead of bobbing.
            let mut lift_area = 0.0f32; // Σ cl·area
            let mut drag_area = 0.0f32; // Σ cd·area
            let mut wing_area = 0.0f32; // Σ area of lifting blocks
            let mut a_sum     = 0.0f32; // Σ area of all aero blocks (for the centroid)
            let mut cent      = Vec3::ZERO;
            let mut n_sum     = Vec3::ZERO;
            for s in &k.aero {
                lift_area += s.cl * s.area;
                drag_area += s.cd * s.area;
                a_sum     += s.area;
                cent      += s.off * s.area;
                if s.cl > 0.0 { wing_area += s.area; n_sum += s.normal * s.area; }
            }
            if a_sum > 0.0 && (lift_area > 0.0 || drag_area > 0.0) {
                let center_local = cent / a_sum;
                r_max = r_max.max(center_local.length());
                let arm  = q * center_local;
                let v_pt = lin + ang.cross(arm) - wind;     // airflow at the wing centre (includes spin)
                let sp   = v_pt.length();
                if sp > 1.0e-2 {
                    let v_dir = v_pt / sp;
                    let mut lift = Vec3::ZERO;
                    // lift: airfoil ⟂ to the flow, Cl stalls past ~45°; magnitude from BODY airspeed²
                    if wing_area > 0.0 && body_speed > 0.3 {
                        let n = (q * n_sum).try_normalize().unwrap_or(q * Vec3::Y);
                        let sin_a = (-v_dir.dot(n)).clamp(-1.0, 1.0);
                        let cl_eff = (lift_area / wing_area) * (2.0 * (sin_a.asin() + BIAS)).sin();
                        let perp = n - n.dot(v_dir) * v_dir;
                        if perp.length_squared() > 1.0e-5 {
                            lift = perp.normalize() * (LIFT_K * wing_area * cl_eff * body_speed * body_speed * alt);
                        }
                    }
                    // cap LIFT *below* weight → wings can NEVER hold altitude or fling the craft up: gravity
                    // always wins, so it GLIDES DOWN (descends drifting forward) — no bobbing, no launch, no
                    // overspeed. forward drift comes from the lift's horizontal part.
                    let lift_cap = 0.85 * mass * G;
                    if lift.length() > lift_cap { lift = lift.normalize() * lift_cap; }
                    // drag opposes the flow but is clamped so it can only BLEED speed, never reverse it
                    let mut drag = v_pt * (-DRAG_K * drag_area * sp);
                    let drag_cap = 0.5 * mass * sp / dt.max(1.0e-4);
                    if drag.length() > drag_cap { drag = drag.normalize() * drag_cap; }
                    let fw = lift + drag;
                    if fw.is_finite() && fw.length() > 1.0e-4 { b.add_force_at_point(fw, pos + arm, true); }
                }
            }

            // ── BALLOON: hot-air buoyancy. up = G·capacity·airDensity, NOT capped → rises, but density
            // falls with altitude → STOPS where lift == weight. at the balloon centroid → self-rights. ──
            let mut buoy_cap = 0.0f32;
            let mut buoy_cent = Vec3::ZERO;
            for s in &k.aero { let bw = s.buoy * s.area; buoy_cap += bw; buoy_cent += s.off * bw; }
            if buoy_cap > 0.0 {
                let bc = buoy_cent / buoy_cap;
                r_max = r_max.max(bc.length());
                b.add_force_at_point(Vec3::new(0.0, G * buoy_cap * alt, 0.0), pos + q * bc, true);
            }

            // ── vertical velocity damping (settles the bob, eases the balloon onto its altitude) ──
            let vy_damp = -VDAMP * mass * rel_body.y;
            if vy_damp.is_finite() && vy_damp.abs() > 1.0e-4 { b.add_force(Vec3::new(0.0, vy_damp, 0.0), true); }

            // ── self-right + spin-kill: GENTLE — strong enough to keep it from tumbling, weak enough that
            // the wing's CoM torque can still pitch it into a glide. ──
            let mut torque = (q * Vec3::Y).cross(Vec3::Y) * (RIGHT * mass) - ang * (SPIN_KILL * mass);
            let max_t = G * mass * r_max * 0.6;
            if torque.length() > max_t && max_t > 0.0 { torque = torque.normalize() * max_t; }
            if torque.is_finite() && torque.length() > 1.0e-4 { b.add_torque(torque, true); }
        }
    }

    pub fn spawn_kontraktion_with_id(
        &mut self, id: i64, block_positions: &[[i32; 3]], masses: &[f32], light_count: usize,
        world_pos: [f32; 3],
    ) {
        if block_positions.is_empty() { return; }

        let total_mass: f32 = masses.iter().sum::<f32>().max(1.0);
        // cx/cy/cz used for shape-building only (centroid in blockCoord space)
        let cx = block_positions.iter().zip(masses.iter())
            .map(|(p, &m)| (p[0] as f32 + 0.5) * m).sum::<f32>() / total_mass;
        let cy = block_positions.iter().zip(masses.iter())
            .map(|(p, &m)| (p[1] as f32 + 0.5) * m).sum::<f32>() / total_mass;
        let cz = block_positions.iter().zip(masses.iter())
            .map(|(p, &m)| (p[2] as f32 + 0.5) * m).sum::<f32>() / total_mass;

        // spawn at Java-computed world centroid so shapes are at correct world positions from tick 1
        // without this the body sits at Rust's local cx (near 0,0,0) for 1-2 ticks → glitches
        let rb = RigidBodyBuilder::dynamic()
            // a spinning rotor or wheel resists being tipped, like a real one. rapier solves it implicitly
            .gyroscopic_forces_enabled(false)
            .translation(Vec3::new(world_pos[0], world_pos[1], world_pos[2]))
            .ccd_enabled(true)
            .linear_damping(0.08*self.atmosphere_scale)
            .angular_damping(0.14*self.atmosphere_scale)
            .sleeping(false)
            .build();
        let body_handle = self.bodies.insert(rb);
        if let Some(b) = self.bodies.get_mut(body_handle) {
            let act = b.activation_mut();
            act.normalized_linear_threshold = 0.02;
            act.angular_threshold = 0.02;
            act.time_until_sleep = 1.0;
            (act.buzz_gate, act.buzz_reach) = buzz_gate();
            // rotors and wheels live past rapier's 45 degrees-per-step cap
            b.set_allow_fast_rotation(true);
        }

        let offsets: Vec<[f32; 3]> = block_positions.iter()
            .map(|p| [p[0] as f32 + 0.5 - cx, p[1] as f32 + 0.5 - cy, p[2] as f32 + 0.5 - cz])
            .collect();

        // one cuboid collider per block at its fixed local offset — frame never recomputed.
        // per-block masses sum to total_mass; Rapier derives body mass + COM from the colliders
        let (col_handles, hull_book) = self.spawn_block_colliders(body_handle, &offsets, masses, total_mass);

        // MUST be jround(offset) basis like everything else (add/remove/split/aero occlusion all key
        // that way). raw world positions here meant: any block placed later landed thousands of cells
        // "away" in the set → connectivity called it a far component → collider dropped + phantom split.
        // that was the "freshly spawned kontra has no collision in some spots" one. fuck.
        let block_set: HashSet<[i32; 3]> = offsets.iter()
            .map(|o| [jround(o[0]), jround(o[1]), jround(o[2])])
            .collect();

        self.kontras.insert(id, KontraKtion {
            id,
            body: body_handle,
            colliders: col_handles,
            hull: hull_book,
            reach: Vec3::ZERO,
            reach_dirty: true,
            multi_piece: true,
            frozen_motion: None,
            block_offsets: offsets,
            block_set,
            break_mode: BreakMode::Bounce,
            pending_fragments: Vec::new(),
            obb: Obb::unit_block(Vec3::new(cx, cy, cz)),
            last_impact_force: 0.0,
            light_block_count: light_count,
            aero: Vec::new(),
            aero_state: Vec::new(),
            aero_mode: AeroMode::Correct,
            aligned: false,
            rest_time: REPARK_SECONDS,
            buoy_volumes: HashMap::new(),
            air_cells: Vec::new(),
            air_mouths: Vec::new(),
            rail_bed: None,
            air_volume: 1.0,
            flood: 0.0,
            wheel_axle: None,
            wheel_radius: 0.0,
            wheel_collider: None,
            held_force: Vec3::ZERO,
            held_torque: Vec3::ZERO,
            pushed: false,
            buoy_scale: 1.0,
            submerged: 0.0,
            wind_target: None,
            wind_now: Vec3::ZERO,
        });
        self.flush_hull(id);
    }

    pub fn spawn_kontraktion_from_offsets(
        &mut self, id: i64, offsets: Vec<[f32; 3]>, masses: &[f32], light_count: usize,
        world_pos: [f32; 3],
    ) {
        if offsets.is_empty() { return; }

        let total_mass: f32 = masses.iter().sum::<f32>().max(1.0);
        let rb = RigidBodyBuilder::dynamic()
            // a spinning rotor or wheel resists being tipped, like a real one. rapier solves it implicitly
            .gyroscopic_forces_enabled(false)
            .translation(Vec3::new(world_pos[0], world_pos[1], world_pos[2]))
            .ccd_enabled(true)
            .linear_damping(0.08*self.atmosphere_scale)
            .angular_damping(0.14*self.atmosphere_scale)
            .sleeping(false)
            .build();
        let body_handle = self.bodies.insert(rb);
        if let Some(b) = self.bodies.get_mut(body_handle) {
            let act = b.activation_mut();
            act.normalized_linear_threshold = 0.02;
            act.angular_threshold = 0.02;
            act.time_until_sleep = 1.0;
            (act.buzz_gate, act.buzz_reach) = buzz_gate();
            // rotors and wheels live past rapier's 45 degrees-per-step cap
            b.set_allow_fast_rotation(true);
        }

        let (col_handles, hull_book) = self.spawn_block_colliders(body_handle, &offsets, masses, total_mass);

        let block_set: HashSet<[i32; 3]> = offsets.iter()
            .map(|o| [jround(o[0]), jround(o[1]), jround(o[2])])
            .collect();

        self.kontras.insert(id, KontraKtion {
            id,
            body: body_handle,
            colliders: col_handles,
            hull: hull_book,
            reach: Vec3::ZERO,
            reach_dirty: true,
            multi_piece: true,
            frozen_motion: None,
            block_offsets: offsets,
            block_set,
            break_mode: BreakMode::Bounce,
            pending_fragments: Vec::new(),
            obb: Obb::unit_block(Vec3::ZERO),
            last_impact_force: 0.0,
            light_block_count: light_count,
            aero: Vec::new(),
            aero_state: Vec::new(),
            aero_mode: AeroMode::Correct,
            aligned: false,
            rest_time: REPARK_SECONDS,
            buoy_volumes: HashMap::new(),
            air_cells: Vec::new(),
            air_mouths: Vec::new(),
            rail_bed: None,
            air_volume: 1.0,
            flood: 0.0,
            wheel_axle: None,
            wheel_radius: 0.0,
            wheel_collider: None,
            held_force: Vec3::ZERO,
            held_torque: Vec3::ZERO,
            pushed: false,
            buoy_scale: 1.0,
            submerged: 0.0,
            wind_target: None,
            wind_now: Vec3::ZERO,
        });
        self.flush_hull(id);
    }

    fn spawn_block_colliders(&mut self, body: RigidBodyHandle, offsets: &[[f32; 3]], masses: &[f32],
                             total_mass: f32) -> (Vec<ColliderHandle>, Option<Box<HullBook>>) {
        let mass_of = |i: usize| masses.get(i).copied().unwrap_or(total_mass / offsets.len() as f32).max(0.01);
        if offsets.len() >= self.hull_min_blocks {
            let cells = (0..offsets.len()).map(|i| HullCell::plain(mass_of(i))).collect();
            return (Vec::new(), Some(Box::new(HullBook::new(offsets, cells))));
        }
        let mut handles = Vec::with_capacity(offsets.len());
        for (i, off) in offsets.iter().enumerate() {
            handles.push(self.colliders.insert_with_parent(block_collider(*off, mass_of(i)), body, &mut self.bodies));
        }
        (handles, None)
    }

    // rebuild the chunk colliders a block edit dirtied. handles get reused so the contacts of every
    // untouched material in the chunk stay alive, and a chunk that went empty just drops out
    pub(crate) fn flush_hull(&mut self, id: i64) {
        let Some(k) = self.kontras.get_mut(&id) else { return };
        let body = k.body;
        let Some(book) = k.hull.as_mut() else { return };
        if book.dirty.is_empty() { return; }
        // an edit opens or closes faces of the neighbouring chunks too
        for chunk in book.chunks.values_mut() { chunk.faces = None; }
        let dirty: Vec<[i32; 3]> = book.dirty.drain().collect();
        for key in dirty {
            let built = book.build_chunk(key, &k.block_offsets);
            let chunk = book.chunks.entry(key).or_default();
            let mut old = std::mem::take(&mut chunk.colliders);
            chunk.probes.clear();
            chunk.lumps = None;
            for part in built {
                chunk.probes.extend_from_slice(&part.probes);
                let handle = match old.pop() {
                    Some(handle) => {
                        if let Some(c) = self.colliders.get_mut(handle) {
                            c.set_shape(SharedShape::compound(part.shapes));
                            c.set_friction(part.friction);
                            c.set_restitution(part.restitution);
                            c.set_mass_properties(part.mass_props);
                        }
                        handle
                    }
                    None => {
                        let collider = ColliderBuilder::new(SharedShape::compound(part.shapes))
                            .mass_properties(part.mass_props)
                            .friction(part.friction).restitution(part.restitution)
                            .collision_groups(InteractionGroups::new(GROUP_KONTRA, GROUP_TERRAIN | GROUP_KONTRA | GROUP_RAGDOLL, InteractionTestMode::And))
                            .active_events(ActiveEvents::COLLISION_EVENTS)
                            .active_hooks(ActiveHooks::FILTER_CONTACT_PAIRS | ActiveHooks::MODIFY_SOLVER_CONTACTS)
                            .build();
                        self.colliders.insert_with_parent(collider, body, &mut self.bodies)
                    }
                };
                chunk.colliders.push(handle);
            }
            for handle in old { self.colliders.remove(handle, &mut self.islands, &mut self.bodies, false); }
        }
        k.colliders = book.chunks.values().flat_map(|c| c.colliders.iter().copied()).collect();
        if let Some(b) = self.bodies.get_mut(body) {
            b.recompute_mass_properties_from_colliders(&self.colliders);
        }
    }

    // a body that grew past the line trades its per-block colliders for chunks, keeping every block's
    // mass and material. only ever this way: shrinking back would rebuild contacts for nothing
    fn adopt_hull(&mut self, id: i64) {
        let Some(k) = self.kontras.get_mut(&id) else { return };
        if k.hull.is_some() || k.block_offsets.len() < self.hull_min_blocks { return; }
        let mut cells = Vec::with_capacity(k.colliders.len());
        let mut customs: Vec<(usize, Vec<(Pose, SharedShape)>)> = Vec::new();
        for (index, handle) in k.colliders.iter().enumerate() {
            let Some(c) = self.colliders.get(*handle) else { cells.push(HullCell::plain(1.0)); continue };
            let mut cell = HullCell::plain(c.mass().max(0.01));
            cell.friction = c.friction();
            cell.restitution = c.restitution();
            cell.enabled = c.is_enabled();
            let unit_cube = c.shape().as_cuboid().is_some_and(|b| (b.half_extents - Vec3::splat(0.5)).abs().max_element() < 1.0e-5);
            let off = Vec3::from(k.block_offsets[index]);
            let pose = c.position_wrt_parent().copied().unwrap_or_default();
            if !unit_cube || (pose.translation - off).abs().max_element() > 1.0e-5 {
                let local = Pose::from_translation(-off) * pose;
                // a micro cell is a compound already, and a hull chunk is one too. parry aborts the
                // whole process on a compound inside a compound, so the cell comes apart into its boxes
                let parts = match c.shape().as_compound() {
                    Some(compound) => compound.shapes().iter().map(|(part, shape)| (local * *part, shape.clone())).collect(),
                    None => vec![(local, c.shared_shape().clone())],
                };
                customs.push((index, parts));
            }
            cells.push(cell);
        }
        let mut book = HullBook::new(&k.block_offsets, cells);
        for (index, parts) in customs { book.set_custom(index, parts); }
        let handles = std::mem::take(&mut k.colliders);
        k.hull = Some(Box::new(book));
        for handle in handles { self.colliders.remove(handle, &mut self.islands, &mut self.bodies, false); }
        self.flush_hull(id);
    }

    // held pushes, then the Java pusher. runs after water + aero so the pusher sees what khysics
    // already did to the body this step (state[35..38]) and can cancel or add to it
    fn apply_pushes(&mut self, dt: f32) {
        let pusher = PUSHER.load(std::sync::atomic::Ordering::Acquire);
        let gravity = self.gravity;
        for k in self.kontras.values() {
            if k.held_force == Vec3::ZERO && k.held_torque == Vec3::ZERO && !(k.pushed && pusher != 0) {
                continue;
            }
            let b = match self.bodies.get_mut(k.body) { Some(b) => b, None => continue };
            if !b.is_dynamic() { continue; }
            if k.held_force != Vec3::ZERO { b.add_force(k.held_force, true); }
            if k.held_torque != Vec3::ZERO { b.add_torque(k.held_torque, true); }
            if !(k.pushed && pusher != 0) { continue; }

            let state = body_state(b, k, gravity, dt);
            let mut out = [0f32; 6];
            // SAFETY: PUSHER only ever holds a PushFn stored by koper_khysics_set_pusher. the Java
            // side catches every Throwable, an exception never unwinds through here
            let f: PushFn = unsafe { std::mem::transmute::<usize, PushFn>(pusher) };
            f(k.id, state.as_ptr(), out.as_mut_ptr());
            let force = Vec3::new(out[0], out[1], out[2]);
            let torque = Vec3::new(out[3], out[4], out[5]);
            // a NaN from Java would poison the body for good — drop it, the rescue pass is for solver bugs
            if force.is_finite() && force != Vec3::ZERO { b.add_force(force, true); }
            if torque.is_finite() && torque != Vec3::ZERO { b.add_torque(torque, true); }
        }
    }

    pub fn set_block_mass(&mut self, id: i64, offset: [f32; 3], mass: f32) {
        if !mass.is_finite() { return; }
        let Some(k) = self.kontras.get_mut(&id) else { return };
        let body = k.body;
        if let Some(book) = k.hull.as_mut() {
            let Some(idx) = book.find_exact(&k.block_offsets, offset) else { return };
            book.cells[idx].mass = mass.max(0.01);
            book.touch(offset);
        } else {
            let Some(idx) = k.block_offsets.iter().position(|o|
                *o == offset) else { return };
            let handle = k.colliders[idx];
            if let Some(c) = self.colliders.get_mut(handle) { c.set_mass(mass.max(0.01)); }
        }
        if let Some(b) = self.bodies.get_mut(body) { b.wake_up(true); }
        self.clear_joint_warmstarts_for_body(id);
    }

    pub fn get_velocity(&self, id: i64) -> Option<[f32; 3]> {
        let b = self.bodies.get(self.kontras.get(&id)?.body)?;
        let v = b.linvel();
        Some([v.x, v.y, v.z])
    }

    pub fn get_transform(&self, id: i64) -> Option<([f32; 3], [f32; 4])> {
        let b = self.bodies.get(self.kontras.get(&id)?.body)?;
        let t = b.translation();
        let r = b.rotation();
        Some(([t.x, t.y, t.z], [r.x, r.y, r.z, r.w]))
    }

    pub fn apply_force(&mut self, id: i64, f: [f32; 3]) {
        if let Some(k) = self.kontras.get(&id) {
            if let Some(b) = self.bodies.get_mut(k.body) {
                b.add_force(Vec3::new(f[0], f[1], f[2]), true);
            }
        }
    }

    pub fn apply_torque(&mut self, id: i64, t: [f32; 3]) {
        if let Some(k) = self.kontras.get(&id) {
            if let Some(b) = self.bodies.get_mut(k.body) {
                b.add_torque(Vec3::new(t[0], t[1], t[2]), true);
            }
        }
    }

    pub fn apply_impulse(&mut self, id: i64, imp: [f32; 3]) {
        if let Some(k) = self.kontras.get(&id) {
            if let Some(b) = self.bodies.get_mut(k.body) {
                b.apply_impulse(Vec3::new(imp[0], imp[1], imp[2]), true);
            }
        }
    }

    // whack one part of a jointed machine and the joint has to eat the whole difference, so the
    // thing visibly tears itself apart mid-flight. give every jointed body the SAME velocity change
    // instead — the hit body flies exactly as hard as before, it just takes its friends with it.
    pub fn apply_impulse_group(&mut self, id: i64, imp: [f32; 3]) {
        let hit_mass = match self.kontras.get(&id).and_then(|k| self.bodies.get(k.body)) {
            Some(b) => b.mass().max(0.01),
            None => return,
        };
        let dv = Vec3::new(imp[0], imp[1], imp[2]) / hit_mass;

        let mut group = vec![id];
        let mut seen: HashSet<i64> = HashSet::new();
        seen.insert(id);
        let mut cursor = 0;
        while cursor < group.len() {
            let current = group[cursor];
            cursor += 1;
            for rec in self.joints.values() {
                // b == 0 is the world anchor, there is nothing on the other end to carry
                let next = if rec.a == current && rec.b != 0 { rec.b }
                    else if rec.b == current && rec.a != 0 { rec.a }
                    else { continue };
                if seen.insert(next) { group.push(next); }
            }
        }

        for member in group {
            if let Some(k) = self.kontras.get(&member) {
                if let Some(b) = self.bodies.get_mut(k.body) {
                    let m = b.mass().max(0.01);
                    b.apply_impulse(dv * m, true);
                }
            }
        }
    }

    pub fn apply_impulse_at_point(&mut self, id: i64, imp: [f32; 3], point: [f32; 3]) {
        if let Some(k) = self.kontras.get(&id) {
            if let Some(b) = self.bodies.get_mut(k.body) {
                let impulse = Vec3::from(imp);
                let world_point = Vec3::from(point);
                if impulse.is_finite() && world_point.is_finite() {
                    let impulse = impulse.clamp_length_max(b.mass() * MAX_BLOW_SPEED);
                    b.apply_impulse_at_point(impulse, world_point, true);
                }
            }
        }
    }

    pub fn apply_local_impulse_at_point(&mut self, id: i64, imp: [f32; 3], point: [f32; 3]) {
        let impulse = Vec3::from(imp);
        let point = Vec3::from(point);
        if !impulse.is_finite() || !point.is_finite() { return; }
        let Some(k) = self.kontras.get(&id) else { return };
        let Some(b) = self.bodies.get_mut(k.body) else { return };
        let impulse = b.rotation() * impulse;
        // Keep the arm local until rotation: world-coordinate subtraction loses it far from spawn.
        let arm = b.rotation() * (point - b.local_center_of_mass());
        b.apply_impulse(impulse, true);
        b.apply_torque_impulse(arm.cross(impulse), true);
    }

    // material slot 2 is the wheel: 0 not a wheel, 1 the standard wheel, any other positive value
    // its radius in blocks. 1 stays the standard one so recorded replays keep their wheels
    pub fn set_block_materials(&mut self, id: i64, materials: &[[f32; 15]]) {
        if self.kontras.get(&id).is_some_and(|k| k.hull.is_some()) {
            self.set_hull_materials(id, materials);
            return;
        }
        let Some(k) = self.kontras.get_mut(&id) else { return };
        // a skipped push leaves every collider on its old material: a stone slot can stay a
        // disabled liquid slot and nothing physical collides with that block any more
        if materials.len() != k.colliders.len() {
            eprintln!("[Khysics] ERROR block materials not applied: kontra {} sent {} materials for {} colliders, collision of its blocks is wrong",
                id, materials.len(), k.colliders.len());
            return;
        }

        // Java's LinkedHashMap keeps insertion order while collider removal uses swap_remove.
        // Put both Rust arrays back into the wire order before applying per-block shapes.
        let old_offsets = k.block_offsets.clone();
        let old_colliders = k.colliders.clone();
        let mut reordered_offsets = Vec::with_capacity(materials.len());
        let mut reordered_colliders = Vec::with_capacity(materials.len());
        let mut used = vec![false; old_offsets.len()];
        for material in materials {
            let key = [material[12], material[13], material[14]];
            let Some(index) = old_offsets.iter().enumerate().position(|(index, offset)|
                !used[index] && *offset == key)
            else {
                eprintln!("[Khysics] ERROR block materials not applied: kontra {} has no collider at offset {:?}, collision of its blocks is wrong",
                    id, key);
                return;
            };
            used[index] = true;
            reordered_offsets.push(old_offsets[index]);
            reordered_colliders.push(old_colliders[index]);
        }
        k.block_offsets = reordered_offsets;
        k.colliders = reordered_colliders;

        let mut axle: Option<(Vec3, f32)> = None;
        let mut tyre: Option<(ColliderHandle, f32)> = None;
        for (handle, material) in k.colliders.iter().zip(materials) {
            if let Some(collider) = self.colliders.get_mut(*handle) {
                collider.set_friction(material[0].max(0.0));
                collider.set_restitution(material[1].clamp(0.0, 1.0));
                collider.set_shape(SharedShape::cuboid(0.5, 0.5, 0.5));
                collider.set_contact_skin(0.0);
                collider.set_position_wrt_parent(Pose::from_translation(Vec3::new(
                    material[9], material[10], material[11])));
                // liquid cargo keeps a slot so wire indices stay aligned, but cannot make contact
                collider.set_enabled(material[6] >= 0.0);
                let resolution = material[6].round() as usize;
                if resolution == 2 || resolution == 4 {
                    let cells = material[7].to_bits() as u64 | ((material[8].to_bits() as u64) << 32);
                    let size = 1.0 / resolution as f32;
                    let half = size * 0.5;
                    let mut parts = Vec::new();
                    for y in 0..resolution {
                        for z in 0..resolution {
                            for x in 0..resolution {
                                let bit = x + resolution * (z + resolution * y);
                                if cells & (1u64 << bit) == 0 { continue; }
                                let centre = Vec3::new(
                                    -0.5 + (x as f32 + 0.5) * size,
                                    -0.5 + (y as f32 + 0.5) * size,
                                    -0.5 + (z as f32 + 0.5) * size);
                                parts.push((Pose::from_translation(centre),
                                    SharedShape::cuboid(half, half, half)));
                            }
                        }
                    }
                    if !parts.is_empty() { collider.set_shape(SharedShape::compound(parts)); }
                } else if material[2] > 0.0 {
                    collider.set_shape(SharedShape::cylinder(0.125, wheel_radius(material[2])));
                    tyre = Some((*handle, wheel_radius(material[2])));
                    let axis = Vec3::new(material[3], material[4], material[5])
                        .try_normalize().unwrap_or(Vec3::Y);
                    axle = Some((axis, material[0]));
                    let dot = Vec3::Y.dot(axis).clamp(-1.0, 1.0);
                    let cross = Vec3::Y.cross(axis);
                    let rotation = if cross.length_squared() < 1.0e-8 {
                        if dot < 0.0 { Vec3::X * std::f32::consts::PI } else { Vec3::ZERO }
                    } else {
                        cross.normalize() * dot.acos()
                    };
                    collider.set_rotation_wrt_parent(rotation);
                }
            }
        }
        // one tyre bolted into a twenty block hull must not drag the whole hull sideways as if the hull
        // were the tyre. weight the bite by how much of this body is actually wheel
        let wheels = materials.iter().filter(|m| m[2] > 0.0).count();
        let share = if materials.is_empty() { 0.0 } else { wheels as f32 / materials.len() as f32 };
        k.wheel_axle = axle.map(|(ax, friction)|
            (ax, (friction * 0.25).clamp(0.0, 0.8) * share));
        if let Some((handle, _)) = tyre {
            if let Some(collider) = self.colliders.get_mut(handle) { collider.set_contact_skin(WHEEL_STREET_MARGIN); }
        }
        k.wheel_collider = tyre.map(|t| t.0);
        k.wheel_radius = tyre.map_or(0.0, |t| t.1);
    }

    // one block of a giant: same 15 floats plus its shape boxes, without touching the other 199 999
    pub fn set_cell_material(&mut self, id: i64, material: &[f32; 15], shapes: &[[f32; 11]]) {
        let Some(k) = self.kontras.get_mut(&id) else { return };
        let Some(book) = k.hull.as_mut() else { return };
        let off = [material[12], material[13], material[14]];
        let Some(index) = book.find_exact(&k.block_offsets, off) else {
            eprintln!("[Khysics] ERROR block material not applied: kontra {id} has no block at offset {off:?}, collision of that block is wrong");
            return;
        };
        apply_hull_material(book, index, off, material);
        if !shapes.is_empty() { book.set_custom(index, shape_boxes(shapes.iter())); }
        book.touch(off);
    }

    // the same 15 floats as below, written to the block book instead of per-block colliders
    fn set_hull_materials(&mut self, id: i64, materials: &[[f32; 15]]) {
        let Some(k) = self.kontras.get_mut(&id) else { return };
        let Some(book) = k.hull.as_mut() else { return };
        if materials.len() != k.block_offsets.len() {
            eprintln!("[Khysics] ERROR block materials not applied: kontra {} sent {} materials for {} blocks, collision of its blocks is wrong",
                id, materials.len(), k.block_offsets.len());
            return;
        }
        // back into wire order. this scan used to be a linear search per block, 40 billion compares
        // on a 200k hull. + 0.0 folds -0.0 into 0.0 so the bits compare the way == did
        let bits = |o: [f32; 3]| [(o[0] + 0.0).to_bits(), (o[1] + 0.0).to_bits(), (o[2] + 0.0).to_bits()];
        let mut by_offset: HashMap<[u32; 3], Vec<u32>> = HashMap::with_capacity(materials.len());
        for (index, off) in k.block_offsets.iter().enumerate().rev() {
            by_offset.entry(bits(*off)).or_default().push(index as u32);
        }
        let mut order = Vec::with_capacity(materials.len());
        for material in materials {
            let key = [material[12], material[13], material[14]];
            let Some(index) = by_offset.get_mut(&bits(key)).and_then(|slots| slots.pop()) else {
                eprintln!("[Khysics] ERROR block materials not applied: kontra {} has no block at offset {:?}, collision of its blocks is wrong",
                    id, key);
                return;
            };
            order.push(index as usize);
        }
        k.block_offsets = order.iter().map(|i| k.block_offsets[*i]).collect();
        let mut cells: Vec<HullCell> = order.iter().map(|i| book.cells[*i]).collect();
        std::mem::swap(&mut cells, &mut book.cells);
        book.reindex(&k.block_offsets);

        let mut axle: Option<(Vec3, f32)> = None;
        let mut wheels = 0usize;
        for (index, material) in materials.iter().enumerate() {
            let off = k.block_offsets[index];
            apply_hull_material(book, index, off, material);
            if material[6].round() as usize != 2 && material[6].round() as usize != 4 && material[2] > 0.0 {
                let axis = Vec3::new(material[3], material[4], material[5]).try_normalize().unwrap_or(Vec3::Y);
                axle = Some((axis, material[0]));
                wheels += 1;
            }
        }
        book.mark_all_dirty();
        k.reach_dirty = true;
        let share = if materials.is_empty() { 0.0 } else { wheels as f32 / materials.len() as f32 };
        k.wheel_axle = axle.map(|(ax, friction)| (ax, (friction * 0.25).clamp(0.0, 0.8) * share));
    }

    // Sideways grip. Rapier friction is one scalar in every direction, so a tyre is just as happy
    // sliding along its own axle as rolling — steered wheels turn, the car ploughs straight ahead.
    // Kill the part of a touching wheel's velocity that points along its axle and it bites instead.
    fn apply_wheel_grip(&mut self) {
        let narrow = &self.narrow_phase;
        let kontras = &self.kontras;
        let bodies = &mut self.bodies;
        for k in kontras.values() {
            let Some((axle_local, grip)) = k.wheel_axle else { continue };
            if grip <= 0.0 { continue; }
            // no grip in mid air, otherwise a jumping car snaps sideways onto nothing
            let touching = k.colliders.iter().any(|handle|
                narrow.contact_pairs_with(*handle).any(|pair| pair.has_any_active_contact()));
            if !touching { continue; }
            // what the ground pushed back with last step: the load this tyre carries
            let mut load = 0.0f32;
            let mut grip_load = 0.0f32;
            for handle in &k.colliders {
                for pair in narrow.contact_pairs_with(*handle) {
                    for manifold in &pair.manifolds {
                        // the friction the hook settled on: a tyre on ice barely bites sideways either
                        let slick = (manifold.data.friction / SLIPPERY).clamp(0.0, 1.0);
                        for point in &manifold.points {
                            load += point.data.impulse.abs();
                            grip_load += point.data.impulse.abs() * slick;
                        }
                    }
                }
            }
            if load <= 0.0 { continue; }
            let grip = grip * (grip_load / load);
            let Some(b) = bodies.get_mut(k.body) else { continue };
            let r = b.rotation();
            let Some(axle) = (Quat::from_xyzw(r.x, r.y, r.z, r.w) * axle_local).try_normalize()
                else { continue };
            let lv = b.linvel();
            let v = Vec3::new(lv.x, lv.y, lv.z);
            let sideways = v.dot(axle);
            if sideways.abs() >= 1.0e-4 { b.set_linvel(v - axle * (sideways * grip), true); }
            // rolling resistance: a tyre pressed on the ground loses a little of its forward motion,
            // in proportion to the load on it. without it a free wheel was a perfect bearing and a
            // pushed car rolled on for good. only on the ground, so a wheel spun in the air keeps
            // spinning, and never more than stops it
            let lv = b.linvel();
            let rolling = Vec3::new(lv.x, 0.0, lv.z) - Vec3::new(axle.x, 0.0, axle.z) * Vec3::new(lv.x, 0.0, lv.z).dot(axle);
            let speed = rolling.length();
            if speed > 1.0e-3 && load > 0.0 {
                let impulse = (TYRE_ROLLING_RESISTANCE * load).min(speed * b.mass());
                b.apply_impulse(-rolling / speed * impulse, true);
            }
        }
    }

    pub fn set_block_shapes(&mut self, id: i64, shapes: &[[f32; 11]]) {
        let Some(k) = self.kontras.get(&id) else { return };
        let mut parts: Vec<Vec<(Pose, SharedShape)>> =
            (0..k.block_offsets.len()).map(|_| Vec::new()).collect();
        for shape in shapes {
            let index = shape[0].round() as isize;
            if index < 0 || index as usize >= parts.len() { continue; }
            parts[index as usize].extend(shape_boxes(std::iter::once(shape)));
        }
        if self.kontras.get(&id).is_some_and(|k| k.hull.is_some()) {
            let Some(k) = self.kontras.get_mut(&id) else { return };
            let Some(book) = k.hull.as_mut() else { return };
            for (index, compound) in parts.into_iter().enumerate() {
                if compound.is_empty() { continue; }
                book.set_custom(index, compound);
                book.touch(k.block_offsets[index]);
            }
            return;
        }
        let Some(k) = self.kontras.get(&id) else { return };
        for (index, compound) in parts.into_iter().enumerate() {
            if compound.is_empty() { continue; }
            if let Some(collider) = self.colliders.get_mut(k.colliders[index]) {
                collider.set_shape(SharedShape::compound(compound));
            }
        }
    }

    // direct velocity write (blocks/s) — flight stick style control. forces get reset every
    // step and fight drag/aero, this just says where the body is going. still V_MAX-clamped.
    pub fn set_velocity(&mut self, id: i64, v: [f32; 3]) {
        if let Some(k) = self.kontras.get(&id) {
            if let Some(b) = self.bodies.get_mut(k.body) {
                b.set_linvel(Vec3::new(v[0], v[1], v[2]), true);
            }
        }
    }

    pub fn set_break_mode(&mut self, id: i64, mode: BreakMode) {
        if let Some(k) = self.kontras.get_mut(&id) { k.break_mode = mode; }
    }

    pub fn set_transform(&mut self, id: i64, pos: [f32; 3], rot: [f32; 4]) {
        if let Some(k) = self.kontras.get(&id) {
            if let Some(b) = self.bodies.get_mut(k.body) {
                let q = Quat::from_xyzw(rot[0], rot[1], rot[2], rot[3]).normalize();
                b.set_position(Pose::from_parts(Vec3::new(pos[0], pos[1], pos[2]), q), true);
                b.set_linvel(Vec3::ZERO, true);
                b.set_angvel(Vec3::ZERO, true);
            }
        }
    }

    pub fn set_parked(&mut self, id: i64, parked: bool) {
        if let Some(k) = self.kontras.get_mut(&id) {
            self.waiting_giants.remove(&k.body);
            // parked while frozen far from everyone: thawing it gave it its old motion back and it left the lift
            k.frozen_motion = None;
            if let Some(body) = self.bodies.get_mut(k.body) {
                body.set_linvel(Vec3::ZERO, false);
                body.set_angvel(Vec3::ZERO, false);
                body.reset_forces(false);
                body.reset_torques(false);
                body.set_body_type(
                    if parked { RigidBodyType::Fixed } else { RigidBodyType::Dynamic },
                    true);
                if !parked {
                    body.wake_up(true);
                }
            }
        }
    }

    // not parked: a parked body means to be at rest. this one keeps its motion for when it wakes up, so a
    // plane left behind by everyone is still flying when someone catches up with it
    pub fn set_frozen(&mut self, id: i64, frozen: bool) {
        let Some(k) = self.kontras.get_mut(&id) else { return };
        let Some(body) = self.bodies.get_mut(k.body) else { return };
        if frozen {
            // a giant waiting for terrain is already Fixed: the lift takes it over with the motion it waits with
            if let Some(motion) = self.waiting_giants.remove(&k.body) {
                if k.frozen_motion.is_none() { k.frozen_motion = Some(motion); }
                return;
            }
            if k.frozen_motion.is_some() || !body.is_dynamic() { return; }
            k.frozen_motion = Some((body.linvel(), body.angvel()));
            body.set_body_type(RigidBodyType::Fixed, true);
        } else if let Some((linear, angular)) = k.frozen_motion.take() {
            body.set_body_type(RigidBodyType::Dynamic, true);
            body.set_linvel(linear, true);
            body.set_angvel(angular, true);
        }
    }

    pub fn set_gravity(&mut self, gx: f32, gy: f32, gz: f32) {
        self.gravity = Vec3::new(gx, gy, gz);
    }

    // a sleeping body skips aero and buoyancy entirely, so a change in the water around it has to
    // wake it, or a floater stays hovering over a drained pool
    fn wake_bodies_near_section(&mut self, sec: [i32; 3]) {
        let lo = Vec3::new(sec[0] as f32, sec[1] as f32, sec[2] as f32) * sections::SEC as f32;
        let hi = lo + Vec3::splat(sections::SEC as f32);
        for k in self.kontras.values() {
            let Some(b) = self.bodies.get_mut(k.body) else { continue };
            if !b.is_sleeping() { continue; }
            let t = b.translation();
            let c = Vec3::new(t.x, t.y, t.z);
            let reach = k.reach.length() + 1.0;
            if (c.clamp(lo, hi) - c).length() <= reach { b.wake_up(true); }
        }
    }

    pub fn set_sleep_allowed(&mut self, id: i64, allowed: bool) {
        if let Some(k) = self.kontras.get(&id) {
            if let Some(b) = self.bodies.get_mut(k.body) {
                if allowed {
                    // unloaded chunk — allow sleep after 4s still
                    let act = b.activation_mut();
                    act.normalized_linear_threshold = 0.3;
                    act.angular_threshold = 0.15;
                    act.time_until_sleep = 4.0;
                } else {
                    // Loaded mechanisms still need to settle. A changed motor/contact wakes them on demand.
                    let act = b.activation_mut();
                    act.normalized_linear_threshold = 0.02;
                    act.angular_threshold = 0.02;
                    act.time_until_sleep = 1.0;
                }
            }
        }
    }

    pub fn destroy_contraption(&mut self, id: i64) {
        if let Some(k) = self.kontras.remove(&id) {
            let joint_ids: Vec<i64> = self.joints.iter()
                .filter_map(|(joint_id, rec)| (rec.a == id || rec.b == id).then_some(*joint_id))
                .collect();
            for joint_id in joint_ids {
                self.destroy_joint(joint_id);
            }
            // RigidBodySet removes the corresponding Rapier constraints with the body.
            self.rope_joints.retain(|_, (a, b, _)| *a != id && *b != id);
            for col in &k.colliders {
                self.colliders.remove(*col, &mut self.islands, &mut self.bodies, false);
            }
            self.bodies.remove(k.body, &mut self.islands, &mut self.colliders,
                               &mut self.impulse_joints, &mut self.multibody_joints, true);
        }
    }

    // ragdolls: a box per bone, ball joints between them. bones meet terrain and kontras but not
    // each other or other ragdolls, and never join a kontra assembly
    pub fn spawn_ragdoll(&mut self, id: i64, bones: &[RagdollBone], joints: &[RagdollJoint],
                         vel: [f32; 3], spin: [f32; 3], center: [f32; 3]) {
        self.destroy_ragdoll(id);
        let (v, w, c) = (Vec3::from(vel), Vec3::from(spin), Vec3::from(center));
        let mut handles = Vec::with_capacity(bones.len());
        for bone in bones {
            let p = Vec3::from(bone.pos);
            let q = Quat::from_xyzw(bone.rot[0], bone.rot[1], bone.rot[2], bone.rot[3]).normalize();
            let rb = RigidBodyBuilder::dynamic()
                .pose(Pose::from_parts(p, q))
                .linvel(v + w.cross(p - c))
                .angvel(w)
                .ccd_enabled(true)
                .linear_damping(0.05 * self.atmosphere_scale)
                .angular_damping(0.6)
                .sleeping(false)
                // a body shoves a ragdoll, a ragdoll never shoves a body back. a 212 kg spider wedged
                // under a 14 kg tyre threw the owner's car 20 blocks up and through the ground
                .dominance_group(-1)
                .build();
            let h = self.bodies.insert(rb);
            let half = Vec3::from(bone.half).max(Vec3::splat(0.03));
            let col = ColliderBuilder::cuboid(half.x, half.y, half.z)
                .mass(bone.mass.max(0.1)).friction(0.9).restitution(0.05)
                .collision_groups(InteractionGroups::new(GROUP_RAGDOLL, GROUP_TERRAIN | GROUP_KONTRA, InteractionTestMode::And))
                .build();
            self.colliders.insert_with_parent(col, h, &mut self.bodies);
            handles.push(h);
        }
        for j in joints {
            let (Some(&a), Some(&b)) = (handles.get(j.parent), handles.get(j.child)) else { continue };
            let lim = [-j.swing, j.swing];
            let joint = SphericalJointBuilder::new()
                .local_anchor1(Vec3::from(j.anchor_parent))
                .local_anchor2(Vec3::from(j.anchor_child))
                .contacts_enabled(false)
                .limits(JointAxis::AngX, lim)
                .limits(JointAxis::AngY, lim)
                .limits(JointAxis::AngZ, lim)
                .build();
            self.impulse_joints.insert(a, b, joint, true);
        }
        self.ragdolls.insert(id, Ragdoll { bones: handles });
    }

    pub fn ragdoll_impulse(&mut self, id: i64, vel: [f32; 3], spin: [f32; 3], center: [f32; 3]) {
        let Some(r) = self.ragdolls.get(&id) else { return };
        let (v, w, c) = (Vec3::from(vel), Vec3::from(spin), Vec3::from(center));
        for h in &r.bones {
            if let Some(b) = self.bodies.get_mut(*h) {
                let p = b.translation();
                let p = Vec3::new(p.x, p.y, p.z);
                let lv = b.linvel();
                b.set_linvel(Vec3::new(lv.x, lv.y, lv.z) + v + w.cross(p - c), true);
                let av = b.angvel();
                b.set_angvel(Vec3::new(av.x, av.y, av.z) + w, true);
            }
        }
    }

    pub fn destroy_ragdoll(&mut self, id: i64) {
        let Some(r) = self.ragdolls.remove(&id) else { return };
        for h in r.bones {
            self.bodies.remove(h, &mut self.islands, &mut self.colliders,
                               &mut self.impulse_joints, &mut self.multibody_joints, true);
        }
    }

    pub fn set_damping(&mut self, id: i64, linear: f32, angular: f32) {
        if !linear.is_finite() || !angular.is_finite() || linear < 0.0 || angular < 0.0 {
            return;
        }
        if let Some(k) = self.kontras.get(&id) {
            if let Some(b) = self.bodies.get_mut(k.body) {
                b.set_linear_damping(linear);
                b.set_angular_damping(angular);
                b.wake_up(true);
            }
        }
    }

    pub fn add_block_at_local_offset(&mut self, kontra_id: i64, local_off: [f32; 3], mass: f32) -> bool {
        let body_handle = match self.kontras.get(&kontra_id) {
            Some(k) => k.body,
            None => return false,
        };
        // Java resolves the mass of the exact state being added. A running body average made tiny
        // technical parts weigh as much as their cargo and prevented unloaded springs rebounding.
        let m = if mass.is_finite() { mass.max(0.01) } else { 1.0 };
        if let Some(k) = self.kontras.get_mut(&kontra_id) {
            k.block_set.insert([jround(local_off[0]), jround(local_off[1]), jround(local_off[2])]);
            k.block_offsets.push(local_off);
            k.reach_dirty = true;
            if let Some(book) = k.hull.as_mut() {
                book.push(&k.block_offsets, HullCell::plain(m));
            } else {
                // insert ONE collider at its fixed local offset — every other block's collider (and its
                // contacts) stays put, so the body doesn't re-solve and jolt
                let nh = self.colliders.insert_with_parent(block_collider(local_off, m), body_handle, &mut self.bodies);
                k.colliders.push(nh);
            }
        }
        self.adopt_hull(kontra_id);
        // Changing a body's mass is a physical event. A settled suspension head may already be
        // asleep; without this, newly attached cargo can hang at full extension forever.
        if let Some(body) = self.bodies.get_mut(body_handle) {
            body.wake_up(true);
        }
        self.clear_joint_warmstarts_for_body(kontra_id);
        true
    }

    pub fn remove_block_at_local_offset(&mut self, kontra_id: i64, local: [i32; 3]) -> bool {
        // jround matches Java's Math.round(float) — they agree on half-integer ties
        let idx = match self.kontras.get(&kontra_id) {
            Some(k) => match k.hull.as_ref() {
                Some(book) => book.find_cell(&k.block_offsets, local),
                None => k.block_offsets.iter().position(|o|
                    jround(o[0]) == local[0] && jround(o[1]) == local[1] && jround(o[2]) == local[2]),
            },
            None => return false,
        };
        let idx = match idx { Some(i) => i, None => return false };

        self.remove_block_at_index(kontra_id, idx)
    }

    fn remove_block_at_index(&mut self, kontra_id: i64, idx: usize) -> bool {

        // pull just this block's collider + its parallel offset; the rest keep their contacts → no twitch
        let removed_cell;
        let removed = {
            let k = self.kontras.get_mut(&kontra_id).unwrap();
            if let Some(book) = k.hull.as_mut() { book.swap_remove(&k.block_offsets, idx); }
            let offset = k.block_offsets.swap_remove(idx);
            k.reach_dirty = true;
            let local = [jround(offset[0]), jround(offset[1]), jround(offset[2])];
            let still_there = match k.hull.as_ref() {
                Some(book) => book.find_cell(&k.block_offsets, local).is_some(),
                None => k.block_offsets.iter().any(|o| [jround(o[0]), jround(o[1]), jround(o[2])] == local),
            };
            if !still_there {
                k.block_set.remove(&local);
                k.buoy_volumes.remove(&local);
            }
            removed_cell = local;
            if k.hull.is_some() { None } else { Some(k.colliders.swap_remove(idx)) }
        };
        if let Some(removed) = removed { self.colliders.remove(removed, &mut self.islands, &mut self.bodies, false); }
        if let Some(body_handle) = self.kontras.get(&kontra_id).map(|k| k.body) {
            if let Some(body) = self.bodies.get_mut(body_handle) {
                body.wake_up(true);
            }
        }
        self.clear_joint_warmstarts_for_body(kontra_id);

        // empty now → Java calls destroyKontraktion to drop the body; leave the empty entry for it
        if self.kontras.get(&kontra_id).map(|k| k.block_offsets.is_empty()).unwrap_or(true) {
            return true;
        }

        // connectivity: only pieces that ended up ≥ SPLIT_GAP from the main body break off — everything
        // closer stays welded into one kontra (so mining a block doesn't spawn a second contraption)
        {
            // giants only: a small build still gets the exact search, which also notices a nearby
            // piece that just drifted past the split gap
            let k = self.kontras.get(&kontra_id).unwrap();
            if k.hull.is_some() && !k.multi_piece && still_one_piece(&k.block_set, removed_cell) { return true; }
        }
        let block_set = self.kontras.get(&kontra_id).unwrap().block_set.clone();
        let components = find_connected_components(&block_set);
        let far_split: Vec<Vec<[i32; 3]>> = if components.len() > 1 {
            let main_idx = components.iter().enumerate().max_by_key(|(_, c)| c.len()).map(|(i, _)| i).unwrap();
            components.iter().enumerate()
                .filter(|(i, c)| *i != main_idx && component_gap_ge(&components[main_idx], c, SPLIT_GAP))
                .map(|(_, c)| c.clone())
                .collect()
        } else { Vec::new() };
        if let Some(k) = self.kontras.get_mut(&kontra_id) {
            k.multi_piece = components.len() - far_split.len() > 1;
        }

        if !far_split.is_empty() {
            let split_blocks: HashSet<[i32; 3]> = far_split.iter().flatten().cloned().collect();
            // drop the split blocks' colliders only — no rebuild, no mass juggling (Rapier re-derives mass)
            let mut dropped = Vec::new();
            if let Some(k) = self.kontras.get_mut(&kontra_id) {
                let mut i = 0;
                k.reach_dirty = true;
                while i < k.block_offsets.len() {
                    let key = [jround(k.block_offsets[i][0]), jround(k.block_offsets[i][1]), jround(k.block_offsets[i][2])];
                    if split_blocks.contains(&key) {
                        if let Some(book) = k.hull.as_mut() { book.swap_remove(&k.block_offsets, i); }
                        k.block_offsets.swap_remove(i);
                        k.block_set.remove(&key);
                        if k.hull.is_none() { dropped.push(k.colliders.swap_remove(i)); }
                    } else {
                        i += 1;
                    }
                }
            }
            for h in dropped { self.colliders.remove(h, &mut self.islands, &mut self.bodies, false); }
            self.pending_splits.push((kontra_id, far_split));
        }
        true
    }

    pub fn remove_block_at_exact_offset(&mut self, kontra_id: i64, offset: [f32; 3]) -> bool {
        let Some(index) = self.kontras.get(&kontra_id)
            .and_then(|k| match k.hull.as_ref() {
                Some(book) => book.find_exact(&k.block_offsets, offset),
                None => k.block_offsets.iter().position(|o| *o == offset),
            }) else { return false };
        self.remove_block_at_index(kontra_id, index)
    }

    pub fn raycast(&self, origin: [f32; 3], dir: [f32; 3], max_dist: f32) -> Option<(i64, [f32; 3])> {
        let o = Vec3::from(origin);
        let d = Vec3::from(dir).normalize_or_zero();
        if d == Vec3::ZERO { return None; }

        let mut best_t = max_dist;
        let mut best_id = -1i64;
        for (id, k) in &self.kontras {
            if let Some(t) = k.obb.ray_hit(o, d) {
                if t < best_t { best_t = t; best_id = *id; }
            }
        }
        if best_id < 0 { return None; }
        let hit = o + d * best_t;
        Some((best_id, [hit.x, hit.y, hit.z]))
    }
}

// Java's Math.round(float) rounds half toward +∞; Rust f32::round() rounds half away from zero
// they diverge at exactly ±0.5 — this matches Java's behaviour
#[inline] fn jround(v: f32) -> i32 { (v + 0.5).floor() as i32 }

// fraction in [0,1) that behaves at negative coords (f32::fract keeps the sign — useless here)
#[inline] fn frac01(v: f32) -> f32 { v - v.floor() }

// one block = one parented 0.5-cuboid at its fixed local offset. per-block colliders mean a
// block edit adds/removes a single collider instead of rebuilding the whole compound → no twitch
// see BODY_STATE_LEN for the layout
fn body_state(b: &RigidBody, k: &KontraKtion, gravity: Vec3, dt: f32) -> [f32; BODY_STATE_LEN] {
    let mut s = [0f32; BODY_STATE_LEN];
    let t = b.translation();
    let r = *b.rotation();
    let v = b.linvel();
    let w = b.angvel();
    let com = b.center_of_mass();
    let mp = &b.mass_properties().local_mprops;
    let lc = mp.local_com;
    s[0] = t.x; s[1] = t.y; s[2] = t.z;
    s[3] = r.x; s[4] = r.y; s[5] = r.z; s[6] = r.w;
    s[7] = v.x; s[8] = v.y; s[9] = v.z;
    s[10] = w.x; s[11] = w.y; s[12] = w.z;
    s[13] = com.x; s[14] = com.y; s[15] = com.z;
    s[16] = lc.x; s[17] = lc.y; s[18] = lc.z;
    s[19] = b.mass();
    // I_world = R I_local R^T, about the centre of mass
    let rot = glam::Mat3::from_quat(Quat::from_xyzw(r.x, r.y, r.z, r.w));
    let local = mp.reconstruct_inertia_matrix();
    let world = rot * glam::Mat3::from_cols(local.x_axis, local.y_axis, local.z_axis) * rot.transpose();
    for row in 0..3 {
        for col in 0..3 { s[20 + row * 3 + col] = world.col(col)[row]; }
    }
    let g = gravity * b.gravity_scale();
    s[29] = g.x; s[30] = g.y; s[31] = g.z;
    s[32] = dt;
    s[33] = k.submerged;
    let mut flags = 0u32;
    if b.is_sleeping() { flags |= 1; }
    if k.aligned { flags |= 2; }
    if b.is_fixed() { flags |= 4; }
    s[34] = flags as f32;
    let uf = b.user_force();
    s[35] = uf.x; s[36] = uf.y; s[37] = uf.z;
    s[38] = b.gravity_scale();
    s[39] = k.buoy_scale;
    s[40] = k.flood;
    for x in s.iter_mut() { if !x.is_finite() { *x = 0.0; } }
    s
}

// sideways and forward, water drags on a hull's skin, not on every block inside it: the share of the
// per-block drag a body of this many blocks keeps, falling like surface over volume. one drag per
// block made a boat of 368 blocks crawl at a block and a half a second whatever pushed it. up and
// down the full drag stays, that is what stops a hull bobbing and rocking forever
fn hull_slip(blocks: usize) -> f32 {
    (blocks.max(1) as f32).powf(-1.0 / 3.0)
}

// seconds for a hull to fill through fully sunk mouths, and to run dry again once they are all out.
// a boat that dips a corner takes a little water and sheds it; one that rolls over goes down
const HULL_FLOOD_SECONDS: f32 = 4.0;
const HULL_DRAIN_SECONDS: f32 = 20.0;

// water in or out through the mouths, the open cells right above the hull air
fn hull_flood(k: &mut KontraKtion, sections: &SectionStore, fluids: &HashMap<[i32; 3], f32>, pos: Vec3, q: Quat, dt: f32) {
    if k.air_cells.is_empty() || k.air_mouths.is_empty() { return; }
    let wet_at = |x: i32, y: i32, z: i32| sections.fluid_at(x, y, z) || fluids.contains_key(&[x, y, z]);
    let mut under = 0usize;
    for off in &k.air_mouths {
        let wp = pos + q * Vec3::from(*off);
        if wet_at(wp.x.floor() as i32, wp.y.floor() as i32, wp.z.floor() as i32) { under += 1; }
    }
    if under > 0 {
        k.flood += dt / HULL_FLOOD_SECONDS * under as f32 / k.air_mouths.len() as f32;
    } else {
        k.flood -= dt / HULL_DRAIN_SECONDS;
    }
    k.flood = k.flood.clamp(0.0, 1.0);
}

// the air a hull holds. every air cell under water pushes up like a block that weighs nothing, which
// is what makes a boat a boat: before this only the planks displaced water, so walls added weight and
// no lift. water comes in through the mouths, the open cells above the air, and takes the lift away
#[allow(clippy::too_many_arguments)]
fn hull_air_water(k: &mut KontraKtion, b: &mut RigidBody, sections: &SectionStore,
                  fluids: &HashMap<[i32; 3], f32>, pos: Vec3, q: Quat, g_mag: f32, rho: f32, water_drag: f32, dt: f32) {
    if k.air_cells.is_empty() { return; }
    let wet_at = |x: i32, y: i32, z: i32| sections.fluid_at(x, y, z) || fluids.contains_key(&[x, y, z]);
    hull_flood(k, sections, fluids, pos, q, dt);
    let dry = 1.0 - k.flood;
    if dry <= 0.0 { return; }
    for off in &k.air_cells {
        let wp = pos + q * Vec3::from(*off);
        let (cx, cy, cz) = (wp.x.floor() as i32, wp.y.floor() as i32, wp.z.floor() as i32);
        if !wet_at(cx, cy, cz) { continue; }
        let surface = if wet_at(cx, cy + 1, cz) { f32::INFINITY } else { cy as f32 + 0.9 };
        let frac = (surface - (wp.y - 0.5)).clamp(0.0, 1.0);
        if frac <= 0.0 { continue; }
        let up = g_mag * rho * k.air_volume * frac * dry * k.buoy_scale;
        // the air lifted and nothing braked it, so only the planks damped a hull and a ship set down on
        // water hopped for ages (owner 2026-11-28). up and down only: the water does not rub the air
        // inside when the hull sails sideways, the planks carry that drag
        let drag = -b.velocity_at_point(wp).y * rho * k.air_volume.min(1.0) * frac * dry * water_drag;
        let f = up + drag;
        if f.is_finite() { b.add_force_at_point(Vec3::new(0.0, f, 0.0), wp, false); }
    }
}

// buoyancy of a hull book, one sample per 4^3 corner of a chunk. same force law as the per-block pass,
// a sample just spreads its waterline over its own height. chunks away from any water cost one lookup
#[allow(clippy::too_many_arguments)]
fn hull_water(k: &mut KontraKtion, b: &mut RigidBody, sections: &SectionStore,
              fluids: &HashMap<[i32; 3], f32>, pos: Vec3, q: Quat,
              g_mag: f32, rho: f32, water_drag: f32) -> f32 {
    let total = k.block_offsets.len().max(1) as f32;
    let slip = hull_slip(k.block_offsets.len());
    let wet_at = |x: i32, y: i32, z: i32| sections.fluid_at(x, y, z) || fluids.contains_key(&[x, y, z]);
    let Some(book) = k.hull.as_mut() else { return 0.0 };
    let keys: Vec<[i32; 3]> = book.chunks.keys().copied().collect();
    let (buoy_volumes, offsets, buoy_scale) = (&k.buoy_volumes, &k.block_offsets, k.buoy_scale);
    let mut wet_blocks = 0.0f32;
    for key in keys {
        let middle = Vec3::new(key[0] as f32 + 0.5, key[1] as f32 + 0.5, key[2] as f32 + 0.5) * 16.0;
        if fluids.is_empty() && !sections.any_fluid_around(pos + q * middle, 15.0) { continue; }
        let lumps = book.chunk_lumps(key, offsets, |cell| buoy_volumes.get(&cell).copied().unwrap_or(1.0));
        for lump in lumps {
            let arm = q * lump.off;
            let wp = pos + arm;
            let half = lump.height * 0.5;
            let (cx, cz) = (wp.x.floor() as i32, wp.z.floor() as i32);
            let (lo, hi) = ((wp.y - half).floor() as i32, (wp.y + half).floor() as i32);
            let Some(top) = (lo..=hi).rev().find(|cy| wet_at(cx, *cy, cz)) else { continue };
            let surface = if top == hi && wet_at(cx, hi + 1, cz) { f32::INFINITY } else { top as f32 + 0.9 };
            let frac = ((surface - (wp.y - half)) / lump.height).clamp(0.0, 1.0);
            if frac <= 0.0 || lump.volume <= 0.0 { continue; }
            wet_blocks += lump.blocks * frac;
            let v_pt = b.velocity_at_point(wp);
            let up = g_mag * rho * lump.volume * frac * buoy_scale;
            let drag = -Vec3::new(v_pt.x * slip, v_pt.y, v_pt.z * slip) * (rho * lump.volume.min(lump.blocks) * frac * water_drag);
            let f = Vec3::new(drag.x, up + drag.y, drag.z);
            if f.is_finite() { b.add_force_at_point(f, wp, false); }
        }
    }
    wet_blocks / total
}

fn shape_boxes<'a>(shapes: impl Iterator<Item = &'a [f32; 11]>) -> Vec<(Pose, SharedShape)> {
    let mut parts = Vec::new();
    for shape in shapes {
        let half = Vec3::new(shape[4].abs(), shape[5].abs(), shape[6].abs());
        if half.min_element() <= 1.0e-4 { continue; }
        let mut rotation = Quat::from_xyzw(shape[7], shape[8], shape[9], shape[10]);
        if !rotation.is_finite() || rotation.length_squared() < 1.0e-8 {
            rotation = Quat::IDENTITY;
        } else {
            rotation = rotation.normalize();
        }
        parts.push((
            Pose::from_parts(Vec3::new(shape[1], shape[2], shape[3]), rotation),
            SharedShape::cuboid(half.x, half.y, half.z),
        ));
    }
    parts
}

// friction, restitution, liquid slot, collider offset, micro cells and wheel of one hull block
fn apply_hull_material(book: &mut HullBook, index: usize, off: [f32; 3], material: &[f32; 15]) {
    book.clear_custom(index);
    let cell = &mut book.cells[index];
    cell.friction = material[0].max(0.0);
    cell.restitution = material[1].clamp(0.0, 1.0);
    cell.enabled = material[6] >= 0.0;
    cell.delta = Vec3::new(material[9], material[10], material[11]) - Vec3::from(off);
    let resolution = material[6].round() as usize;
    if resolution == 2 || resolution == 4 {
        let cells = material[7].to_bits() as u64 | ((material[8].to_bits() as u64) << 32);
        let size = 1.0 / resolution as f32;
        let half = size * 0.5;
        let mut parts = Vec::new();
        for y in 0..resolution { for z in 0..resolution { for x in 0..resolution {
            let bit = x + resolution * (z + resolution * y);
            if cells & (1u64 << bit) == 0 { continue; }
            parts.push((Pose::from_translation(Vec3::new(
                -0.5 + (x as f32 + 0.5) * size, -0.5 + (y as f32 + 0.5) * size, -0.5 + (z as f32 + 0.5) * size)),
                SharedShape::cuboid(half, half, half)));
        }}}
        if !parts.is_empty() { book.set_custom(index, parts); }
    } else if material[2] > 0.0 {
        let axis = Vec3::new(material[3], material[4], material[5]).try_normalize().unwrap_or(Vec3::Y);
        book.set_custom(index, vec![(Pose::from_parts(Vec3::ZERO, Quat::from_rotation_arc(Vec3::Y, axis)),
            SharedShape::cylinder(0.125, wheel_radius(material[2])))]);
    }
}

fn block_collider(off: [f32; 3], mass: f32) -> Collider {
    ColliderBuilder::cuboid(0.5, 0.5, 0.5)
        .translation(Vec3::new(off[0], off[1], off[2]))
        .mass(mass).friction(0.8).restitution(0.0)
        .collision_groups(InteractionGroups::new(GROUP_KONTRA, GROUP_TERRAIN | GROUP_KONTRA | GROUP_RAGDOLL, InteractionTestMode::And))
        .active_events(ActiveEvents::COLLISION_EVENTS)
        // without this flag the assembly filter is never consulted and parts of one creation keep
        // shoving each other apart
        .active_hooks(ActiveHooks::FILTER_CONTACT_PAIRS | ActiveHooks::MODIFY_SOLVER_CONTACTS)
        .build()
}

// the 24 axis-aligned orientations of a cube — align-assist pulls resting kontras onto the nearest one
fn grid_quats() -> &'static [Quat; 24] {
    static Q: std::sync::OnceLock<[Quat; 24]> = std::sync::OnceLock::new();
    Q.get_or_init(|| {
        let dirs = [Vec3::X, Vec3::NEG_X, Vec3::Y, Vec3::NEG_Y, Vec3::Z, Vec3::NEG_Z];
        let mut out = [Quat::IDENTITY; 24];
        let mut i = 0;
        for x in dirs {
            for y in dirs {
                if x.dot(y).abs() > 0.5 { continue; }
                let z = x.cross(y);
                out[i] = Quat::from_mat3(&glam::Mat3::from_cols(x, y, z)).normalize();
                i += 1;
            }
        }
        out
    })
}

// nearest grid orientation + angle to it (radians). candidate flipped into q's hemisphere so a
// spring torque built from their delta always takes the short way round.
fn nearest_grid_quat(q: Quat) -> (Quat, f32) {
    let mut best = Quat::IDENTITY;
    let mut best_dot = -1.0f32;
    for c in grid_quats() {
        let d = q.dot(*c).abs();
        if d > best_dot { best_dot = d; best = *c; }
    }
    if q.dot(best) < 0.0 { best = -best; }
    (best, 2.0 * best_dot.clamp(-1.0, 1.0).acos())
}

// A weld can cross a face, an edge, or a corner of adjacent grid cells.
const WELD_NEIGHBOURS: [[i32; 3]; 26] = [
    [1, 0, 0], [-1, 0, 0], [0, 1, 0], [0, -1, 0], [0, 0, 1], [0, 0, -1],
    [1, 1, 0], [1, -1, 0], [-1, 1, 0], [-1, -1, 0],
    [1, 0, 1], [1, 0, -1], [-1, 0, 1], [-1, 0, -1],
    [0, 1, 1], [0, 1, -1], [0, -1, 1], [0, -1, -1],
    [1, 1, 1], [1, 1, -1], [1, -1, 1], [1, -1, -1],
    [-1, 1, 1], [-1, 1, -1], [-1, -1, 1], [-1, -1, -1],
];

// removing one block can only split the piece it belonged to, and only if its former neighbours no
// longer reach each other. they almost always still do, around a corner, so a short walk answers
// without hashing the whole hull on every mined block. false = "don't know", run the full search
fn still_one_piece(blocks: &HashSet<[i32; 3]>, removed: [i32; 3]) -> bool {
    const WALK_LIMIT: usize = 4096;
    let neighbours: Vec<[i32; 3]> = WELD_NEIGHBOURS.iter()
        .map(|d| [removed[0]+d[0], removed[1]+d[1], removed[2]+d[2]])
        .filter(|n| blocks.contains(n)).collect();
    if neighbours.is_empty() { return true; }
    if neighbours.len() == 1 { return true; }
    let mut seen: HashSet<[i32; 3]> = HashSet::new();
    let mut queue = VecDeque::from([neighbours[0]]);
    seen.insert(neighbours[0]);
    while let Some(cur) = queue.pop_front() {
        if neighbours.iter().all(|n| seen.contains(n)) { return true; }
        if seen.len() >= WALK_LIMIT { return false; }
        for d in WELD_NEIGHBOURS {
            let next = [cur[0]+d[0], cur[1]+d[1], cur[2]+d[2]];
            if blocks.contains(&next) && seen.insert(next) { queue.push_back(next); }
        }
    }
    neighbours.iter().all(|n| seen.contains(n))
}

#[cfg(test)]
#[test]
fn body_components_follow_edge_and_corner_chains() {
    let connected = HashSet::from([[0, 0, 0], [1, 1, 0], [2, 2, 1], [3, 3, 2], [4, 4, 3], [5, 5, 4]]);
    assert_eq!(find_connected_components(&connected).len(), 1);

    let mut separated = connected;
    separated.remove(&[2, 2, 1]);
    assert_eq!(find_connected_components(&separated).len(), 2);
    assert!(!still_one_piece(&separated, [2, 2, 1]));
}

fn find_connected_components(blocks: &HashSet<[i32; 3]>) -> Vec<Vec<[i32; 3]>> {
    let mut visited: HashSet<[i32; 3]> = HashSet::new();
    let mut components: Vec<Vec<[i32; 3]>> = Vec::new();

    for &start in blocks {
        if visited.contains(&start) { continue; }
        let mut component = Vec::new();
        let mut queue: VecDeque<[i32; 3]> = VecDeque::new();
        queue.push_back(start);
        visited.insert(start);

        while let Some(cur) = queue.pop_front() {
            component.push(cur);
            for [dx, dy, dz] in WELD_NEIGHBOURS {
                let nb = [cur[0]+dx, cur[1]+dy, cur[2]+dz];
                if blocks.contains(&nb) && !visited.contains(&nb) {
                    visited.insert(nb);
                    queue.push_back(nb);
                }
            }
        }
        components.push(component);
    }
    components
}

// true if every block of `a` is ≥ gap (Chebyshev distance) from every block of `b` — i.e. far apart.
// early-outs the moment a close pair is found, so the common "still touching" case is cheap.
fn component_gap_ge(a: &[[i32; 3]], b: &[[i32; 3]], gap: i32) -> bool {
    // two big halves of a titan that really came apart are the slow case of the pair loop below,
    // ten billion compares. look around the smaller piece in the bigger one's set instead
    if a.len().saturating_mul(b.len()) > 1_000_000 {
        let (small, big) = if a.len() < b.len() { (a, b) } else { (b, a) };
        let big: HashSet<[i32; 3]> = big.iter().copied().collect();
        for p in small {
            for dx in 1 - gap..gap { for dy in 1 - gap..gap { for dz in 1 - gap..gap {
                if big.contains(&[p[0] + dx, p[1] + dy, p[2] + dz]) { return false; }
            }}}
        }
        return true;
    }
    for pa in a {
        for pb in b {
            let d = (pa[0]-pb[0]).abs().max((pa[1]-pb[1]).abs()).max((pa[2]-pb[2]).abs());
            if d < gap { return false; }
        }
    }
    true
}

// Rubber sits a hair proud of a one-block chassis so the chassis does not scrape.
pub const STANDARD_WHEEL_RADIUS: f32 = 0.53;

fn wheel_radius(slot: f32) -> f32 {
    if (slot - 1.0).abs() < 1.0e-6 { STANDARD_WHEEL_RADIUS } else { slot }
}

#[cfg(test)]
mod aero_tests {
    use super::*;

    #[test]
    fn nested_sport_suspension_keeps_its_locked_rotation_under_offset_wheel_load() {
        for nested in [false, true] {
            let mut world = KhysWorld::new();
            world.spawn_kontraktion_from_offsets(1, vec![[0.0; 3]], &[40.0], 0, [0.0, 100.0, 0.0]);
            world.spawn_kontraktion_from_offsets(2, vec![[0.0; 3], [0.0, -1.0, 0.0]], &[0.05, 0.53], 0, [0.0, 100.5, 0.0]);
            world.spawn_kontraktion_from_offsets(3,
                vec![[0.0; 3], [0.0, -1.0, 0.0], [0.0, -1.0, -1.0], [0.0, -1.0, -2.0]],
                &[0.25, 0.375, 0.375, 4.0], 0, [0.25, 100.0, 0.25]);
            world.spawn_kontraktion_from_offsets(4,
                vec![[0.0; 3], [0.0, 0.0, -0.81275]], &[0.05, 14.0], 0, [0.0, 99.25, -0.3125]);
            world.set_block_shapes(2, &[
                [0.0, 0.0, -0.5625, 0.0, 0.1875, 0.03125, 0.1875, 0.0, 0.0, 0.0, 1.0],
                [1.0, 0.0, 0.4625, 0.0, 0.0625, 0.03125, 0.0625, 0.0, 0.0, 0.0, 1.0],
                [1.0, 0.0, 0.396875, 0.0, 0.11875, 0.06875, 0.11875, 0.0, 0.0, 0.0, 1.0],
            ]);
            world.set_block_shapes(3, &[
                [0.0, 0.0, 0.0, 0.0, 0.125, 0.0625, 0.125, 0.0, 0.0, 0.0, 1.0],
                [3.0, -0.25, 0.25, 0.96875, 0.1875, 0.1875, 0.03125, 0.0, 0.0, 0.0, 1.0],
            ]);
            for (_, collider) in world.colliders.iter_mut() {
                collider.set_collision_groups(InteractionGroups::none());
            }
            if nested {
                world.process_cmd(PhysicsCmd::CreateRevoluteJoint {
                    joint_id: 10, a: 1, b: 2, anchor_a: [0.0; 3], anchor_b: [0.0, -0.5, 0.0], axis: [0.0, -1.0, 0.0],
                });
                world.process_cmd(PhysicsCmd::JointSetLimits { joint_id: 10, min: -0.005, max: 0.005 });
            }
            world.process_cmd(PhysicsCmd::CreatePrismaticJoint {
                joint_id: 11, a: if nested { 2 } else { 1 }, b: 3,
                anchor_a: if nested { [0.0, -1.0, 0.0] } else { [0.0, -0.5, 0.0] },
                anchor_b: [-0.25, -0.5, -0.25], axis: [0.0, -1.0, 0.0],
            });
            world.process_cmd(PhysicsCmd::JointSetLimits { joint_id: 11, min: -0.25, max: 0.0 });
            world.process_cmd(PhysicsCmd::JointSetMotorPosition {
                joint_id: 11, target_pos: 0.0, stiffness: 7531.587, damping: 1472.317,
                max_force: 43102.492, force_based: true,
            });
            world.process_cmd(PhysicsCmd::CreateRevoluteJoint {
                joint_id: 12, a: 3, b: 4, anchor_a: [-0.25, -0.75, -1.0625],
                anchor_b: [0.0, 0.0, -0.5], axis: [0.0, 0.0, -1.0],
            });
            world.set_parked(1, true);
            if !nested {
                world.set_parked(2, true);
                world.set_transform(2, [20.0, 100.5, 0.0], [0.0, 0.0, 0.0, 1.0]);
            }
            for _ in 0..600 {
                let saved_joints = if std::env::var_os("KOPER_SUSPENSION_TEST_NO_PROJECT").is_some() {
                    Some(std::mem::take(&mut world.joints))
                } else { None };
                world.step(1.0 / 60.0);
                if let Some(joints) = saved_joints { world.joints = joints; }
            }
            let a = world.bodies.get(world.kontras[&if nested { 2 } else { 1 }].body).unwrap();
            let b = world.bodies.get(world.kontras[&3].body).unwrap();
            let relative = a.rotation().inverse() * b.rotation();
            let angle = 2.0 * relative.xyz().length().atan2(relative.w.abs());
            eprintln!("nested={nested} locked_angle={angle} a_rot={:?} b_rot={:?} a_vel={:?} b_vel={:?}", a.rotation(), b.rotation(), a.angvel(), b.angvel());
            assert!(angle < 0.03, "nested={nested}: locked spring rotation sagged by {angle} radians");
        }
    }

    // a bearing in the world on a body it cannot turn straight: the ground is in the way
    #[test]
    fn a_world_bearing_on_a_jammed_body_does_not_throw_it() {
        for tipped in [30.0f32, 90.0, 150.0] {
            let mut world = KhysWorld::new();
            world.gravity = Vec3::new(0.0, -28.0, 0.0);
            for sx in -1..=1 { for sy in -1..=1 { for sz in -1..=1 {
                world.sections.upload([sx, sy, sz], Box::new([if sy < 0 { u64::MAX } else { 0 }; 64]), 0);
            } } }
            let offsets: Vec<[f32; 3]> = (0..16).map(|i| [(i & 1) as f32 - 0.5, (i >> 1 & 1) as f32 - 0.5, (i >> 2) as f32 - 1.5]).collect();
            world.spawn_kontraktion_from_offsets(1, offsets, &[0.53; 16], 0, [2.0, 1.0, 1.0]);
            world.process_cmd(PhysicsCmd::CreateRevoluteJoint {
                joint_id: 5, a: 1, b: 0, anchor_a: [-1.4375, -0.5, -0.5], anchor_b: [0.5625, 0.5, 0.5], axis: [1.0, 0.0, 0.0],
            });
            let turn = Quat::from_rotation_z(tipped.to_radians());
            let at = Vec3::new(0.5625, 0.5, 0.5) - turn * Vec3::new(-1.4375, -0.5, -0.5);
            world.set_transform(1, at.to_array(), turn.to_array());
            let mut fastest = 0.0f32;
            for _ in 0..240 {
                world.step(1.0 / 60.0);
                fastest = fastest.max(world.bodies.get(world.kontras[&1].body).unwrap().linvel().length());
            }
            assert!(fastest < 40.0, "tipped {tipped}: thrown at {fastest} blocks/s");
        }
    }

    #[test]
    fn an_undriven_world_hinge_does_not_jump_to_hundreds_in_one_step() {
        for (force, kept) in [(0.0f32, false), (5000.0, true)] {
            let mut world = KhysWorld::new();
            world.spawn_kontraktion_from_offsets(1, vec![[0.0; 3], [4.0, 0.0, 0.0]], &[1.0; 2], 0, [0.0, 100.0, 0.0]);
            world.process_cmd(PhysicsCmd::CreateRevoluteJoint {
                joint_id: 5, a: 1, b: 0, anchor_a: [0.0; 3], anchor_b: [0.0, 100.0, 0.0], axis: [0.0, 1.0, 0.0],
            });
            if force > 0.0 { world.process_cmd(PhysicsCmd::JointSetMotor { joint_id: 5, target_vel: 50.0, max_force: force }); }
            let before = world.hinged_before_step();
            let body = world.kontras[&1].body;
            world.bodies.get_mut(body).unwrap().set_linvel(Vec3::new(0.0, 0.0, 300.0), true);
            world.hold_flung_hinges(before);
            let speed = world.bodies.get(body).unwrap().linvel().length();
            assert_eq!(speed > 100.0, kept, "motor force {force}: {speed} blocks/s");
        }
    }

    // a scrap plate weighs 8 grams, and a hammer blow meant for a block sent it off at 1700 blocks/s
    #[test]
    fn a_blow_moves_a_tiny_body_no_faster_than_the_cap() {
        let mut world = KhysWorld::new();
        world.spawn_kontraktion_from_offsets(1, vec![[0.0; 3]], &[0.008], 0, [0.0, 100.0, 0.0]);
        world.spawn_kontraktion_from_offsets(2, vec![[0.0; 3]], &[2.0], 0, [20.0, 100.0, 0.0]);
        world.process_cmd(PhysicsCmd::ApplyImpulseAtPoint { id: 1, imp: [14.0, 0.0, 0.0], point: [0.0, 100.0, 0.0] });
        world.process_cmd(PhysicsCmd::ApplyImpulseAtPoint { id: 2, imp: [14.0, 0.0, 0.0], point: [20.0, 100.0, 0.0] });
        let speed = |world: &KhysWorld, id: i64| world.bodies.get(world.kontras[&id].body).unwrap().linvel().x;
        assert!(speed(&world, 1) > 1.0 && speed(&world, 1) <= MAX_BLOW_SPEED * 1.01, "{}", speed(&world, 1));
        let heavy = world.bodies.get(world.kontras[&2].body).unwrap().mass();
        assert!((speed(&world, 2) - 14.0 / heavy).abs() < 0.01, "a normal blow changed: {}", speed(&world, 2));
    }

    fn wing() -> AeroSurface {
        AeroSurface {
            off: Vec3::ZERO,
            normal: Vec3::Y,
            area: 1.0,
            cd: 0.8,
            cl: 2.0, propeller: 2.0,
            buoy: 0.0,
            chunky: false,
        }
    }

    fn one_block(mode: AeroMode, gravity: Vec3) -> KhysWorld {
        let mut world = KhysWorld::new();
        world.gravity = gravity;
        world.spawn_kontraktion_from_offsets(1, vec![[0.0, 0.0, 0.0]], &[1.0], 0, [0.0, 100.0, 0.0]);
        let kontra = world.kontras.get_mut(&1).unwrap();
        kontra.aero_mode = mode;
        kontra.aero.push(wing());
        world
    }

    #[test]
    fn wings_cannot_hover_from_rest() {
        for mode in [AeroMode::Low, AeroMode::Correct, AeroMode::Extreme] {
            let mut world = one_block(mode, Vec3::new(0.0, -28.0, 0.0));
            for _ in 0..120 { world.step(1.0 / 60.0); }
            let body = world.bodies.get(world.kontras[&1].body).unwrap();
            assert!(body.translation().y < 90.0, "{mode:?} hovered at {}", body.translation().y);
        }
    }

    #[test]
    fn airflow_never_accelerates_a_coasting_body() {
        for mode in [AeroMode::Low, AeroMode::Correct, AeroMode::Extreme] {
            let mut world = one_block(mode, Vec3::ZERO);
            let handle = world.kontras[&1].body;
            world.bodies.get_mut(handle).unwrap().set_linvel(Vec3::new(10.0, 0.0, 0.0), true);
            for _ in 0..120 { world.step(1.0 / 60.0); }
            let speed = world.bodies.get(handle).unwrap().linvel().length();
            assert!(speed < 9.9, "{mode:?} added or retained energy: {speed}");
        }
    }

    fn glider(mode: AeroMode) -> (f32, f32, f32) {
        let mut world = KhysWorld::new();
        let mut offsets = Vec::new();
        let mut masses = Vec::new();
        for z in -4..=3 {
            offsets.push([0.0, 0.0, z as f32]);
            masses.push(1.0);
        }
        for x in [-3, -2, -1, 1, 2, 3] {
            offsets.push([x as f32, 0.0, 0.0]);
            masses.push(0.3);
        }
        for x in [-1, 1] {
            offsets.push([x as f32, 0.0, -4.0]);
            masses.push(0.3);
        }
        world.spawn_kontraktion_from_offsets(1, offsets, &masses, 0, [0.0, 100.0, 0.0]);
        let kontra = world.kontras.get_mut(&1).unwrap();
        kontra.aero_mode = mode;
        for x in -3..=3 {
            let mut surface = wing();
            surface.off = Vec3::new(x as f32, 0.0, 0.0);
            kontra.aero.push(surface);
        }
        for x in -1..=1 {
            let mut surface = wing();
            surface.off = Vec3::new(x as f32, 0.0, -4.0);
            surface.area = 0.65;
            kontra.aero.push(surface);
        }
        let handle = kontra.body;
        world.bodies.get_mut(handle).unwrap().set_linvel(Vec3::new(0.0, -1.0, 16.0), true);
        for _ in 0..180 { world.step(1.0 / 60.0); }
        let body = world.bodies.get(handle).unwrap();
        (body.translation().z, body.translation().y, body.linvel().length())
    }

    #[test]
    fn balloons_have_a_stable_altitude_and_kill_bobbing() {
        let equilibrium = 64.0 + 180.0 * 20.0f32.ln();
        for mode in [AeroMode::Low, AeroMode::Correct, AeroMode::Extreme] {
            let mut world = KhysWorld::new();
            world.spawn_kontraktion_from_offsets(
                1, vec![[0.0, 0.0, 0.0]], &[1.0], 0, [0.0, equilibrium, 0.0],
            );
            let kontra = world.kontras.get_mut(&1).unwrap();
            kontra.aero_mode = mode;
            kontra.aero.push(AeroSurface {
                off: Vec3::ZERO,
                normal: Vec3::Y,
                area: 1.0,
                cd: 0.47,
                cl: 0.0, propeller: 0.0,
                buoy: 20.0,
                chunky: false,
            });
            let handle = kontra.body;
            world.bodies.get_mut(handle).unwrap().set_linvel(Vec3::new(3.0, 8.0, 0.0), true);
            for _ in 0..900 { world.step(1.0 / 60.0); }
            let body = world.bodies.get(handle).unwrap();
            let height_error = (body.translation().y - equilibrium).abs();
            assert!(height_error < 35.0, "{mode:?} balloon missed equilibrium by {height_error}");
            assert!(body.linvel().length() < 4.0, "{mode:?} balloon kept bobbing at {:?}", body.linvel());
        }
    }

    // fill a slab of water via the section fluid path, y in [wy0, wy1]
    pub(super) fn flood(world: &mut KhysWorld, wy0: i32, wy1: i32) {
        for sx in -2..=2 { for sz in -2..=2 {
            for sy in sections::sec_coord(wy0)..=sections::sec_coord(wy1) {
                world.sections.upload([sx, sy, sz], Box::new([0u64; 64]), 0);
                let mut bits = Box::new([0u64; 64]);
                for ly in 0..16 {
                    let wy = sy * 16 + ly;
                    if wy < wy0 || wy > wy1 { continue; }
                    for lz in 0..16 { for lx in 0..16 {
                        let idx = ((ly * 16 + lz) * 16 + lx) as usize;
                        bits[idx >> 6] |= 1u64 << (idx & 63);
                    }}
                }
                world.sections.upload_fluids([sx, sy, sz], bits);
            }
        }}
    }

    #[test]
    fn light_blocks_float_heavy_blocks_sink() {
        for (mass, floats) in [(0.5f32, true), (3.0f32, false)] {
            let mut world = KhysWorld::new();
            flood(&mut world, 0, 40);
            world.spawn_kontraktion_from_offsets(1, vec![[0.0, 0.0, 0.0]], &[mass], 0, [8.0, 38.0, 8.0]);
            for _ in 0..600 { world.step(1.0 / 60.0); }
            let y = world.bodies.get(world.kontras[&1].body).unwrap().translation().y;
            if floats {
                assert!(y > 36.0, "mass {mass} sank to y={y}, should float near the surface");
            } else {
                assert!(y < 34.0, "mass {mass} floats at y={y}, should sink");
            }
        }
    }

    // a floater block lifts eight times its weight and floats with its centre over the water's cell (owner
    // 2026-12-16): it has to settle there, not jump out and fall back in forever
    #[test]
    fn a_strong_floater_settles_with_its_centre_over_the_water_cell() {
        let mut world = KhysWorld::new();
        flood(&mut world, 0, 40);
        world.spawn_kontraktion_from_offsets(1, vec![[0.0, 0.0, 0.0]], &[0.6], 0, [8.5, 41.5, 8.5]);
        world.kontras.get_mut(&1).unwrap().buoy_volumes.insert([0, 0, 0], 5.0);
        let (mut lo, mut hi) = (f32::MAX, f32::MIN);
        for i in 0..900 {
            world.step(1.0 / 60.0);
            if i >= 600 {
                let y = world.bodies.get(world.kontras[&1].body).unwrap().translation().y;
                lo = lo.min(y);
                hi = hi.max(y);
            }
        }
        assert!(hi - lo < 0.05, "the floater still bobs {lo}..{hi}");
        assert!(lo > 40.0 && hi < 41.6, "the floater rests at {lo}..{hi}, not on the surface");
    }

    #[test]
    fn floater_settles_instead_of_bobbing_forever() {
        let mut world = KhysWorld::new();
        flood(&mut world, 0, 40);
        world.spawn_kontraktion_from_offsets(1, vec![[0.0, 0.0, 0.0]], &[0.5], 0, [8.0, 50.0, 8.0]);
        for _ in 0..900 { world.step(1.0 / 60.0); }
        let v = world.bodies.get(world.kontras[&1].body).unwrap().linvel().length();
        assert!(v < 0.5, "still bobbing at |v|={v}");
    }

    // buoyancy used to restart rapier's sleep timer every step, so nothing resting on water ever slept
    // (1000 floaters in the khysload bench: 46 ms per step, 12 asleep). a settled floater must sleep,
    // and draining the water under it must wake it so it falls instead of hovering
    #[test]
    fn resting_floater_sleeps_and_wakes_when_the_water_drains() {
        let mut world = KhysWorld::new();
        flood(&mut world, 0, 40);
        world.spawn_kontraktion_from_offsets(1, vec![[0.0, 0.0, 0.0]], &[0.5], 0, [8.0, 50.0, 8.0]);
        for _ in 0..1800 { world.step(1.0 / 60.0); }
        let handle = world.kontras[&1].body;
        assert!(world.bodies.get(handle).unwrap().is_sleeping(), "a floater at rest never fell asleep");
        let floating_y = world.bodies.get(handle).unwrap().translation().y;

        for sx in -2..=2 { for sz in -2..=2 {
            for sy in sections::sec_coord(0)..=sections::sec_coord(40) {
                world.process_cmd(PhysicsCmd::UploadSectionFluids { pos: [sx, sy, sz], bits: Box::new([0u64; 64]) });
            }
        }}
        assert!(!world.bodies.get(handle).unwrap().is_sleeping(), "draining the pool did not wake the floater");
        for _ in 0..120 { world.step(1.0 / 60.0); }
        let y = world.bodies.get(handle).unwrap().translation().y;
        assert!(y < floating_y - 5.0, "the floater hovers at y={y} over a drained pool (floated at {floating_y})");
    }

    #[test]
    fn water_drag_uses_velocity_at_the_mass_center() {
        let mut world = KhysWorld::new();
        world.gravity = Vec3::ZERO;
        flood(&mut world, 0, 40);
        world.spawn_kontraktion_from_offsets(1, vec![[0.0, 8.0, 0.0]], &[1.0], 0, [8.0, 12.0, 8.0]);

        let handle = world.kontras[&1].body;
        let body = &mut world.bodies[handle];
        body.recompute_mass_properties_from_colliders(&world.colliders);
        assert!((body.local_center_of_mass().y - 8.0).abs() < 1e-4);
        body.set_angvel(Vec3::new(0.0, 0.0, 1.0), true);
        world.apply_water(1.0 / 60.0);

        let force = world.bodies[handle].user_force();
        assert!(force.length() < 1e-4, "water pushed a stationary mass center: {force:?}");
    }

    #[test]
    fn a_light_build_deep_underwater_is_not_launched() {
        // buoyancy used to run TWICE — apply_water per block, plus a legacy whole-body shove of one
        // displaced mass per submerged block that ignored the block's real mass. a light build got
        // roughly two gravities upward and came out of the water like a cannon shot.
        let mut world = KhysWorld::new();
        flood(&mut world, 0, 40);
        world.spawn_kontraktion_from_offsets(
            1, vec![[0.0, 0.0, 0.0], [0.0, 1.0, 0.0], [1.0, 0.0, 0.0], [-1.0, 0.0, 0.0]],
            &[0.5, 0.5, 0.5, 0.5], 0, [8.0, 12.0, 8.0]);

        let mut peak_y: f32 = 0.0;
        let mut peak_up: f32 = 0.0;
        for _ in 0..900 {
            world.step(1.0 / 60.0);
            let b = world.bodies.get(world.kontras[&1].body).unwrap();
            peak_y = peak_y.max(b.translation().y);
            peak_up = peak_up.max(b.linvel().y);
        }
        // it should rise to the surface and stay there, not get fired through it
        assert!(peak_up < 12.0, "launched out of the water at {peak_up} blocks/s");
        assert!(peak_y < 46.0, "flew to y={peak_y}, well past the surface at 40");
    }

    #[test]
    fn revolute_motor_spins_the_wheel() {
        let mut world = KhysWorld::new();
        world.gravity = Vec3::ZERO;
        world.spawn_kontraktion_from_offsets(1, vec![[0.0, 0.0, 0.0]], &[5.0], 0, [0.0, 100.0, 0.0]);
        world.spawn_kontraktion_from_offsets(2, vec![[0.0, 0.0, 0.0]], &[1.0], 0, [2.0, 100.0, 0.0]);
        world.process_cmd(PhysicsCmd::CreateRevoluteJoint {
            joint_id: 7, a: 1, b: 2,
            anchor_a: [1.0, 0.0, 0.0], anchor_b: [-1.0, 0.0, 0.0], axis: [1.0, 0.0, 0.0],
        });
        world.process_cmd(PhysicsCmd::JointSetLimits {
            joint_id: 7, min: -0.6, max: 0.6,
        });
        world.process_cmd(PhysicsCmd::JointClearLimits { joint_id: 7 });
        world.process_cmd(PhysicsCmd::JointSetMotor { joint_id: 7, target_vel: 6.0, max_force: 500.0 });
        for _ in 0..240 { world.step(1.0 / 60.0); }
        let snap = world.build_snapshot();
        let js = snap.joints.get(&7).expect("joint state missing from snapshot");
        assert!(js[1].abs() > 2.0, "motor never spun up, axis vel = {}", js[1]);
        assert!(js[0].abs() > 0.6, "cleared joint limit still blocked rotation at {}", js[0]);
        // bodies stay welded at the anchors — distance must hold ~2.0
        let t1 = world.bodies.get(world.kontras[&1].body).unwrap().translation();
        let t2 = world.bodies.get(world.kontras[&2].body).unwrap().translation();
        let d = ((t2.x-t1.x).powi(2) + (t2.y-t1.y).powi(2) + (t2.z-t1.z).powi(2)).sqrt();
        assert!((d - 2.0).abs() < 0.3, "joint drifted apart: distance {d}");
    }

    #[test]
    fn revolute_motor_reaches_its_commanded_speed_quickly() {
        let mut world = KhysWorld::new();
        world.gravity = Vec3::ZERO;
        world.spawn_kontraktion_from_offsets(
            1, vec![[0.0, 0.0, 0.0]], &[80.0], 0, [0.0, 100.0, 0.0]);
        world.spawn_kontraktion_from_offsets(
            2, vec![[0.0, 0.0, 0.0]], &[8.0], 0, [2.0, 100.0, 0.0]);
        world.process_cmd(PhysicsCmd::CreateRevoluteJoint {
            joint_id: 8,
            a: 1,
            b: 2,
            anchor_a: [1.0, 0.0, 0.0],
            anchor_b: [-1.0, 0.0, 0.0],
            axis: [1.0, 0.0, 0.0],
        });
        world.process_cmd(PhysicsCmd::JointSetMotor {
            joint_id: 8,
            target_vel: 16.75,
            max_force: 5_120.0,
        });
        for _ in 0..60 {
            world.step(1.0 / 60.0);
        }
        let speed = world.build_snapshot().joints[&8][1].abs();
        assert!(speed > 15.0, "motor only reached {speed} rad/s after one second");
    }

    #[test]
    fn position_motor_holds_a_limited_steering_bearing() {
        let mut world = KhysWorld::new();
        world.gravity = Vec3::ZERO;
        world.spawn_kontraktion_from_offsets(
            1, vec![[0.0, 0.0, 0.0]], &[20.0], 0, [0.0, 100.0, 0.0]);
        world.spawn_kontraktion_from_offsets(
            2, vec![[0.0, 0.0, 0.0]], &[2.0], 0, [2.0, 100.0, 0.0]);
        world.process_cmd(PhysicsCmd::CreateRevoluteJoint {
            joint_id: 9,
            a: 1,
            b: 2,
            anchor_a: [1.0, 0.0, 0.0],
            anchor_b: [-1.0, 0.0, 0.0],
            axis: [0.0, 1.0, 0.0],
        });
        world.process_cmd(PhysicsCmd::JointSetLimits {
            joint_id: 9, min: -0.6, max: 0.6,
        });
        world.process_cmd(PhysicsCmd::JointSetMotorPosition {
            joint_id: 9,
            target_pos: 0.5,
            stiffness: 65.0,
            damping: 14.0,
            max_force: 800.0,
            force_based: false,
        });
        for _ in 0..180 { world.step(1.0 / 60.0); }
        let turned = world.build_snapshot().joints[&9];
        assert!(turned[0] > 0.35 && turned[0] <= 0.61,
            "steering missed or crossed its limit: angle={}", turned[0]);

        world.process_cmd(PhysicsCmd::JointSetMotorPosition {
            joint_id: 9,
            target_pos: 0.0,
            stiffness: 65.0,
            damping: 14.0,
            max_force: 800.0,
            force_based: false,
        });
        for _ in 0..180 { world.step(1.0 / 60.0); }
        let centered = world.build_snapshot().joints[&9];
        assert!(centered[0].abs() < 0.04 && centered[1].abs() < 0.04,
            "steering kept rotating after release: state={centered:?}");
    }

    #[test]
    fn world_revolute_keeps_a_static_bearing_in_place() {
        let mut world = KhysWorld::new();
        world.gravity = Vec3::ZERO;
        world.spawn_kontraktion_from_offsets(1, vec![[0.0, 0.0, 0.0]], &[2.0], 0, [4.0, 20.0, 7.0]);
        world.process_cmd(PhysicsCmd::CreateRevoluteJoint {
            joint_id: 8,
            a: 1,
            b: 0,
            anchor_a: [0.0, 0.0, 0.0],
            anchor_b: [4.0, 20.0, 7.0],
            axis: [0.0, 1.0, 0.0],
        });
        world.process_cmd(PhysicsCmd::JointSetMotor { joint_id: 8, target_vel: 5.0, max_force: 300.0 });
        for _ in 0..120 { world.step(1.0 / 60.0); }
        let snap = world.build_snapshot();
        let pos = snap.kontras[&1].pos;
        assert!((Vec3::from(pos) - Vec3::new(4.0, 20.0, 7.0)).length() < 0.15);
        assert!(snap.joints[&8][1].abs() > 1.0);
    }

    #[test]
    fn bearing_angle_keeps_counting_past_one_turn() {
        let mut world = KhysWorld::new();
        world.gravity = Vec3::ZERO;
        world.spawn_kontraktion_from_offsets(1, vec![[0.0, 0.0, 0.0]], &[2.0], 0, [4.0, 20.0, 7.0]);
        world.process_cmd(PhysicsCmd::CreateRevoluteJoint {
            joint_id: 8, a: 1, b: 0,
            anchor_a: [0.0, 0.0, 0.0], anchor_b: [4.0, 20.0, 7.0], axis: [0.0, 1.0, 0.0],
        });
        world.process_cmd(PhysicsCmd::JointSetMotor { joint_id: 8, target_vel: 5.0, max_force: 300.0 });
        for _ in 0..240 { world.step(1.0 / 60.0); }
        let state = world.build_snapshot().joints[&8];
        // 4s at up to 5 rad/s is ~3 turns, the raw angle alone would still sit inside +-pi
        assert!(state[2].abs() > 2.0 * std::f32::consts::TAU, "unwrap lost turns: {state:?}");
        assert!(state[0].abs() <= std::f32::consts::PI + 1e-3);
    }

    #[test]
    fn idle_world_bearing_does_not_wobble_sideways() {
        let mut world = KhysWorld::new();
        world.spawn_kontraktion_from_offsets(
            1, vec![[0.0, 0.0, 0.0]], &[2.0], 0, [4.0, 20.0, 7.0]);
        world.process_cmd(PhysicsCmd::CreateRevoluteJoint {
            joint_id: 8,
            a: 1,
            b: 0,
            anchor_a: [0.0, 0.0, 0.0],
            anchor_b: [4.0, 20.0, 7.0],
            axis: [0.0, 1.0, 0.0],
        });
        for _ in 0..600 { world.step(1.0 / 60.0); }

        let body = world.bodies.get(world.kontras[&1].body).unwrap();
        assert!((body.translation() - Vec3::new(4.0, 20.0, 7.0)).length() < 0.002);
        let sideways_spin = Vec3::new(body.angvel().x, 0.0, body.angvel().z).length();
        assert!(sideways_spin < 0.002, "idle bearing has sideways angular velocity {sideways_spin}");
        assert!(body.is_sleeping(), "idle bearing never settled to sleep");
    }

    #[test]
    fn translated_static_wheel_stays_on_its_rapier_anchor() {
        let mut world = KhysWorld::new();
        world.spawn_kontraktion_from_offsets(
            1, vec![[0.0, 0.0, 0.0]], &[8.0], 0, [4.0, 21.0, 7.0]);
        world.process_cmd(PhysicsCmd::SetTransform {
            id: 1,
            pos: [4.0, 20.0, 7.0],
            rot: [0.0, 0.0, 0.0, 1.0],
        });
        world.set_block_materials(1, &[[1.5, 0.05, 1.0, 0.0, 1.0, 0.0,
            0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0]]);
        world.process_cmd(PhysicsCmd::CreateRevoluteJoint {
            joint_id: 8,
            a: 1,
            b: 0,
            anchor_a: [0.0, 0.0, 0.0],
            anchor_b: [4.0, 20.0, 7.0],
            axis: [0.0, 1.0, 0.0],
        });
        world.process_cmd(PhysicsCmd::JointSetMotor {
            joint_id: 8,
            target_vel: 8.0,
            max_force: 500.0,
        });
        for _ in 0..600 { world.step(1.0 / 60.0); }

        let body = world.bodies.get(world.kontras[&1].body).unwrap();
        assert!((body.translation() - Vec3::new(4.0, 20.0, 7.0)).length() < 0.003);
        assert!(body.angvel().y.abs() > 6.0, "wheel motor did not reach its target speed");
        assert!(Vec3::new(body.angvel().x, 0.0, body.angvel().z).length() < 0.003);
    }

    // a floor of stone at y -1 and bottom slabs at y 0 from z = from_z on
    fn slab_world(from_z: usize) -> KhysWorld {
        let mut world = KhysWorld::new();
        let mut floor = Box::new([0u64; 64]);
        for z in 0..16usize { for x in 0..16usize {
            let idx = (15 * 16 + z) * 16 + x;
            floor[idx >> 6] |= 1u64 << (idx & 63);
        }}
        world.sections.upload([0, -1, 0], floor, 0);
        let mut shapes: HashMap<u16, Vec<[f32; 6]>> = HashMap::new();
        for z in from_z..16usize { for x in 0..16usize {
            shapes.insert(((0 * 16 + z) * 16 + x) as u16, vec![[0.0, 0.0, 0.0, 1.0, 0.5, 1.0]]);
        }}
        world.sections.upload_shaped([0, 0, 0], Box::new([0u64; 64]), shapes, 0);
        world
    }

    // a slab was a whole cube to physics: everything parked half a block above slabs
    #[test]
    fn a_block_rests_on_a_slab_not_half_a_block_above_it() {
        let mut world = slab_world(0);
        world.spawn_kontraktion_from_offsets(1, vec![[0.0, 0.0, 0.0]], &[10.0], 0, [8.5, 1.6, 8.5]);
        for _ in 0..180 { world.step(1.0 / 60.0); }
        let y = world.bodies.get(world.kontras[&1].body).unwrap().translation().y;
        assert!((y - 1.0).abs() < 0.05, "a block on a bottom slab rests at y={y}, the slab top is 0.5 so it belongs at 1.0");
    }

    // and a slab was a full block step, so nothing drove up onto one
    #[test]
    fn a_car_drives_up_onto_slabs() {
        let mut world = slab_world(12);
        world.spawn_kontraktion_from_offsets(1, vec![[0.0, 0.0, 0.0]], &[20.0], 0, [8.0, 0.6, 6.0]);
        let wheels = [
            (2, [7.0, 0.6, 5.0], [-1.0, 0.0, -1.0]),
            (3, [9.0, 0.6, 5.0], [ 1.0, 0.0, -1.0]),
            (4, [7.0, 0.6, 7.0], [-1.0, 0.0,  1.0]),
            (5, [9.0, 0.6, 7.0], [ 1.0, 0.0,  1.0]),
        ];
        for (index, (id, position, chassis_anchor)) in wheels.into_iter().enumerate() {
            world.spawn_kontraktion_from_offsets(id, vec![[0.0, 0.0, 0.0]], &[4.0], 0, position);
            world.set_block_materials(id, &[[1.5, 0.0, 0.8125, 1.0, 0.0, 0.0,
                0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0]]);
            let joint_id = 20 + index as i64;
            world.process_cmd(PhysicsCmd::CreateRevoluteJoint {
                joint_id, a: 1, b: id, anchor_a: chassis_anchor, anchor_b: [0.0, 0.0, 0.0], axis: [1.0, 0.0, 0.0],
            });
            world.process_cmd(PhysicsCmd::JointSetMotor { joint_id, target_vel: 6.0, max_force: 800.0 });
        }
        // on flat stone the chassis rides at about 0.6; up on the slabs half a block higher
        let mut best = (0.0f32, 0.0f32);
        for _ in 0..360 {
            world.step(1.0 / 60.0);
            let t = world.bodies.get(world.kontras[&1].body).unwrap().translation();
            if t.z > 15.0 { break; }
            if t.z > 13.5 { best = (t.z, t.y); }
        }
        assert!(best.0 > 13.5 && best.1 > 0.95, "the car did not get up onto the slabs: chassis over them at z={} y={}", best.0, best.1);
    }

    fn half_step_street(grade: f32) -> KhysWorld {
        let mut world = KhysWorld::new();
        let run = (0.5 / grade) as i32;
        let end = 12 + 16 * run;
        for sy in -1..=1 { for sz in -1..=6 {
            let mut solid = Box::new([0u64; 64]);
            let mut shapes = HashMap::new();
            for y in 0..16 { for z in 0..16 { for x in 0..16 {
                let wz = sz * 16 + z;
                let steps = if wz < 12 { 0 } else if wz < end { (wz - 12) / run + 1 }
                    else if wz < end + 8 { 16 }
                    else { (16 - (wz - end - 8) / run).max(0) };
                let top = steps as f32 * 0.5;
                let wy = (sy * 16 + y) as f32;
                let index = ((y * 16 + z) * 16 + x) as usize;
                if wy + 1.0 <= top {
                    solid[index >> 6] |= 1u64 << (index & 63);
                } else if wy < top {
                    shapes.insert(index as u16, vec![[0.0, 0.0, 0.0, 1.0, top - wy, 1.0]]);
                }
            }}}
            world.sections.upload_shaped([0, sy, sz], solid, shapes, 0);
        }}
        world.spawn_kontraktion_from_offsets(1, vec![[0.0, 0.0, 0.0]], &[20.0], 0, [8.0, 1.2, 5.0]);
        for (index, (id, x, z)) in [(2, -1.0, -2.0), (3, 1.0, -2.0), (4, -1.0, 2.0), (5, 1.0, 2.0)].into_iter().enumerate() {
            world.spawn_kontraktion_from_offsets(id, vec![[0.0, 0.0, 0.0]], &[4.0], 0, [8.0 + x, 0.6, 5.0 + z]);
            world.set_block_materials(id, &[[1.5, 0.0, 1.0, 1.0, 0.0, 0.0,
                0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0]]);
            world.process_cmd(PhysicsCmd::CreateRevoluteJoint { joint_id: 80 + index as i64, a: 1, b: id,
                anchor_a: [x, -0.6, z], anchor_b: [0.0, 0.0, 0.0], axis: [1.0, 0.0, 0.0] });
        }
        world
    }

    #[test]
    fn a_car_keeps_rolling_up_and_down_a_half_step_street() {
        let mut failures = Vec::new();
        for grade in [0.25, 0.5] { for target in [6.0, 16.75] {
            let mut world = half_step_street(grade);
            for id in 80..84 { world.process_cmd(PhysicsCmd::JointSetMotor { joint_id: id, target_vel: target, max_force: 800.0 }); }
            let end = 12.0 + 8.0 / grade;
            let descent = end + 8.0;
            let mut min_up = f32::MAX;
            let mut min_down = f32::MAX;
            let mut max_vy = 0.0f32;
            let mut final_z = 0.0;
            for step in 0..2400 {
                if step % 300 == 0 {
                    // The game streams these again when wanted; this finite native fixture has no Java slurper.
                    let terrain: Vec<_> = world.sections.sections.iter()
                        .map(|(key, section)| (*key, section.bits.clone(), section.shapes.clone())).collect();
                    for (key, bits, shapes) in terrain {
                        world.sections.upload_shaped(key, bits, shapes, world.step_count);
                    }
                }
                world.step(1.0 / 60.0);
                let b = &world.bodies[world.kontras[&1].body];
                let z = b.translation().z;
                final_z = z;
                if z > 16.0 && z < end - 3.0 { min_up = min_up.min(b.linvel().z); }
                if z > descent + 4.0 && z < descent + 8.0 / grade - 3.0 { min_down = min_down.min(b.linvel().z); }
                if z > 16.0 && z < descent + 8.0 / grade { max_vy = max_vy.max(b.linvel().y.abs()); }
                if z > descent + 8.0 / grade + 3.0 { break; }
            }
            eprintln!("street grade={grade} target={target}: z={final_z:.3} min_up={min_up:.3} min_down={min_down:.3} max_vy={max_vy:.3}");
            if final_z <= descent + 8.0 / grade || min_up == f32::MAX || min_down == f32::MAX || min_up <= target * 0.53 * 0.6 || min_down <= target * 0.53 * 0.6
                || max_vy > target * 0.53 * grade + 1.5 {
                let b = &world.bodies[world.kontras[&1].body];
                eprintln!("failed chassis pos={:?} rot={:?} vel={:?} spin={:?}", b.translation(), b.rotation(), b.linvel(), b.angvel());
                failures.push((grade, target, final_z, min_up, min_down));
            }
        }}
        assert!(failures.is_empty(), "street traversal lost rolling speed: {failures:?}");
    }

    #[test]
    fn street_prediction_preserves_flat_and_offset_tyre_contact_height() {
        for terrain in [false, true] { for vertical in [false, true] {
            let mut world = if terrain { slab_world(0) } else { KhysWorld::new() };
            if !terrain {
                world.spawn_kontraktion_from_offsets(2, vec![[0.0, 0.0, 0.0]], &[20.0], 0, [8.0, 0.0, 8.0]);
                world.bodies[world.kontras[&2].body].set_body_type(RigidBodyType::Fixed, true);
            }
            world.spawn_kontraktion_from_offsets(1, vec![[0.0, 0.0, 0.0]], &[4.0], 0, [8.0, 2.0, 8.0]);
            world.set_block_materials(1, &[[1.5, 0.0, 1.0, if vertical { 0.0 } else { 1.0 }, if vertical { 1.0 } else { 0.0 }, 0.0,
                0.0, 0.0, 0.0, 0.25, 0.2, 0.25, 0.0, 0.0, 0.0]]);
            // Lock orientation to isolate collider size and offset from a disc falling onto its rim.
            world.bodies[world.kontras[&1].body].lock_rotations(true, true);
            for _ in 0..240 { world.step(1.0 / 60.0); }
            let y = world.bodies[world.kontras[&1].body].translation().y;
            let expected = if vertical { 0.425 } else { 0.83 };
            assert!((y - expected).abs() < 0.025,
                "prediction inflated or misplaced the tyre: terrain={terrain} vertical={vertical} y={y} expected={expected}");
        }}
    }

    #[test]
    fn street_support_rejects_narrow_rails_and_tall_walls() {
        let mut erased_obstacles = Vec::new();
        for (radius, rail_min, rail_max) in [(0.53, 0.5, 1.0), (0.8125, 1.3, 1.5)] {
            let mut world = half_step_street(0.25);
            let section = world.sections.sections.get_mut(&[0, 0, 0]).unwrap();
            for x in 0..16 {
                section.shapes.get_mut(&((12 * 16 + x) as u16)).unwrap()
                    .push([0.0, rail_min, 0.1, 1.0, rail_max, 0.2]);
            }
            if wheel_street_support(&world.sections, Vec3::new(8.5, radius, 11.7), Vec3::X, radius).is_some() {
                erased_obstacles.push(format!("off-center rail radius={radius} rail={rail_min}..{rail_max}"));
            }
        }
        let mut overhang = half_step_street(0.25);
        for x in 0..16 { overhang.sections.set_block(x, 1, 12, true); }
        if wheel_street_support(&overhang.sections, Vec3::new(8.5, 1.3, 11.7), Vec3::X, 0.8125).is_some() {
            erased_obstacles.push("full-cube overhang y=1..2".to_owned());
        }
        assert!(erased_obstacles.is_empty(), "street interpolation erased obstacles: {erased_obstacles:?}");
        for (height, min_z, max_z) in [(0.75, 0.375, 0.625), (3.0, 0.0, 1.0)] {
            let mut world = slab_world(16);
            let mut shapes = HashMap::new();
            for x in 0..16 { for y in 0..height.ceil() as i32 {
                shapes.insert(((y * 16 + 12) * 16 + x) as u16,
                    vec![[0.0, 0.0, min_z, 1.0, (height - y as f32).min(1.0), max_z]]);
            }}
            world.sections.upload_shaped([0, 0, 0], Box::new([0; 64]), shapes, 0);
            assert!(wheel_street_support(&world.sections, Vec3::new(8.5, 0.53, 11.5), Vec3::X, 0.53).is_none(),
                "street interpolation smoothed a rail or wall: height={height}");
        }
    }

    #[test]
    fn four_motorized_wheels_drive_a_chassis() {
        let mut world = KhysWorld::new();
        let mut floor = Box::new([0u64; 64]);
        for z in 0..16usize {
            for x in 0..16usize {
                let idx = (15 * 16 + z) * 16 + x;
                floor[idx >> 6] |= 1u64 << (idx & 63);
            }
        }
        world.sections.upload([0, -1, 0], floor, 0);

        world.spawn_kontraktion_from_offsets(1, vec![[0.0, 0.0, 0.0]], &[20.0], 0, [8.0, 0.5, 8.0]);
        let wheels = [
            (2, [7.0, 0.5, 7.0], [-1.0, 0.0, -1.0]),
            (3, [9.0, 0.5, 7.0], [ 1.0, 0.0, -1.0]),
            (4, [7.0, 0.5, 9.0], [-1.0, 0.0,  1.0]),
            (5, [9.0, 0.5, 9.0], [ 1.0, 0.0,  1.0]),
        ];
        for (index, (id, position, chassis_anchor)) in wheels.into_iter().enumerate() {
            world.spawn_kontraktion_from_offsets(id, vec![[0.0, 0.0, 0.0]], &[4.0], 0, position);
            world.set_block_materials(id, &[[1.5, 0.0, 1.0, 1.0, 0.0, 0.0,
                0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0]]);
            let joint_id = 20 + index as i64;
            world.process_cmd(PhysicsCmd::CreateRevoluteJoint {
                joint_id,
                a: 1,
                b: id,
                anchor_a: chassis_anchor,
                anchor_b: [0.0, 0.0, 0.0],
                axis: [1.0, 0.0, 0.0],
            });
            world.process_cmd(PhysicsCmd::JointSetMotor {
                joint_id,
                target_vel: 8.0,
                max_force: 800.0,
            });
        }
        for _ in 0..240 { world.step(1.0 / 60.0); }
        let chassis = world.bodies.get(world.kontras[&1].body).unwrap();
        assert!((chassis.translation().z - 8.0).abs() > 3.0,
            "wheel motors spun but chassis only reached z={}", chassis.translation().z);
    }

    // the free-spinning motor test above passes even with a useless motor, because nothing pushes back.
    // put a real car's weight on the wheels and a weak motor shows up immediately: it crawls.
    #[test]
    fn a_loaded_car_reaches_the_wheel_speed_it_was_told() {
        let mut world = KhysWorld::new();
        let mut floor = Box::new([0u64; 64]);
        for z in 0..16usize {
            for x in 0..16usize {
                let idx = (15 * 16 + z) * 16 + x;
                floor[idx >> 6] |= 1u64 << (idx & 63);
            }
        }
        world.sections.upload([0, -1, 0], floor, 0);

        world.spawn_kontraktion_from_offsets(1, vec![[0.0, 0.0, 0.0]], &[240.0], 0, [8.0, 1.5, 8.0]);
        let wheels = [
            (2, [7.0, 0.5, 7.0], [-1.0, -1.0, -1.0]),
            (3, [9.0, 0.5, 7.0], [ 1.0, -1.0, -1.0]),
            (4, [7.0, 0.5, 9.0], [-1.0, -1.0,  1.0]),
            (5, [9.0, 0.5, 9.0], [ 1.0, -1.0,  1.0]),
        ];
        for (index, (id, position, chassis_anchor)) in wheels.into_iter().enumerate() {
            world.spawn_kontraktion_from_offsets(id, vec![[0.0, 0.0, 0.0]], &[8.0], 0, position);
            world.set_block_materials(id, &[[1.5, 0.0, 1.0, 1.0, 0.0, 0.0,
                0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0]]);
            let joint_id = 30 + index as i64;
            world.process_cmd(PhysicsCmd::CreateRevoluteJoint {
                joint_id,
                a: 1,
                b: id,
                anchor_a: chassis_anchor,
                anchor_b: [0.0, 0.0, 0.0],
                axis: [1.0, 0.0, 0.0],
            });
            world.process_cmd(PhysicsCmd::JointSetMotor {
                joint_id,
                target_vel: 16.75,   // gear 5 out of the mechanics dream engine
                max_force: 6_500.0,
            });
        }
        for _ in 0..180 { world.step(1.0 / 60.0); }
        let speed = world.build_snapshot().joints[&30][1].abs();
        assert!(speed > 10.0,
            "loaded wheel crawled at {speed} rad/s of the 16.75 it was commanded — the motor is \
             not allowed to use the torque it was given");
    }

    // the test above only asks the wheel. a player asks the car: with its tyres turning at 8.9 m/s at
    // the rim it has to be doing most of that, not crawl at 0.4 while the wheels slip (omni's claims
    // caught every mechanics dream car doing exactly that)
    #[test]
    fn a_loaded_car_drives_at_the_speed_its_tyres_turn() {
        let mut world = KhysWorld::new();
        for sx in -1..=2i32 { for sz in -1..=3i32 {
            let mut floor = Box::new([0u64; 64]);
            for z in 0..16usize { for x in 0..16usize { let idx = (15 * 16 + z) * 16 + x; floor[idx >> 6] |= 1u64 << (idx & 63); } }
            world.sections.upload([sx, -1, sz], floor, 0);
        } }
        // a mechanics dream car: 3x5 planks with a bearing on each corner side, all at axle height, an
        // engine on top. a chassis a whole block over its axles on a short wheelbase does a wheelie
        // under this torque, which is physics, not a bug
        let mut cells: Vec<[f32; 3]> = Vec::new();
        let mut masses: Vec<f32> = Vec::new();
        for x in -1..=1i32 { for z in -2..=2i32 { cells.push([x as f32, 0.0, z as f32]); masses.push(2.5); } }
        for (x, z) in [(-2, -2), (2, -2), (-2, 2), (2, 2)] { cells.push([x as f32, 0.0, z as f32]); masses.push(3.0); }
        cells.push([0.0, 1.0, 0.0]); masses.push(12.0);
        let cy: f32 = cells.iter().map(|c| c[1]).sum::<f32>() / cells.len() as f32;
        let offsets: Vec<[f32; 3]> = cells.iter().map(|c| [c[0], c[1] - cy, c[2]]).collect();
        world.spawn_kontraktion_from_offsets(1, offsets, &masses, 0, [8.0, 0.5 + cy, 8.0]);
        for (index, (id, x, z)) in [(2, -2.06f32, -2.0f32), (3, 2.06, -2.0), (4, -2.06, 2.0), (5, 2.06, 2.0)].into_iter().enumerate() {
            world.spawn_kontraktion_from_offsets(id, vec![[0.0, 0.0, 0.0]], &[8.0], 0, [8.0 + x, 0.5, 8.0 + z]);
            let facing = if x < 0.0 { -1.0 } else { 1.0 };
            world.set_block_materials(id, &[[1.5, 0.05, 1.0, facing, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0]]);
            let joint_id = 40 + index as i64;
            world.process_cmd(PhysicsCmd::CreateRevoluteJoint { joint_id, a: 1, b: id,
                anchor_a: [x, -cy, z], anchor_b: [0.0, 0.0, 0.0], axis: [facing, 0.0, 0.0] });
            world.process_cmd(PhysicsCmd::JointSetMotor { joint_id, target_vel: 16.75 * facing, max_force: 780.0 });
        }
        for _ in 0..120 { world.step(1.0 / 60.0); }
        let chassis = world.bodies.get(world.kontras[&1].body).unwrap();
        let v = chassis.linvel();
        let speed = (v.x * v.x + v.z * v.z).sqrt();
        let rim = world.build_snapshot().joints[&40][1].abs() * 0.53;
        assert!(speed > rim * 0.8,
            "the tyres turn at {rim} m/s at the rim but the car does {speed} m/s: they slip");
    }

    // a car pushed with nothing driving it rolls a while and stops by itself: rolling resistance.
    // a free wheel joint was a perfect bearing and the car rolled on for good (koper's perpetual motion)
    #[test]
    fn a_pushed_car_rolls_to_a_stop() {
        let mut world = KhysWorld::new();
        for sx in -1..=2i32 { for sz in -1..=6i32 {
            let mut floor = Box::new([0u64; 64]);
            for z in 0..16usize { for x in 0..16usize { let idx = (15 * 16 + z) * 16 + x; floor[idx >> 6] |= 1u64 << (idx & 63); } }
            world.sections.upload([sx, -1, sz], floor, 0);
        } }
        let mut cells: Vec<[f32; 3]> = Vec::new();
        let mut masses: Vec<f32> = Vec::new();
        for x in -1..=1i32 { for z in -2..=2i32 { cells.push([x as f32, 0.0, z as f32]); masses.push(2.5); } }
        for (x, z) in [(-2, -2), (2, -2), (-2, 2), (2, 2)] { cells.push([x as f32, 0.0, z as f32]); masses.push(3.0); }
        let cy: f32 = cells.iter().map(|c| c[1]).sum::<f32>() / cells.len() as f32;
        let offsets: Vec<[f32; 3]> = cells.iter().map(|c| [c[0], c[1] - cy, c[2]]).collect();
        world.spawn_kontraktion_from_offsets(1, offsets, &masses, 0, [8.0, 0.5 + cy, 8.0]);
        for (index, (id, x, z)) in [(2, -2.06f32, -2.0f32), (3, 2.06, -2.0), (4, -2.06, 2.0), (5, 2.06, 2.0)].into_iter().enumerate() {
            world.spawn_kontraktion_from_offsets(id, vec![[0.0, 0.0, 0.0]], &[8.0], 0, [8.0 + x, 0.5, 8.0 + z]);
            let facing = if x < 0.0 { -1.0 } else { 1.0 };
            world.set_block_materials(id, &[[1.5, 0.05, 1.0, facing, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0]]);
            world.process_cmd(PhysicsCmd::CreateRevoluteJoint { joint_id: 40 + index as i64, a: 1, b: id,
                anchor_a: [x, -cy, z], anchor_b: [0.0, 0.0, 0.0], axis: [facing, 0.0, 0.0] });
        }
        for _ in 0..30 { world.step(1.0 / 60.0); }
        for id in 1..=5 { world.set_velocity(id, [0.0, 0.0, 5.0]); }
        for _ in 0..60 { world.step(1.0 / 60.0); }
        let rolling = world.bodies.get(world.kontras[&1].body).unwrap().linvel().z;
        assert!(rolling > 2.0, "a car pushed to 5 m/s should roll on for a while, it is at {rolling} after 1 s");
        for _ in 0..900 { world.step(1.0 / 60.0); }
        let v = world.bodies.get(world.kontras[&1].body).unwrap().linvel();
        assert!((v.x * v.x + v.z * v.z).sqrt() < 0.3, "15 s after the push the car still rolls: {v:?}");
    }

    // rolling resistance lives in the tyre on the ground, not in the hub: a wheel spun in the air
    // keeps spinning
    #[test]
    fn a_wheel_spun_in_the_air_keeps_spinning() {
        let mut world = KhysWorld::new();
        world.gravity = Vec3::ZERO;
        world.spawn_kontraktion_from_offsets(1, vec![[0.0, 0.0, 0.0]], &[20.0], 0, [0.0, 100.0, 0.0]);
        world.spawn_kontraktion_from_offsets(2, vec![[0.0, 0.0, 0.0]], &[8.0], 0, [1.0, 100.0, 0.0]);
        world.set_block_materials(2, &[[1.5, 0.05, 1.0, 1.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0]]);
        world.process_cmd(PhysicsCmd::CreateRevoluteJoint { joint_id: 9, a: 1, b: 2,
            anchor_a: [1.0, 0.0, 0.0], anchor_b: [0.0, 0.0, 0.0], axis: [1.0, 0.0, 0.0] });
        world.step(1.0 / 60.0);
        let h = world.kontras[&2].body;
        world.bodies.get_mut(h).unwrap().set_angvel(Vec3::new(20.0, 0.0, 0.0), true);
        for _ in 0..120 { world.step(1.0 / 60.0); }
        let w = world.build_snapshot().joints[&9][1].abs();
        assert!(w > 15.0, "a wheel spun at 20 rad/s in the air slowed to {w} in 2 s");
    }

    // replays a build omni wrote down when it failed (mechanics dream OmniScene): KOPER_SCENE=<file>
    // cargo test --release -p koperlib-khysics replays_an_omni_scene -- --nocapture
    // without the variable it has nothing to do and passes
    #[test]
    fn replays_an_omni_scene() {
        let Ok(path) = std::env::var("KOPER_SCENE") else { return };
        let text = std::fs::read_to_string(&path).expect("scene file");
        let scene: serde_json::Value = serde_json::from_str(&text).expect("scene json");
        let f = |v: &serde_json::Value| v.as_f64().unwrap_or(0.0) as f32;
        let v3 = |v: &serde_json::Value| [f(&v[0]), f(&v[1]), f(&v[2])];
        let mut world = KhysWorld::new();
        world.gravity = Vec3::new(0.0, f(&scene["gravity"]), 0.0);
        world.air_altitude_offset = f(&scene["altitude"]);
        let bodies = scene["bodies"].as_array().expect("bodies");
        if let Some(cells) = scene["terrain"].as_array() {
            // the terrain the game had around the build, block by block
            let mut sections: HashMap<[i32; 3], Box<[u64; 64]>> = HashMap::new();
            for c in cells {
                let (x, y, z) = (c[0].as_i64().unwrap() as i32, c[1].as_i64().unwrap() as i32, c[2].as_i64().unwrap() as i32);
                let key = [x.div_euclid(16), y.div_euclid(16), z.div_euclid(16)];
                let bits = sections.entry(key).or_insert_with(|| Box::new([0u64; 64]));
                let idx = ((y.rem_euclid(16) * 16 + z.rem_euclid(16)) * 16 + x.rem_euclid(16)) as usize;
                bits[idx >> 6] |= 1u64 << (idx & 63);
            }
            // every section the build could touch, the empty ones too, so nothing counts as unknown
            for sx in -4..=4i32 { for sy in -2..=1i32 { for sz in -4..=4i32 {
                let bits = sections.remove(&[sx, sy, sz]).unwrap_or_else(|| Box::new([0u64; 64]));
                world.sections.upload([sx, sy, sz], bits, 0);
            } } }
            for (key, bits) in sections { world.sections.upload(key, bits, 0); }
        } else {
            // a flat floor under everything, its top face at y = 0
            for sx in -4..=4i32 { for sz in -4..=4i32 {
                let mut floor = Box::new([0u64; 64]);
                for z in 0..16usize { for x in 0..16usize { let idx = (15 * 16 + z) * 16 + x; floor[idx >> 6] |= 1u64 << (idx & 63); } }
                world.sections.upload([sx, -1, sz], floor, 0);
            } }
        }
        for body in bodies {
            let id = body["id"].as_i64().unwrap();
            let offsets: Vec<[f32; 3]> = body["offsets"].as_array().unwrap().iter().map(|o| v3(o)).collect();
            let masses: Vec<f32> = body["masses"].as_array().unwrap().iter().map(|m| f(m)).collect();
            world.spawn_kontraktion_from_offsets(id, offsets, &masses, 0, v3(&body["pos"]));
            let raw: Vec<f32> = body["materials"].as_array().unwrap().iter().map(|m| f(m)).collect();
            let materials: Vec<[f32; 15]> = raw.chunks_exact(15).map(|c| c.try_into().unwrap()).collect();
            world.set_block_materials(id, &materials);
            let raw: Vec<f32> = body["shapes"].as_array().unwrap().iter().map(|m| f(m)).collect();
            let shapes: Vec<[f32; 11]> = raw.chunks_exact(11).map(|c| c.try_into().unwrap()).collect();
            if !shapes.is_empty() { world.set_block_shapes(id, &shapes); }
            if let Some(raw) = body["aero_geometry"].as_array() {
                let raw: Vec<f32> = raw.iter().map(|v| f(v)).collect();
                let pieces = raw.chunks_exact(14).map(|p| aero_geometry::AeroPiece {
                    surface: AeroSurface {
                        off: Vec3::new(p[0], p[1], p[2]), normal: Vec3::new(p[3], p[4], p[5]),
                        area: p[6], cd: p[7], cl: p[8], buoy: p[9], propeller: p[10], chunky: false,
                    },
                    size: Vec3::new(p[11], p[12], p[13]),
                }).collect();
                world.process_cmd(PhysicsCmd::SetAero { id, surfaces: aero_geometry::panels(pieces) });
            }
            if let Some(mode) = body["aero_mode"].as_i64() {
                world.process_cmd(PhysicsCmd::SetAeroMode { id, mode: AeroMode::from_i32(mode as i32) });
            }
        }
        let joints = scene["joints"].as_array().expect("joints");
        for joint in joints {
            let (joint_id, a, b) = (joint["id"].as_i64().unwrap(), joint["a"].as_i64().unwrap(), joint["b"].as_i64().unwrap());
            let (anchor_a, anchor_b, axis) = (v3(&joint["anchor_a"]), v3(&joint["anchor_b"]), v3(&joint["axis"]));
            world.process_cmd(if joint["prismatic"].as_bool().unwrap_or(false) {
                PhysicsCmd::CreatePrismaticJoint { joint_id, a, b, anchor_a, anchor_b, axis }
            } else {
                PhysicsCmd::CreateRevoluteJoint { joint_id, a, b, anchor_a, anchor_b, axis }
            });
            if let Some(l) = joint["limits"].as_array() {
                world.process_cmd(PhysicsCmd::JointSetLimits { joint_id, min: f(&l[0]), max: f(&l[1]) });
            }
            if let Some(hand) = joint["blade_hand"].as_f64().filter(|h| *h != 1.0) {
                world.process_cmd(PhysicsCmd::JointSetBladeHandedness { joint_id, hand: hand as f32 });
            }
            world.process_cmd(PhysicsCmd::JointSetMotor { joint_id, target_vel: f(&joint["motor_vel"]), max_force: f(&joint["motor_force"]) });
            // KOPER_SCENE_MOTOR=vel:force switches the drive on the way mechanics dream does, for a
            // scene taken before the engine ran: forward is against the axle's sideways sign
            if let Ok(motor) = std::env::var("KOPER_SCENE_MOTOR") {
                let mut parts = motor.split(':').map(|p| p.parse::<f32>().unwrap_or(0.0));
                let (vel, force) = (parts.next().unwrap_or(0.0), parts.next().unwrap_or(0.0));
                let sign = -(axis[0] + axis[2]).signum();
                world.process_cmd(PhysicsCmd::JointSetMotor { joint_id, target_vel: vel * sign, max_force: force });
            }
        }
        // the pose and speed it had in the game, only now: joints are made between unrotated bodies
        for body in bodies {
            let id = body["id"].as_i64().unwrap();
            let r = &body["rot"];
            world.set_transform(id, v3(&body["pos"]), [f(&r[0]), f(&r[1]), f(&r[2]), f(&r[3])]);
            world.set_velocity(id, v3(&body["linvel"]));
            if let Some(b) = world.kontras.get(&id).and_then(|k| world.bodies.get_mut(k.body)) {
                b.set_angvel(Vec3::from(v3(&body["angvel"])), true);
            }
        }
        // KOPER_SCENE_BETA=1: static directional stability. every body flies the chassis velocity turned
        // by a sideslip angle, no rotation, and the aerodynamic yaw moment about the assembly's centre of
        // mass is split per body. a stable airframe turns its nose into the slip (moment against the angle)
        if std::env::var("KOPER_SCENE_BETA").is_ok() {
            // KOPER_SCENE_NOFIN: drop every upright lifting panel (a fin) from the biggest body first
            if std::env::var("KOPER_SCENE_NOFIN").is_ok() {
                let biggest = bodies.iter().max_by_key(|b| b["offsets"].as_array().map_or(0, |o| o.len()))
                    .and_then(|b| b["id"].as_i64()).unwrap();
                let k = world.kontras.get_mut(&biggest).unwrap();
                let before = k.aero.len();
                k.aero.retain(|s| !(s.cl > 0.0 && s.normal.y.abs() < 0.5));
                eprintln!("NOFIN removed {} of {} panels", before - k.aero.len(), before);
            }
            let first = bodies.iter().max_by_key(|b| b["offsets"].as_array().map_or(0, |o| o.len()))
                .and_then(|b| b["id"].as_i64()).unwrap();
            let chassis = world.bodies.get(world.kontras[&first].body).unwrap().clone();
            let v0 = Vec3::from(v3(&bodies.iter().find(|b| b["id"].as_i64() == Some(first)).unwrap()["linvel"]));
            let up = chassis.rotation() * Vec3::Y;
            let ids: Vec<i64> = world.kontras.keys().copied().collect();
            for deg in [-10.0f32, -5.0, 0.0, 5.0, 10.0] {
                let turn = Quat::from_axis_angle(up, deg.to_radians());
                for id in &ids {
                    let h = world.kontras[id].body;
                    let b = world.bodies.get_mut(h).unwrap();
                    b.set_linvel(turn * v0, true);
                    b.set_angvel(Vec3::ZERO, true);
                    b.reset_forces(false); b.reset_torques(false);
                }
                world.apply_aero(1.0 / 60.0);
                let total: f32 = ids.iter().map(|id| world.bodies.get(world.kontras[id].body).unwrap().mass()).sum();
                let center = ids.iter().fold(Vec3::ZERO, |sum, id| { let b = world.bodies.get(world.kontras[id].body).unwrap(); sum + b.center_of_mass() * b.mass() }) / total;
                let mut parts = String::new();
                let mut sum = 0.0;
                for id in &ids {
                    let b = world.bodies.get(world.kontras[id].body).unwrap();
                    let m = (b.user_torque() + (b.center_of_mass() - center).cross(b.user_force())).dot(up);
                    sum += m;
                    if m.abs() > 20.0 { parts += &format!(" {id}:{m:.0}"); }
                }
                let nose = chassis.rotation() * Vec3::X;
                let mut roll_parts = String::new();
                let mut roll_sum = 0.0;
                for id in &ids {
                    let b = world.bodies.get(world.kontras[id].body).unwrap();
                    let m = (b.user_torque() + (b.center_of_mass() - center).cross(b.user_force())).dot(nose);
                    roll_sum += m;
                    if m.abs() > 20.0 { roll_parts += &format!(" {id}:{m:.0}"); }
                }
                eprintln!("BETA {deg:+} yaw={sum:.0}{parts} | roll={roll_sum:.0}{roll_parts}");
            }
            return;
        }
        // KOPER_SCENE_ALPHA: static pitch stability. every body flies the chassis speed along the nose,
        // turned up by an angle of attack, no rotation; lift and the pitch moment about the assembly's
        // centre of mass are split per body. a stable airframe pitches nose down as the angle grows
        if std::env::var("KOPER_SCENE_ALPHA").is_ok() {
            let first = bodies.iter().max_by_key(|b| b["offsets"].as_array().map_or(0, |o| o.len()))
                .and_then(|b| b["id"].as_i64()).unwrap();
            let chassis = world.bodies.get(world.kontras[&first].body).unwrap().clone();
            let v0 = Vec3::from(v3(&bodies.iter().find(|b| b["id"].as_i64() == Some(first)).unwrap()["linvel"]));
            let nose_local = if std::env::var("KOPER_SCENE_NOSE").map_or(false, |v| v == "x") { Vec3::X } else { Vec3::Z };
            let nose = chassis.rotation() * nose_local;
            let up = chassis.rotation() * Vec3::Y;
            // positive about this axis lifts the nose
            let pitch_axis = nose.cross(up);
            let speed = std::env::var("KOPER_SCENE_SPEED").ok().and_then(|v| v.parse::<f32>().ok()).unwrap_or(v0.length());
            let ids: Vec<i64> = world.kontras.keys().copied().collect();
            for deg in [-6.0f32, -3.0, 0.0, 3.0, 6.0, 9.0, 12.0, 15.0] {
                let flow = Quat::from_axis_angle(pitch_axis, -deg.to_radians()) * nose * speed;
                for id in &ids {
                    let h = world.kontras[id].body;
                    let b = world.bodies.get_mut(h).unwrap();
                    b.set_linvel(flow, true);
                    b.set_angvel(Vec3::ZERO, true);
                    b.reset_forces(false); b.reset_torques(false);
                }
                world.apply_aero(1.0 / 60.0);
                let total: f32 = ids.iter().map(|id| world.bodies.get(world.kontras[id].body).unwrap().mass()).sum();
                let center = ids.iter().fold(Vec3::ZERO, |sum, id| { let b = world.bodies.get(world.kontras[id].body).unwrap(); sum + b.center_of_mass() * b.mass() }) / total;
                let lift_dir = flow.normalize().cross(pitch_axis).normalize();
                let lift_dir = if lift_dir.dot(up) < 0.0 { -lift_dir } else { lift_dir };
                let mut parts = String::new();
                let (mut sum, mut lift) = (0.0, 0.0);
                for id in &ids {
                    let b = world.bodies.get(world.kontras[id].body).unwrap();
                    let m = (b.user_torque() + (b.center_of_mass() - center).cross(b.user_force())).dot(pitch_axis);
                    let l = b.user_force().dot(lift_dir);
                    sum += m; lift += l;
                    if m.abs() > 20.0 || l.abs() > 50.0 {
                        parts += &format!(" {id}:M{m:.0}/L{l:.0}/D{:.0}@{:.2}", -b.user_force().dot(flow.normalize()), (b.center_of_mass() - center).dot(nose));
                    }
                }
                eprintln!("ALPHA {deg:+} v={speed:.1} lift={lift:.0} weight={:.0} noseUp={sum:.0}{parts}", total * 9.81);
            }
            return;
        }
        if std::env::var("KOPER_SCENE_AERO_ONLY").is_ok() {
            let total_mass: f32 = world.bodies.iter().map(|(_, b)| b.mass()).sum();
            let center = world.bodies.iter().fold(Vec3::ZERO, |sum, (_, b)|
                sum + b.center_of_mass() * b.mass()) / total_mass;
            world.apply_aero(1.0 / 60.0);
            let mut total_force = Vec3::ZERO;
            let mut total_torque = Vec3::ZERO;
            for body in bodies {
                let id = body["id"].as_i64().unwrap();
                let b = world.bodies.get(world.kontras[&id].body).unwrap();
                let force = b.user_force();
                let torque = b.user_torque() + (b.center_of_mass() - center).cross(force);
                total_force += force;
                total_torque += torque;
                eprintln!("SCENE AERO body={id} normal={:?} mass={} force={force:?} assembly_torque={torque:?}",
                    b.rotation() * Vec3::Y, b.mass());
            }
            eprintln!("SCENE AERO total mass={total_mass} center={center:?} force={total_force:?} torque={total_torque:?}");
            return;
        }
        // the body with the most blocks is the chassis; the others are what hangs off it
        let first = bodies.iter().max_by_key(|b| b["offsets"].as_array().map_or(0, |o| o.len()))
            .and_then(|b| b["id"].as_i64()).unwrap();
        let joint_ids: Vec<i64> = joints.iter().map(|j| j["id"].as_i64().unwrap()).collect();
        let resend = std::env::var("KOPER_SCENE_RESEND").is_ok();
        let reupload = std::env::var("KOPER_SCENE_REUPLOAD").is_ok();
        // KOPER_SCENE_MODE=low|correct|extreme: every body in that aero mode; KOPER_SCENE_TIME: time the run
        if let Ok(mode) = std::env::var("KOPER_SCENE_MODE") {
            let mode = match mode.as_str() { "low" => AeroMode::Low, "extreme" => AeroMode::Extreme, _ => AeroMode::Correct };
            for k in world.kontras.values_mut() { k.aero_mode = mode; }
        }
        let timer = std::time::Instant::now();
        // KOPER_SCENE_NO_AERO: the same scene with the air switched off, to split aerodynamics from
        // joints, wheels and ground
        if std::env::var("KOPER_SCENE_NO_AERO").is_ok() { world.atmosphere_scale = 0.0; }
        let mut fastest: HashMap<i64, (f32, i32)> = HashMap::new();
        for i in 0..240 {
            // the game re-sends every motor once per server tick, three physics steps apart
            if resend && i % 3 == 0 {
                for joint in joints {
                    world.process_cmd(PhysicsCmd::JointSetMotor { joint_id: joint["id"].as_i64().unwrap(),
                        target_vel: f(&joint["motor_vel"]), max_force: f(&joint["motor_force"]) });
                }
            }
            // what the game did: the same unchanged floor sections uploaded again, every step
            if reupload {
                for sx in -1..=1i32 { for sz in -1..=1i32 {
                    let mut floor = Box::new([0u64; 64]);
                    for z in 0..16usize { for x in 0..16usize { let idx = (15 * 16 + z) * 16 + x; floor[idx >> 6] |= 1u64 << (idx & 63); } }
                    world.process_cmd(PhysicsCmd::UploadSection { pos: [sx, -1, sz], bits: floor, shapes: HashMap::new() });
                } }
            }
            world.step(1.0 / 60.0);
            // KOPER_SCENE_CONTACTS=n: for the first n steps, the fastest bodies and the contacts pushing hardest
            if i < std::env::var("KOPER_SCENE_CONTACTS").ok().and_then(|v| v.parse().ok()).unwrap_or(0) {
                let mut speeds: Vec<(f32, i64)> = world.kontras.iter().map(|(id, k)| (world.bodies.get(k.body).unwrap().linvel().length(), *id)).collect();
                speeds.sort_by(|a, b| b.0.total_cmp(&a.0));
                println!("CONTACTS step {i} fastest {:?}", &speeds[..speeds.len().min(4)]);
                let owner = |c: ColliderHandle| world.colliders.get(c).and_then(|c| c.parent())
                    .and_then(|b| world.kontras.iter().find(|(_, k)| k.body == b)).map_or(0, |(id, _)| *id);
                let mut hits = Vec::new();
                for pair in world.narrow_phase.contact_pairs() {
                    for m in &pair.manifolds { for pt in &m.points {
                        hits.push((pt.data.impulse, owner(pair.collider1), owner(pair.collider2), pt.dist, m.data.normal));
                    } }
                }
                hits.sort_by(|a, b| b.0.total_cmp(&a.0));
                for (impulse, a, b, dist, n) in hits.iter().take(5) {
                    println!("   {a} - {b} impulse {impulse:.2} dist {dist:.4} normal ({:.2} {:.2} {:.2})", n.x, n.y, n.z);
                }
                hits.sort_by(|a, b| a.3.total_cmp(&b.3));
                for (impulse, a, b, dist, n) in hits.iter().take(4) {
                    println!("   deepest {a} - {b} impulse {impulse:.2} dist {dist:.4} normal ({:.2} {:.2} {:.2})", n.x, n.y, n.z);
                }
            }
            for (id, k) in &world.kontras {
                let speed = world.bodies.get(k.body).unwrap().linvel().length();
                let top = fastest.entry(*id).or_insert((0.0f32, 0));
                if speed > top.0 { *top = (speed, i); }
            }
            if i % 10 == 0 {
                let c = world.bodies.get(world.kontras[&first].body).unwrap().clone();
                let snap = world.build_snapshot();
                let wheels: Vec<String> = joint_ids.iter().filter_map(|j| snap.joints.get(j)).map(|s| format!("{:.1}", s[1])).collect();
                let r = c.rotation();
                // KOPER_SCENE_NOSE=x|z: which local axis is the nose (default z)
                let nose_local = if std::env::var("KOPER_SCENE_NOSE").map_or(false, |v| v == "x") { Vec3::X } else { Vec3::Z };
                let nose = Quat::from_xyzw(r.x, r.y, r.z, r.w) * nose_local;
                if std::env::var("KOPER_SCENE_TRACE").is_ok() {
                    // the aerodynamic pitch moment about the whole assembly's centre of mass, per body
                    // positive = nose down
                    let pitch_axis = (Quat::from_xyzw(r.x, r.y, r.z, r.w) * nose_local).cross(Quat::from_xyzw(r.x, r.y, r.z, r.w) * Vec3::Y);
                    let pitch_axis = -pitch_axis;
                    let ids: Vec<i64> = world.kontras.keys().copied().collect();
                    for id in &ids { let h = world.kontras[id].body; let b = world.bodies.get_mut(h).unwrap(); b.reset_forces(false); b.reset_torques(false); }
                    world.apply_aero(1.0 / 60.0);
                    let total: f32 = ids.iter().map(|id| world.bodies.get(world.kontras[id].body).unwrap().mass()).sum();
                    let center = ids.iter().fold(Vec3::ZERO, |sum, id| { let b = world.bodies.get(world.kontras[id].body).unwrap(); sum + b.center_of_mass() * b.mass() }) / total;
                    let mut parts = String::new();
                    let mut sum = 0.0;
                    for id in &ids {
                        let b = world.bodies.get(world.kontras[id].body).unwrap();
                        let m = (b.user_torque() + (b.center_of_mass() - center).cross(b.user_force())).dot(pitch_axis);
                        sum += m;
                        if m.abs() > 50.0 {
                            let up = Quat::from_xyzw(r.x, r.y, r.z, r.w) * Vec3::Y;
                            let br = b.rotation();
                            let tilt = (Quat::from_xyzw(br.x, br.y, br.z, br.w) * Vec3::Y).dot(Quat::from_xyzw(r.x, r.y, r.z, r.w) * Vec3::Z);
                            let q = Quat::from_xyzw(r.x, r.y, r.z, r.w);
                            let side = (q * nose_local).cross(up);
                            let (fx, fz) = (b.user_force().dot(side), b.user_force().dot(q * nose_local));
                            let arm = b.center_of_mass() - center;
                            parts += &format!(" {id}:{m:.0}(F r/u/n {fx:.0}/{:.0}/{fz:.0} arm r/u/n {:.2}/{:.2}/{:.2} ownT {:.0} tilt {tilt:.2})",
                                b.user_force().dot(up), arm.dot(side), arm.dot(up), arm.dot(q * nose_local), b.user_torque().dot(pitch_axis));
                        }
                    }
                    for id in &ids { let h = world.kontras[id].body; let b = world.bodies.get_mut(h).unwrap(); b.reset_forces(false); b.reset_torques(false); }
                    println!("SCENE pitchMoment={sum:.0} (+ = nose down){parts}");
                    // the same about the body's own up axis: positive turns the nose left (counterclockwise from above)
                    let yaw_axis = Quat::from_xyzw(r.x, r.y, r.z, r.w) * Vec3::Y;
                    for id in &ids { let h = world.kontras[id].body; let b = world.bodies.get_mut(h).unwrap(); b.reset_forces(false); b.reset_torques(false); }
                    world.apply_aero(1.0 / 60.0);
                    let mut yaw = String::new();
                    let mut total_yaw = 0.0;
                    for id in &ids {
                        let b = world.bodies.get(world.kontras[id].body).unwrap();
                        let m = (b.user_torque() + (b.center_of_mass() - center).cross(b.user_force())).dot(yaw_axis);
                        total_yaw += m;
                        if m.abs() > 50.0 { yaw += &format!(" {id}:{m:.0}"); }
                    }
                    for id in &ids { let h = world.kontras[id].body; let b = world.bodies.get_mut(h).unwrap(); b.reset_forces(false); b.reset_torques(false); }
                    println!("SCENE yawMoment={total_yaw:.0} yawRate={:.2}{yaw}", c.angvel().dot(yaw_axis));
                    // and about the nose: positive rolls the right wing down
                    let roll_axis = Quat::from_xyzw(r.x, r.y, r.z, r.w) * nose_local;
                    for id in &ids { let h = world.kontras[id].body; let b = world.bodies.get_mut(h).unwrap(); b.reset_forces(false); b.reset_torques(false); }
                    world.apply_aero(1.0 / 60.0);
                    let mut roll = String::new();
                    let mut total_roll = 0.0;
                    for id in &ids {
                        let b = world.bodies.get(world.kontras[id].body).unwrap();
                        let m = (b.user_torque() + (b.center_of_mass() - center).cross(b.user_force())).dot(roll_axis);
                        total_roll += m;
                        if m.abs() > 50.0 { roll += &format!(" {id}:{m:.0}"); }
                    }
                    for id in &ids { let h = world.kontras[id].body; let b = world.bodies.get_mut(h).unwrap(); b.reset_forces(false); b.reset_torques(false); }
                    println!("SCENE rollMoment={total_roll:.0} rollRate={:.2}{roll}", c.angvel().dot(roll_axis));
                    if let Ok(probe) = std::env::var("KOPER_SCENE_BODY") {
                        let id: i64 = probe.parse().unwrap_or(-1);
                        if let Some(handle) = world.kontras.get(&id).map(|k| k.body) {
                            for id2 in &ids { let h = world.kontras[id2].body; let b = world.bodies.get_mut(h).unwrap(); b.reset_forces(false); b.reset_torques(false); }
                            world.apply_aero(1.0 / 60.0);
                            let b = world.bodies.get(handle).unwrap();
                            let q = Quat::from_xyzw(r.x, r.y, r.z, r.w);
                            let (side, up, fwd) = ((q * nose_local).cross(q * Vec3::Y), q * Vec3::Y, q * nose_local);
                            let f = b.user_force(); let v = b.linvel() - world.wind;
                            println!("SCENE body {id} F side/up/fwd {:.0}/{:.0}/{:.0} v side/up/fwd {:.1}/{:.1}/{:.1} spin {:.1}",
                                f.dot(side), f.dot(up), f.dot(fwd), v.dot(side), v.dot(up), v.dot(fwd), b.angvel().dot(fwd));
                            for id2 in &ids { let h = world.kontras[id2].body; let b = world.bodies.get_mut(h).unwrap(); b.reset_forces(false); b.reset_torques(false); }
                        }
                    }
                }
                println!("SCENE step {i}: y={:.2} v=({:.2},{:.2},{:.2}) noseUp={:.1}deg w=({:.2},{:.2},{:.2}) joints {:?}", c.translation().y,
                    c.linvel().x, c.linvel().y, c.linvel().z, nose.y.clamp(-1.0, 1.0).asin().to_degrees(),
                    c.angvel().x, c.angvel().y, c.angvel().z, wheels);
            }
        }
        let mut fastest: Vec<_> = fastest.into_iter().collect();
        fastest.sort_by(|a, b| b.1.0.total_cmp(&a.1.0));
        for (id, (speed, step)) in fastest.iter().take(4) { println!("SCENE fastest: body {id} {speed:.1} b/s at step {step}"); }
        if std::env::var("KOPER_SCENE_TIME").is_ok() {
            eprintln!("SCENE TIME 240 steps in {:.1} ms ({:.2} ms/step)", timer.elapsed().as_secs_f64()*1000.0, timer.elapsed().as_secs_f64()*1000.0/240.0);
        }
    }

    // a tyre must bite sideways and still roll freely forward — otherwise steered wheels turn
    // and the car keeps going straight
    #[test]
    fn a_wheel_grips_sideways_but_still_rolls_forward() {
        let mut world = KhysWorld::new();
        let mut floor = Box::new([0u64; 64]);
        for z in 0..16usize {
            for x in 0..16usize {
                let idx = (15 * 16 + z) * 16 + x;
                floor[idx >> 6] |= 1u64 << (idx & 63);
            }
        }
        world.sections.upload([0, -1, 0], floor, 0);

        // axle along X, so X is sideways for this wheel and Z is where it rolls
        world.spawn_kontraktion_from_offsets(1, vec![[0.0, 0.0, 0.0]], &[8.0], 0, [8.0, 0.5, 8.0]);
        world.set_block_materials(1, &[[1.5, 0.0, 1.0, 1.0, 0.0, 0.0,
            0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0]]);
        world.process_cmd(PhysicsCmd::SetVelocity { id: 1, v: [6.0, 0.0, 6.0] });
        // short window on purpose: a lone wheel with no chassis holding it upright starts to topple
        // after a while and then curves like a dropped coin, which is honest physics, not grip
        for _ in 0..6 { world.step(1.0 / 60.0); }

        let body = world.bodies.get(world.kontras[&1].body).unwrap();
        let v = body.linvel();
        assert!(v.x.abs() < 1.2,
            "wheel kept sliding along its own axle at {} blocks/s — no sideways grip", v.x);
        assert!(v.z.abs() > 3.5,
            "wheel lost its rolling speed too ({}), grip must not brake the car", v.z);
    }

    // the same wheel on world ice: no bite, it keeps drifting along its axle like a car on a frozen lake
    #[test]
    fn a_wheel_on_ice_slides_sideways() {
        let mut world = KhysWorld::new();
        let mut floor = Box::new([0u64; 64]);
        for z in 0..16usize { for x in 0..16usize {
            let idx = (15 * 16 + z) * 16 + x;
            floor[idx >> 6] |= 1u64 << (idx & 63);
        }}
        world.sections.upload([0, -1, 0], floor, 0);
        for x in 0..16 { for z in 0..16 { world.sections.set_material(x, -1, z, Some([0.03, 0.0])); } }
        world.spawn_kontraktion_from_offsets(1, vec![[0.0, 0.0, 0.0]], &[8.0], 0, [8.0, 0.5, 8.0]);
        world.set_block_materials(1, &[[1.5, 0.0, 1.0, 1.0, 0.0, 0.0,
            0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0]]);
        world.process_cmd(PhysicsCmd::SetVelocity { id: 1, v: [6.0, 0.0, 6.0] });
        for _ in 0..6 { world.step(1.0 / 60.0); }
        let v = world.bodies.get(world.kontras[&1].body).unwrap().linvel();
        assert!(v.x.abs() > 3.0, "a wheel on ice lost its sideways slide down to {} blocks/s", v.x);
    }

    // the lift: a body on a vertical rail to the world, told to go up by a position motor
    #[test]
    fn a_world_prismatic_motor_lifts_its_body() {
        let mut world = KhysWorld::new();
        world.spawn_kontraktion_from_offsets(1, vec![[0.0, 0.0, 0.0]], &[10.0], 0, [8.0, 100.0, 8.0]);
        world.process_cmd(PhysicsCmd::CreatePrismaticJoint {
            joint_id: 40, a: 1, b: 0,
            anchor_a: [0.0, 0.0, 0.0],
            anchor_b: [8.0, 100.0, 8.0],
            axis: [0.0, 1.0, 0.0],
        });
        // world end is body2, so the sign is mirrored: -2 on the joint puts the body 2 blocks UP
        world.process_cmd(PhysicsCmd::JointSetLimits { joint_id: 40, min: -5.0, max: 0.0 });
        world.process_cmd(PhysicsCmd::JointSetMotorPosition {
            joint_id: 40, target_pos: -2.0, stiffness: 900.0, damping: 120.0, max_force: 400_000.0,
            force_based: false,
        });
        for _ in 0..120 { world.step(1.0 / 60.0); }
        let y = world.bodies.get(world.kontras[&1].body).unwrap().translation().y;
        assert!((y - 102.0).abs() < 0.3,
            "platform was told to rise 2 blocks and sits at {y} instead of 102");
    }

    // koper's build: a stack of blocks where every block is its own body on a bearing. the pieces that
    // are NOT directly jointed still overlap, and without a filter the contact solver throws the whole
    // thing across the map
    #[test]
    fn a_chain_of_jointed_parts_does_not_blow_itself_apart() {
        let mut world = KhysWorld::new();
        world.gravity = Vec3::ZERO;
        // a bearing and its head share a cell — that is what "flush mount" means, and every mounted
        // part in the game overlaps its bearing exactly like this
        for i in 0..4i64 {
            world.spawn_kontraktion_from_offsets(
                i + 1, vec![[0.0, 0.0, 0.0]], &[4.0], 0, [0.0, 100.0, 0.0]);
        }
        for i in 0..3i64 {
            world.process_cmd(PhysicsCmd::CreateRevoluteJoint {
                joint_id: 50 + i,
                a: i + 1,
                b: i + 2,
                anchor_a: [0.0, 0.0, 0.0],
                anchor_b: [0.0, 0.0, 0.0],
                axis: [0.0, 1.0, 0.0],
            });
        }
        for _ in 0..120 { world.step(1.0 / 60.0); }

        // the two ends are NOT jointed to each other, only through the middle — exactly the pair that
        // used to grind against itself. the filter must leave them without a single contact
        let first = world.kontras[&1].colliders[0];
        let last = world.kontras[&4].colliders[0];
        let touching = world.narrow_phase.contact_pairs_with(first)
            .any(|pair| (pair.collider1 == last || pair.collider2 == last)
                && pair.has_any_active_contact());
        assert!(!touching,
            "two parts of one creation are shoving each other — self-collision filter is not applied");

        for i in 0..4i64 {
            let body = world.bodies.get(world.kontras[&(i + 1)].body).unwrap();
            let t = body.translation();
            let drift = Vec3::new(t.x, t.y - 100.0, t.z).length();
            assert!(drift < 0.5,
                "part {i} of the assembly was flung {drift:.2} blocks away — the build is fighting itself");
        }
    }

    // koper's tower: bearings stacked on bearings, each part hanging off the one below. the doctor
    // measures how far a joint's two anchors have drifted apart — anything you can see is too much
    #[test]
    fn a_tower_of_bearings_keeps_its_anchors_together() {
        let mut world = KhysWorld::new();
        let parts = 6i64;
        // sideways, not stacked: gravity then hangs the whole arm off the first joint, which is what
        // a wheel on a bearing on a bearing actually does to the anchors
        world.spawn_kontraktion_from_offsets(1, vec![[0.0, 0.0, 0.0]], &[400.0], 0, [0.0, 100.0, 0.0]);
        if let Some(b) = world.bodies.get_mut(world.kontras[&1].body) {
            b.set_body_type(RigidBodyType::Fixed, true);   // the wall the arm hangs from
        }
        for i in 1..parts {
            world.spawn_kontraktion_from_offsets(
                i + 1, vec![[0.0, 0.0, 0.0]], &[8.0], 0, [i as f32, 100.0, 0.0]);
        }
        for i in 0..parts - 1 {
            world.process_cmd(PhysicsCmd::CreateRevoluteJoint {
                joint_id: 70 + i,
                a: i + 1,
                b: i + 2,
                anchor_a: [0.5, 0.0, 0.0],
                anchor_b: [-0.5, 0.0, 0.0],
                axis: [0.0, 0.0, 1.0],
            });
        }
        for _ in 0..240 { world.step(1.0 / 60.0); }

        for i in 0..parts - 1 {
            let a = world.bodies.get(world.kontras[&(i + 1)].body).unwrap();
            let b = world.bodies.get(world.kontras[&(i + 2)].body).unwrap();
            let (ta, tb) = (a.translation(), b.translation());
            let qa = a.rotation();
            let qb = b.rotation();
            let anchor_a = Vec3::new(ta.x, ta.y, ta.z)
                + Quat::from_xyzw(qa.x, qa.y, qa.z, qa.w) * Vec3::new(0.5, 0.0, 0.0);
            let anchor_b = Vec3::new(tb.x, tb.y, tb.z)
                + Quat::from_xyzw(qb.x, qb.y, qb.z, qb.w) * Vec3::new(-0.5, 0.0, 0.0);
            let slip = (anchor_a - anchor_b).length();
            assert!(slip < 0.005,
                "joint {i} of the arm slipped {slip:.3} blocks — the chain is visibly stretching");
        }
    }

    // ── koper's report: several FREE bearing rigs in one world ───────────────
    // one rig = base kontra (block + bearing one cell above it) + a head kontra flush-mounted on the
    // bearing. Nothing is pinned to the world. A single rig behaves; spawn a few and they take off.
    fn ground(world: &mut KhysWorld, wy: i32) {
        let sy = sections::sec_coord(wy);
        let ly = sections::sec_local(wy);
        for sx in -6..=6 { for sz in -2..=2 {
            let mut bits = Box::new([0u64; 64]);
            for lz in 0..16 { for lx in 0..16 {
                let idx = ((ly * 16 + lz) * 16 + lx) as usize;
                bits[idx >> 6] |= 1u64 << (idx & 63);
            }}
            world.sections.upload([sx, sy, sz], bits, 0);
        }}
    }

    // a one-block body pushed along the floor at 6 b/s; how far it got after 3 s
    fn slide_distance(world: &mut KhysWorld) -> f32 {
        world.spawn_kontraktion_from_offsets(1, vec![[0.0, 0.0, 0.0]], &[1.0], 0, [0.0, 100.5, 0.0]);
        for _ in 0..30 { world.step(1.0 / 60.0); }
        world.process_cmd(PhysicsCmd::SetVelocity { id: 1, v: [6.0, 0.0, 0.0] });
        for _ in 0..180 { world.step(1.0 / 60.0); }
        world.bodies.get(world.kontras[&1].body).unwrap().translation().x
    }

    fn ice_floor(world: &mut KhysWorld, wy: i32) {
        for x in -16..48 { for z in -8..8 { world.sections.set_material(x, wy, z, Some([0.02, 0.0])); } }
    }

    #[test]
    fn a_body_slides_far_on_world_ice_and_stops_on_ground() {
        let mut plain = KhysWorld::new();
        ground(&mut plain, 99);
        let on_ground = slide_distance(&mut plain);
        let mut icy = KhysWorld::new();
        ground(&mut icy, 99);
        ice_floor(&mut icy, 99);
        let on_ice = slide_distance(&mut icy);
        assert!(on_ground < 2.0, "a block pushed at 6 b/s on plain ground slid {on_ground} blocks");
        assert!(on_ice > 8.0 && on_ice > on_ground * 5.0,
            "on ice it slid {on_ice} blocks, on ground {on_ground}: world ice does not reach the solver");
    }

    #[test]
    fn an_ice_block_body_slides_on_plain_ground() {
        let mut world = KhysWorld::new();
        ground(&mut world, 99);
        world.spawn_kontraktion_from_offsets(1, vec![[0.0, 0.0, 0.0]], &[1.0], 0, [0.0, 100.5, 0.0]);
        let handle = world.kontras[&1].colliders[0];
        world.colliders.get_mut(handle).unwrap().set_friction(0.02);
        for _ in 0..30 { world.step(1.0 / 60.0); }
        world.process_cmd(PhysicsCmd::SetVelocity { id: 1, v: [6.0, 0.0, 0.0] });
        for _ in 0..180 { world.step(1.0 / 60.0); }
        let x = world.bodies.get(world.kontras[&1].body).unwrap().translation().x;
        assert!(x > 8.0, "a body of ice slid only {x} blocks on stone: rapier's average still grips it");
    }

    #[test]
    fn a_body_bounces_off_world_slime_and_lands_dead_on_ground() {
        let peak_after_bounce = |slime: bool| {
            let mut world = KhysWorld::new();
            ground(&mut world, 99);
            if slime { for x in -4..4 { for z in -4..4 { world.sections.set_material(x, 99, z, Some([0.6, 0.9])); } } }
            world.spawn_kontraktion_from_offsets(1, vec![[0.0, 0.0, 0.0]], &[1.0], 0, [0.0, 106.5, 0.0]);
            let mut landed = false;
            let mut peak = f32::MIN;
            for _ in 0..180 {
                world.step(1.0 / 60.0);
                let b = world.bodies.get(world.kontras[&1].body).unwrap();
                if b.translation().y < 101.0 { landed = true; }
                if landed { peak = peak.max(b.translation().y); }
            }
            peak
        };
        let ground_peak = peak_after_bounce(false);
        let slime_peak = peak_after_bounce(true);
        assert!(ground_peak < 101.0, "a block dropped on ground bounced to {ground_peak}");
        assert!(slime_peak > 102.5, "a block dropped on slime only came back up to {slime_peak}");
    }

    // base body origin sits between its two blocks; the head shares the bearing's cell (flush mount)
    fn bearing_rig(world: &mut KhysWorld, n: i64, x: f32) {
        let base = n * 2 + 1;
        let head = n * 2 + 2;
        world.spawn_kontraktion_from_offsets(
            base, vec![[0.0, -0.5, 0.0], [0.0, 0.5, 0.0]], &[4.0, 4.0], 0, [x, 101.0, 0.0]);
        world.spawn_kontraktion_from_offsets(
            head, vec![[0.0, 0.0, 0.0]], &[4.0], 0, [x, 101.5, 0.0]);
        world.process_cmd(PhysicsCmd::CreateRevoluteJoint {
            joint_id: 900 + n,
            a: base, b: head,
            anchor_a: [0.0, 0.5, 0.0],
            anchor_b: [0.0, 0.0, 0.0],
            axis: [0.0, 1.0, 0.0],
        });
    }

    // koper's recipe: a build is a block, a bearing on it, and a block on the bearing. Stand four
    // of them close enough to touch and they fire themselves across the map; three are fine. Four is
    // not an arbitrary number — it is SIMD_WIDTH. Rapier batches joint constraints four at a time and
    // only takes that path once a full batch exists in ONE island, so three joints stay on the scalar
    // path and behave. Builds that merely stand near each other are separate islands and never form a
    // batch; one build touching four others (koper's 3x3 with a middle) merges them into a single
    // island and the batch appears. Anchors are the ones his khys log shows.
    fn block_bearing_block(world: &mut KhysWorld, n: i64, x: f32, z: f32) {
        let (base, head) = (n * 2 + 1, n * 2 + 2);
        world.spawn_kontraktion_from_offsets(
            base, vec![[0.0, 0.0, 0.0], [0.0, 1.0, 0.0]], &[4.0, 4.0], 0, [x, 100.5, z]);
        world.spawn_kontraktion_from_offsets(
            head, vec![[0.0, 0.0, 0.0]], &[4.0], 0, [x, 102.5625, z]);
        world.process_cmd(PhysicsCmd::CreateRevoluteJoint {
            joint_id: 600 + n, a: base, b: head,
            anchor_a: [0.0, 1.5625, 0.0], anchor_b: [0.0, -0.5, 0.0], axis: [0.0, 1.0, 0.0],
        });
    }

    fn worst_speed(world: &mut KhysWorld, steps: usize) -> f32 {
        let mut peak = 0.0f32;
        for _ in 0..steps {
            world.step(1.0 / 60.0);
            for k in world.kontras.values() {
                let b = world.bodies.get(k.body).unwrap();
                let v = b.linvel();
                peak = peak.max(Vec3::new(v.x, v.y, v.z).length());
            }
        }
        peak
    }

    #[test]
    fn touching_bearing_builds_do_not_launch_themselves() {
        // a row of builds one block apart, so every one touches its neighbour and they share an island
        for count in 1..=6i64 {
            let mut world = KhysWorld::new();
            ground(&mut world, 99);
            for n in 0..count { block_bearing_block(&mut world, n, n as f32, 0.0); }
            let peak = worst_speed(&mut world, 300);
            assert!(peak < 1.0,
                "{count} touching builds launched themselves at {peak:.2} blocks/s");
        }

        // koper's 3x3: one on each corner and one in the middle. The middle is what merges the four
        // corners into a single island, which is why four corners alone are calm and five are not.
        let mut world = KhysWorld::new();
        ground(&mut world, 99);
        for (n, (x, z)) in [(-1.0f32, -1.0f32), (1.0, -1.0), (-1.0, 1.0), (1.0, 1.0), (0.0, 0.0)]
            .iter().enumerate() {
            block_bearing_block(&mut world, n as i64, *x, *z);
        }
        let peak = worst_speed(&mut world, 300);
        assert!(peak < 1.0, "the 3x3 corners-and-middle patch launched at {peak:.2} blocks/s");
    }

    #[test]
    fn several_free_bearing_rigs_stay_put() {
        for count in 1..=8i64 {
            let mut world = KhysWorld::new();
            ground(&mut world, 99);
            for n in 0..count { bearing_rig(&mut world, n, n as f32 * 4.0); }
            for _ in 0..600 { world.step(1.0 / 60.0); }

            let mut worst_drift = 0.0f32;
            let mut worst_slip = 0.0f32;
            let mut worst_speed = 0.0f32;
            for n in 0..count {
                let (base, head) = (n * 2 + 1, n * 2 + 2);
                let spawn = Vec3::new(n as f32 * 4.0, 101.0, 0.0);
                let a = world.bodies.get(world.kontras[&base].body).unwrap();
                let b = world.bodies.get(world.kontras[&head].body).unwrap();
                let (ta, tb) = (a.translation(), b.translation());
                let pa = Vec3::new(ta.x, ta.y, ta.z);
                let pb = Vec3::new(tb.x, tb.y, tb.z);
                let qa = a.rotation();
                let anchor_a = pa + Quat::from_xyzw(qa.x, qa.y, qa.z, qa.w) * Vec3::new(0.0, 0.5, 0.0);
                worst_drift = worst_drift.max((pa - spawn).length());
                worst_slip = worst_slip.max((anchor_a - pb).length());
                let va = a.linvel();
                worst_speed = worst_speed.max(Vec3::new(va.x, va.y, va.z).length());
            }
            assert!(worst_drift < 0.5,
                "{count} free bearing rigs in one world: one was flung {worst_drift:.2} blocks");
            assert!(worst_slip < 0.01,
                "{count} free bearing rigs in one world: a bearing stretched {worst_slip:.3} blocks");
        }
    }


    // the lift path: spawnAssembly parks every body (RigidBodyType::Fixed) BEFORE the joints are
    // created, so the revolute is born between two fixed ends. Release unparks them again.
    fn bearing_rig_parked(world: &mut KhysWorld, n: i64, x: f32) {
        let base = n * 2 + 1;
        let head = n * 2 + 2;
        world.spawn_kontraktion_from_offsets(
            base, vec![[0.0, -0.5, 0.0], [0.0, 0.5, 0.0]], &[4.0, 4.0], 0, [x, 101.0, 0.0]);
        world.process_cmd(PhysicsCmd::SetParked { id: base, parked: true });
        world.spawn_kontraktion_from_offsets(
            head, vec![[0.0, 0.0, 0.0]], &[4.0], 0, [x, 101.5, 0.0]);
        world.process_cmd(PhysicsCmd::SetParked { id: head, parked: true });
        world.process_cmd(PhysicsCmd::CreateRevoluteJoint {
            joint_id: 900 + n,
            a: base, b: head,
            anchor_a: [0.0, 0.5, 0.0],
            anchor_b: [0.0, 0.0, 0.0],
            axis: [0.0, 1.0, 0.0],
        });
    }

    fn rig_report(world: &KhysWorld, count: i64) -> (f32, f32, f32) {
        let (mut drift, mut slip, mut speed) = (0.0f32, 0.0f32, 0.0f32);
        for n in 0..count {
            let (base, head) = (n * 2 + 1, n * 2 + 2);
            let spawn = Vec3::new(n as f32 * 4.0, 101.0, 0.0);
            let a = world.bodies.get(world.kontras[&base].body).unwrap();
            let b = world.bodies.get(world.kontras[&head].body).unwrap();
            let (ta, tb) = (a.translation(), b.translation());
            let pa = Vec3::new(ta.x, ta.y, ta.z);
            let pb = Vec3::new(tb.x, tb.y, tb.z);
            let qa = a.rotation();
            let anchor_a = pa + Quat::from_xyzw(qa.x, qa.y, qa.z, qa.w) * Vec3::new(0.0, 0.5, 0.0);
            drift = drift.max((pa - spawn).length());
            slip = slip.max((anchor_a - pb).length());
            let va = a.linvel();
            speed = speed.max(Vec3::new(va.x, va.y, va.z).length());
        }
        (drift, slip, speed)
    }

    #[test]
    fn lift_released_bearing_rigs_do_not_blow_up() {
        for count in 1..=8i64 {
            let mut world = KhysWorld::new();
            ground(&mut world, 99);
            for n in 0..count { bearing_rig_parked(&mut world, n, n as f32 * 4.0); }
            for _ in 0..60 { world.step(1.0 / 60.0); }        // sitting on the lift, parked
            for n in 0..count {                                // release
                world.process_cmd(PhysicsCmd::SetParked { id: n * 2 + 1, parked: false });
                world.process_cmd(PhysicsCmd::SetParked { id: n * 2 + 2, parked: false });
            }
            for _ in 0..600 { world.step(1.0 / 60.0); }

            let (drift, slip, speed) = rig_report(&world, count);
            assert!(drift < 0.5,
                "{count} lift-released rigs: one was flung {drift:.2} blocks off its drop point");
            assert!(slip < 0.01,
                "{count} lift-released rigs: a bearing stretched {slip:.3} blocks");
            assert!(speed < 1.0,
                "{count} lift-released rigs: one is still moving at {speed:.2} blocks/s");
            // the lift creates every joint while BOTH ends are still RigidBodyType::Fixed, which is
            // the path that skips island merging entirely. If the re-join on unpark ever regresses,
            // the joint silently spans two islands and stops being solved — catch that here.
            let problems = world.islands.island_state_problems(&world.bodies);
            assert!(problems.is_empty(),
                "{count} lift-released rigs left rapier's island bookkeeping inconsistent: {problems:?}");
        }
    }


    // koper's "bearing snake": bearings stacked straight onto bearings, flush, so every pair shares a
    // cell. The existing chain test runs this in ZERO gravity, which hides the case koper actually
    // plays: a real chain resting on the ground under real gravity. It also gets worse the longer the
    // chain is, and blocks between the bearings only slow it down.
    #[test]
    // suspension has to behave like a spring: sag under the weight it carries, squash further on
    // a landing, and come back. SuspensionManager drives exactly this — limits plus a FORCE based
    // position motor at rest 0, with the profile's stiffness and damping.
    #[test]
    fn a_sprung_prismatic_sags_compresses_on_landing_and_returns() {
        // rate sized from the load, the way SuspensionManager does it now: mass * g / (travel * 0.4)
        for (name, mass, travel) in [
            ("sport", 40.0f32, 4.0f32 / 16.0),
            ("offroad", 40.0, 12.0 / 16.0),
        ] {
            let stiffness = mass * 28.0 / (travel * 0.4);
            let damping = stiffness * 0.1;
            let mut world = KhysWorld::new();
            ground(&mut world, 99);
            // hub bolted in place, wheel hanging under it on the spring
            world.spawn_kontraktion_from_offsets(1, vec![[0.0, 0.0, 0.0]], &[4.0], 0, [0.0, 106.0, 0.0]);
            world.spawn_kontraktion_from_offsets(2, vec![[0.0, 0.0, 0.0]], &[mass], 0, [0.0, 106.0, 0.0]);
            world.process_cmd(PhysicsCmd::CreatePrismaticJoint {
                joint_id: 50, a: 1, b: 2,
                anchor_a: [0.0, 0.0, 0.0], anchor_b: [0.0, 0.0, 0.0], axis: [0.0, 1.0, 0.0],
            });
            world.process_cmd(PhysicsCmd::JointSetLimits { joint_id: 50, min: -travel, max: 0.0 });
            world.process_cmd(PhysicsCmd::JointSetMotorPosition {
                joint_id: 50, target_pos: 0.0, stiffness, damping,
                max_force: 650_000.0, force_based: true,
            });
            // pin the hub so only the spring can move
            world.process_cmd(PhysicsCmd::SetParked { id: 1, parked: true });

            for _ in 0..240 { world.step(1.0 / 60.0); }
            let resting = joint_travel(&world, 50);
            assert!(resting < -0.005,
                "{name}: the spring never sagged under the load it carries ({resting:.4})");
            assert!(resting > -travel + 0.005,
                "{name}: the spring bottomed out just standing there ({resting:.4})");

            // drop the wheel hard and watch it squash further
            let body = world.kontras[&2].body;
            world.bodies.get_mut(body).unwrap().set_linvel(Vector::new(0.0, -14.0, 0.0), true);
            let mut deepest = resting;
            for _ in 0..30 {
                world.step(1.0 / 60.0);
                deepest = deepest.min(joint_travel(&world, 50));
            }
            assert!(deepest < resting - 0.01,
                "{name}: a landing did not compress it any further (rest {resting:.4}, deepest {deepest:.4})");

            for _ in 0..240 { world.step(1.0 / 60.0); }
            let back = joint_travel(&world, 50);
            assert!((back - resting).abs() < 0.05,
                "{name}: never came back to its ride height (rest {resting:.4}, now {back:.4})");
        }
    }

    fn joint_travel(world: &KhysWorld, joint_id: i64) -> f32 {
        let rec = world.joints.get(&joint_id).expect("joint gone");
        let j = world.impulse_joints.get(rec.handle).expect("joint handle gone");
        let a = world.bodies.get(j.body1()).unwrap().translation();
        let b = world.bodies.get(j.body2()).unwrap().translation();
        b.y - a.y
    }

    // koper's car: chassis, four wheels on bearings with drive motors, each wheel hung off a
    // sprung prismatic the way SuspensionManager does it. drive it and watch for the two things
    // he reported — anchors creeping apart, and the body teleporting instead of moving.
    #[test]
    fn a_driven_car_holds_together_and_moves_smoothly() {
        let mut world = KhysWorld::new();
        ground(&mut world, 99);

        let chassis = 1i64;
        world.spawn_kontraktion_from_offsets(
            chassis,
            vec![[-1.0, 0.0, -1.0], [1.0, 0.0, -1.0], [-1.0, 0.0, 1.0], [1.0, 0.0, 1.0]],
            &[4.0; 4], 0, [0.0, 102.0, 0.0]);

        let corners = [[-1.0f32, -1.0, -1.0], [1.0, -1.0, -1.0], [-1.0, -1.0, 1.0], [1.0, -1.0, 1.0]];
        for (i, c) in corners.iter().enumerate() {
            let hub = 10 + i as i64;
            let wheel = 20 + i as i64;
            world.spawn_kontraktion_from_offsets(
                hub, vec![[0.0, 0.0, 0.0]], &[1.0], 0, [c[0], 102.0 + c[1], c[2]]);
            world.spawn_kontraktion_from_offsets(
                wheel, vec![[0.0, 0.0, 0.0]], &[2.0], 0, [c[0], 102.0 + c[1], c[2]]);

            // suspension: hub slides on the chassis along Y, sprung to rest at 0
            let susp = 100 + i as i64;
            world.process_cmd(PhysicsCmd::CreatePrismaticJoint {
                joint_id: susp, a: chassis, b: hub,
                anchor_a: *c, anchor_b: [0.0, 0.0, 0.0], axis: [0.0, 1.0, 0.0],
            });
            world.process_cmd(PhysicsCmd::JointSetLimits { joint_id: susp, min: -0.75, max: 0.0 });
            world.process_cmd(PhysicsCmd::JointSetMotorPosition {
                joint_id: susp, target_pos: 0.0, stiffness: 1400.0, damping: 140.0,
                max_force: 650_000.0, force_based: true,
            });

            // wheel on a bearing, driven
            let bearing = 200 + i as i64;
            world.process_cmd(PhysicsCmd::CreateRevoluteJoint {
                joint_id: bearing, a: hub, b: wheel,
                anchor_a: [0.0, 0.0, 0.0], anchor_b: [0.0, 0.0, 0.0], axis: [1.0, 0.0, 0.0],
            });
            world.process_cmd(PhysicsCmd::JointSetMotor {
                joint_id: bearing, target_vel: 10.0, max_force: 2000.0,
            });
        }

        // settle, then drive
        for _ in 0..120 { world.step(1.0 / 60.0); }

        let mut prev = {
            let b = world.bodies.get(world.kontras[&chassis].body).unwrap();
            let t = b.translation();
            Vec3::new(t.x, t.y, t.z)
        };
        let mut worst_jump = 0.0f32;
        let mut worst_anchor = 0.0f32;

        for _ in 0..600 {
            world.step(1.0 / 60.0);

            let ct = {
                let b = world.bodies.get(world.kontras[&chassis].body).unwrap();
                let t = b.translation();
                Vec3::new(t.x, t.y, t.z)
            };
            // at 1/60s nothing sane moves a whole block per step
            worst_jump = worst_jump.max((ct - prev).length());
            prev = ct;

            for i in 0..4 {
                let hub = world.bodies.get(world.kontras[&(10 + i as i64)].body).unwrap();
                let wheel = world.bodies.get(world.kontras[&(20 + i as i64)].body).unwrap();
                let (h, w) = (hub.translation(), wheel.translation());
                // the bearing pins these two together, they share an anchor
                worst_anchor = worst_anchor.max(
                    Vec3::new(h.x - w.x, h.y - w.y, h.z - w.z).length());
            }
        }

        assert!(worst_anchor < 0.35,
            "a wheel drifted {worst_anchor:.2} blocks off its bearing while driving");
        assert!(worst_jump < 0.9,
            "the chassis teleported {worst_jump:.2} blocks in one 1/60s step — that is the stutter");
    }

    fn a_bearing_snake_under_real_gravity_does_not_crawl_away() {
        for links in [4usize, 6, 8, 12] {
            let mut world = KhysWorld::new();
            ground(&mut world, 99);
            // every link is its own body sharing the same cell as its neighbour — that is what
            // "bearing flush on a bearing" means
            for i in 0..links as i64 {
                world.spawn_kontraktion_from_offsets(
                    i + 1, vec![[0.0, 0.0, 0.0]], &[4.0], 0, [0.0, 100.5, 0.0]);
            }
            for i in 0..links as i64 - 1 {
                world.process_cmd(PhysicsCmd::CreateRevoluteJoint {
                    joint_id: 700 + i, a: i + 1, b: i + 2,
                    anchor_a: [0.0, 0.0, 0.0], anchor_b: [0.0, 0.0, 0.0],
                    axis: [0.0, 1.0, 0.0],
                });
            }
            for _ in 0..600 { world.step(1.0 / 60.0); }

            let mut worst = 0.0f32;
            let mut worst_speed = 0.0f32;
            for i in 0..links as i64 {
                let body = world.bodies.get(world.kontras[&(i + 1)].body).unwrap();
                let t = body.translation();
                worst = worst.max(Vec3::new(t.x, t.y - 100.5, t.z).length());
                let v = body.linvel();
                worst_speed = worst_speed.max(Vec3::new(v.x, v.y, v.z).length());
            }
            assert!(worst < 0.5,
                "{links}-link bearing snake: a link crawled {worst:.2} blocks off the stack");
            assert!(worst_speed < 0.5,
                "{links}-link bearing snake: still moving at {worst_speed:.2} blocks/s after 10s");
        }
    }


    // koper's actual trigger, finally pinned down: the rigs are NOT free — each one hangs off a world
    // joint (that is why they levitate instead of falling). Placing a lift block runs the orphan-rail /
    // static-bearing sweeps, which destroy every orphan world joint in one tick. `destroy_joint` removes
    // the world joint's anchor RigidBody, and that goes straight through rapier's island bookkeeping —
    // N times in the same tick. One rig is fine; three and it lets go.
    fn levitating_rig(world: &mut KhysWorld, n: i64, x: f32) {
        let base = n * 2 + 1;
        let head = n * 2 + 2;
        world.spawn_kontraktion_from_offsets(
            base, vec![[0.0, -0.5, 0.0], [0.0, 0.5, 0.0]], &[4.0, 4.0], 0, [x, 101.0, 0.0]);
        world.spawn_kontraktion_from_offsets(
            head, vec![[0.0, 0.0, 0.0]], &[4.0], 0, [x, 101.5, 0.0]);
        // the bearing itself, pinned to the world — this is what holds the thing in mid air
        world.process_cmd(PhysicsCmd::CreateRevoluteJoint {
            joint_id: 800 + n, a: base, b: 0,
            anchor_a: [0.0, 0.5, 0.0],
            anchor_b: [x, 101.5, 0.0],
            axis: [0.0, 1.0, 0.0],
        });
        // the head mounted flush on that bearing
        world.process_cmd(PhysicsCmd::CreateRevoluteJoint {
            joint_id: 850 + n, a: base, b: head,
            anchor_a: [0.0, 0.5, 0.0], anchor_b: [0.0, 0.0, 0.0],
            axis: [0.0, 1.0, 0.0],
        });
    }

    // a bearing's turning half: centre in the floor cell under its bearing, held there by its world
    // joint. anti_clip used to lift it every 5 steps and the joint yanked it back
    #[test]
    fn a_turning_half_in_the_floor_cell_is_left_alone() {
        let mut world = KhysWorld::new();
        ground(&mut world, 99);
        world.spawn_kontraktion_from_offsets(1, vec![[0.0, 0.0, 0.0]], &[0.05], 0, [0.5, 99.44, 0.5]);
        world.process_cmd(PhysicsCmd::CreateRevoluteJoint {
            joint_id: 801, a: 1, b: 0,
            anchor_a: [0.0, 0.5, 0.0], anchor_b: [0.5, 99.94, 0.5], axis: [0.0, 1.0, 0.0],
        });
        for i in 0..120 {
            world.step(1.0 / 60.0);
            let y = world.bodies.get(world.kontras[&1].body).unwrap().translation().y;
            assert!((y - 99.44).abs() < 0.05, "turning half moved off its bearing to y={y} at step {i}");
        }
    }

    // KNOWN FAILING — reproduces the state koper's koperlib_khys.log is full of: 235 identical
    // copies of "anticlip k2 depth=0.51 y=-57.18", one body pinned half a block inside solid terrain
    // forever. A world joint whose anchor sits where the body cannot go does exactly that:
    // project_joint_hierarchy teleports the body back onto the anchor EVERY step with set_translation
    // and never touches velocity, so damping cannot bleed it off and the contact solver can never win.
    // anti_clip lifts it 0.11 every 5 steps and the projection drags it straight back down.
    // In game the bearing's own cell is meant to be removed from the section terrain
    // (StaticBearingManager calls suppressTerrainCollision on mount) — this is what it looks like when
    // that suppression is missing or has not been re-applied yet after a reload.
    #[test]
    #[ignore = "known bug: a world joint anchored inside terrain never settles — see the comment above"]
    fn a_world_jointed_body_inside_terrain_eventually_settles() {
        let mut world = KhysWorld::new();
        ground(&mut world, 99);
        world.spawn_kontraktion_from_offsets(
            1, vec![[0.0, 0.0, 0.0]], &[4.0], 0, [0.0, 100.5, 0.0]);
        // anchor 1.5 blocks BELOW the resting height — inside the ground
        world.process_cmd(PhysicsCmd::CreateRevoluteJoint {
            joint_id: 800, a: 1, b: 0,
            anchor_a: [0.0, 0.0, 0.0],
            anchor_b: [0.0, 99.0, 0.0],
            axis: [0.0, 1.0, 0.0],
        });
        for _ in 0..600 { world.step(1.0 / 60.0); }
        let body = world.bodies.get(world.kontras[&1].body).unwrap();
        assert!(body.is_sleeping(),
            "body pinned inside terrain by a world joint is still awake after 10s — anti_clip and the \
             joint projection are fighting each other forever");
    }

    #[test]
    fn diagnose_violated_joint_recovery() {
        // Which solver setting actually lets rapier close a badly violated joint? khysics lowers
        // normalized_max_corrective_velocity to 4.0 to stop terrain rebuilds punting resting kontras,
        // and that same cap throttles JOINT error correction.
        for (label, corrective, iters) in [
            ("khysics now  (cap 4)", 4.0f32, 6usize),
            ("rapier stock (cap 10)", 10.0, 6),
            ("uncapped", f32::MAX, 6),
            ("cap 4, 32 iters", 4.0, 32),
        ] {
            let mut world = KhysWorld::new();
            world.gravity = Vec3::ZERO;
            world.params.normalized_max_corrective_velocity = corrective;
            world.params.num_solver_iterations = iters;
            world.spawn_kontraktion_from_offsets(1, vec![[0.0, 0.0, 0.0]], &[4.0], 0, [0.0, 100.0, 0.0]);
            world.spawn_kontraktion_from_offsets(2, vec![[0.0, 0.0, 0.0]], &[4.0], 0, [0.0, 101.0, 0.0]);
            world.process_cmd(PhysicsCmd::CreateRevoluteJoint {
                joint_id: 900, a: 1, b: 2,
                anchor_a: [0.0, 0.5, 0.0], anchor_b: [0.0, -0.5, 0.0],
                axis: [0.0, 1.0, 0.0],
            });
            for _ in 0..30 { world.step(1.0 / 60.0); }
            // yank the head 1.5 blocks sideways WITHOUT going through create_joint's guard
            let h = world.kontras[&2].body;
            if let Some(b) = world.bodies.get_mut(h) {
                b.set_translation(Vec3::new(1.5, 101.0, 0.0), true);
            }
            for _ in 0..600 { world.step(1.0 / 60.0); }
            let a = world.bodies.get(world.kontras[&1].body).unwrap();
            let b = world.bodies.get(world.kontras[&2].body).unwrap();
            let (ta, tb) = (a.translation(), b.translation());
            let qa = a.rotation();
            let qb = b.rotation();
            let anchor_a = Vec3::new(ta.x, ta.y, ta.z)
                + Quat::from_xyzw(qa.x, qa.y, qa.z, qa.w) * Vec3::new(0.0, 0.5, 0.0);
            let anchor_b = Vec3::new(tb.x, tb.y, tb.z)
                + Quat::from_xyzw(qb.x, qb.y, qb.z, qb.w) * Vec3::new(0.0, -0.5, 0.0);
            println!("  {label:<22} residual after 10s = {:.4}", (anchor_a - anchor_b).length());
        }
    }

    // TerrainSlurper re-uploads wanted sections every server tick, and primeArea re-uploads a whole
    // region before every spawn — almost always with byte-identical occupancy. If an unchanged upload
    // still re-meshes the section, every kontra resting on it loses its resting contacts, wakes, and
    // gets shoved by penetration recovery. That is the "place a block anywhere and every build nearby
    // kicks off at once" bug, and it fires on every spawn too.
    #[test]
    fn re_uploading_an_unchanged_section_leaves_resting_builds_alone() {
        let mut world = KhysWorld::new();
        ground(&mut world, 99);
        world.spawn_kontraktion_from_offsets(
            1, vec![[0.0, -0.5, 0.0], [0.0, 0.5, 0.0]], &[4.0, 4.0], 0, [0.0, 101.0, 0.0]);
        world.spawn_kontraktion_from_offsets(
            2, vec![[0.0, 0.0, 0.0]], &[4.0], 0, [0.0, 101.5, 0.0]);
        world.process_cmd(PhysicsCmd::CreateRevoluteJoint {
            joint_id: 850, a: 1, b: 2,
            anchor_a: [0.0, 0.5, 0.0], anchor_b: [0.0, 0.0, 0.0], axis: [0.0, 1.0, 0.0],
        });
        for _ in 0..240 { world.step(1.0 / 60.0); }
        let settled = world.bodies.get(world.kontras[&1].body).unwrap().translation();
        assert!(world.bodies.get(world.kontras[&1].body).unwrap().is_sleeping(),
            "the build never settled, so this test cannot tell us anything");

        // the slurper doing its normal job: same occupancy, over and over
        let sy = sections::sec_coord(99);
        let ly = sections::sec_local(99);
        for _ in 0..60 {
            for sx in -1..=1 { for sz in -1..=1 {
                let mut bits = Box::new([0u64; 64]);
                for lz in 0..16 { for lx in 0..16 {
                    let idx = ((ly * 16 + lz) * 16 + lx) as usize;
                    bits[idx >> 6] |= 1u64 << (idx & 63);
                }}
                world.sections.upload([sx, sy, sz], bits, world.step_count());
            }}
            for _ in 0..4 { world.step(1.0 / 60.0); }
        }

        let body = world.bodies.get(world.kontras[&1].body).unwrap();
        let now = body.translation();
        let moved = Vec3::new(now.x - settled.x, now.y - settled.y, now.z - settled.z).length();
        assert!(moved < 0.01,
            "re-uploading identical terrain moved a settled build {moved:.3} blocks");
        assert!(body.is_sleeping(),
            "re-uploading identical terrain woke a settled build and it never got back to sleep");
    }

    #[test]
    fn diagnose_staggered_spawn_of_four_rigs() {
        // koper's exact routine: spawn them ONE AT A TIME, letting each settle. The moment the fourth
        // appears, all four launch in the same tick.
        let mut world = KhysWorld::new();
        ground(&mut world, 99);
        let mut worst_seen = 0.0f32;
        for n in 0..4i64 {
            let x = n as f32 * 4.0;
            let (base, head) = (n * 2 + 1, n * 2 + 2);
            world.spawn_kontraktion_from_offsets(
                base, vec![[0.0, -0.5, 0.0], [0.0, 0.5, 0.0]], &[4.0, 4.0], 0, [x, 101.0, 0.0]);
            world.spawn_kontraktion_from_offsets(
                head, vec![[0.0, 0.0, 0.0]], &[4.0], 0, [x, 101.5, 0.0]);
            world.process_cmd(PhysicsCmd::CreateRevoluteJoint {
                joint_id: 850 + n, a: base, b: head,
                anchor_a: [0.0, 0.5, 0.0], anchor_b: [0.0, 0.0, 0.0], axis: [0.0, 1.0, 0.0],
            });
            // watch every single step for a one-tick velocity spike anywhere in the world
            for step in 0..180 {
                world.step(1.0 / 60.0);
                let mut worst = 0.0f32;
                for k in world.kontras.values() {
                    if let Some(b) = world.bodies.get(k.body) {
                        let v = b.linvel();
                        worst = worst.max(Vec3::new(v.x, v.y, v.z).length());
                    }
                }
                if worst > worst_seen {
                    worst_seen = worst;
                    if worst > 1.0 {
                        println!("  rig {} step {step}: something is moving at {worst:.2} blocks/s", n + 1);
                    }
                }
            }
            println!("  after rig {} settled: fastest body {:.3} blocks/s", n + 1, worst_seen);
        }
    }

    #[test]
    fn diagnose_terrain_flip_under_resting_rigs() {
        // koper: placing AND destroying a lift breaks them, and you need a few. Both are just a world
        // block change. In khysics that marks the 16^3 section dirty, and rebuild_dirty REMOVES the
        // section collider and inserts a fresh one — waking every body resting on it and throwing away
        // its resting contacts.
        for count in [1i64, 3, 5] {
            let mut world = KhysWorld::new();
            ground(&mut world, 99);
            for n in 0..count {
                let x = n as f32 * 3.0;
                world.spawn_kontraktion_from_offsets(
                    n * 2 + 1, vec![[0.0, -0.5, 0.0], [0.0, 0.5, 0.0]], &[4.0, 4.0], 0, [x, 101.0, 0.0]);
                world.spawn_kontraktion_from_offsets(
                    n * 2 + 2, vec![[0.0, 0.0, 0.0]], &[4.0], 0, [x, 101.5, 0.0]);
                world.process_cmd(PhysicsCmd::CreateRevoluteJoint {
                    joint_id: 850 + n, a: n * 2 + 1, b: n * 2 + 2,
                    anchor_a: [0.0, 0.5, 0.0], anchor_b: [0.0, 0.0, 0.0],
                    axis: [0.0, 1.0, 0.0],
                });
            }
            for _ in 0..180 { world.step(1.0 / 60.0); }   // let them settle and sleep

            let report = |world: &KhysWorld, tag: &str| {
                let mut drift = 0.0f32; let mut slip = 0.0f32; let mut speed = 0.0f32;
                for n in 0..count {
                    let a = world.bodies.get(world.kontras[&(n * 2 + 1)].body).unwrap();
                    let b = world.bodies.get(world.kontras[&(n * 2 + 2)].body).unwrap();
                    let (ta, tb) = (a.translation(), b.translation());
                    let pa = Vec3::new(ta.x, ta.y, ta.z);
                    let qa = a.rotation();
                    let anchor = pa + Quat::from_xyzw(qa.x, qa.y, qa.z, qa.w) * Vec3::new(0.0, 0.5, 0.0);
                    drift = drift.max((pa - Vec3::new(n as f32 * 3.0, 101.0, 0.0)).length());
                    slip = slip.max((anchor - Vec3::new(tb.x, tb.y, tb.z)).length());
                    let v = a.linvel();
                    speed = speed.max(Vec3::new(v.x, v.y, v.z).length());
                }
                println!("  rigs={count} {tag:<22} drift={drift:.3} slip={slip:.4} speed={speed:.3}");
            };
            report(&world, "settled");

            // place the lift block: one cell flips solid in the same section
            world.process_cmd(PhysicsCmd::SetTerrainBlock { pos: [8, 100, 4], solid: true, boxes: Vec::new() });
            for _ in 0..180 { world.step(1.0 / 60.0); }
            report(&world, "after lift PLACED");

            // break it again
            world.process_cmd(PhysicsCmd::SetTerrainBlock { pos: [8, 100, 4], solid: false, boxes: Vec::new() });
            for _ in 0..180 { world.step(1.0 / 60.0); }
            report(&world, "after lift BROKEN");
        }
    }

    #[test]
    fn cutting_several_world_joints_at_once_does_not_blow_up_the_rigs() {
        for count in 1..=4i64 {
            let mut world = KhysWorld::new();
            ground(&mut world, 99);
            for n in 0..count { levitating_rig(&mut world, n, n as f32 * 4.0); }
            for _ in 0..120 { world.step(1.0 / 60.0); }   // hovering, held by the world joints

            let before = world.islands.island_state_problems(&world.bodies);
            assert!(before.is_empty(), "{count} levitating rigs already broke islands: {before:?}");

            // placing the lift: every orphan world joint cut in the SAME tick
            for n in 0..count { world.process_cmd(PhysicsCmd::DestroyJoint(800 + n)); }
            for _ in 0..600 { world.step(1.0 / 60.0); }

            let problems = world.islands.island_state_problems(&world.bodies);
            assert!(problems.is_empty(),
                "cutting {count} world joints at once broke rapier's island bookkeeping: {problems:?}");

            for n in 0..count {
                let (base, head) = (n * 2 + 1, n * 2 + 2);
                let a = world.bodies.get(world.kontras[&base].body).unwrap();
                let b = world.bodies.get(world.kontras[&head].body).unwrap();
                let (ta, tb) = (a.translation(), b.translation());
                let pa = Vec3::new(ta.x, ta.y, ta.z);
                let qa = a.rotation();
                let anchor_a = pa + Quat::from_xyzw(qa.x, qa.y, qa.z, qa.w) * Vec3::new(0.0, 0.5, 0.0);
                let slip = (anchor_a - Vec3::new(tb.x, tb.y, tb.z)).length();
                let drift_x = (pa.x - n as f32 * 4.0).abs();
                assert!(slip < 0.01,
                    "rig {n} of {count}: the bearing stretched {slip:.3} blocks after the cut");
                assert!(drift_x < 0.5,
                    "rig {n} of {count}: flung {drift_x:.2} blocks sideways after the cut");
                assert!((pa.y - 101.0).abs() < 0.3,
                    "rig {n} of {count}: should have fallen to 101, sits at {:.2}", pa.y);
            }
        }
    }

    #[test]
    fn liquid_slot_does_not_stop_a_body_and_solid_replacement_does() {
        let mut world = KhysWorld::new();
        world.gravity = Vec3::new(0.0, -28.0, 0.0);
        world.spawn_kontraktion_from_offsets(1, vec![[0.0, 0.0, 0.0]], &[1.0], 0, [0.0, 0.0, 0.0]);
        world.set_parked(1, true);
        let mut material = [0.0; 15];
        material[6] = -1.0;
        world.set_block_materials(1, &[material]);
        world.spawn_kontraktion_from_offsets(2, vec![[0.0, 0.0, 0.0]], &[1.0], 0, [0.0, 3.0, 0.0]);
        for _ in 0..45 { world.step(1.0 / 60.0); }
        assert!(world.bodies[world.kontras[&2].body].translation().y < -1.0,
            "liquid cargo acted as a solid floor");
        material[6] = 0.0;
        world.set_block_materials(1, &[material]);
        world.set_transform(2, [0.0, 3.0, 0.0], [0.0, 0.0, 0.0, 1.0]);
        for _ in 0..60 { world.step(1.0 / 60.0); }
        let height = world.bodies[world.kontras[&2].body].translation().y;
        assert!((height - 1.0).abs() < 0.1, "solid replacement lost collision: y={height}");
    }

    #[test]
    fn liquid_slot_removal_keeps_following_materials_in_wire_order() {
        let mut world = KhysWorld::new();
        world.spawn_kontraktion_from_offsets(1,
            vec![[0.0, 0.0, 0.0], [1.0, 0.0, 0.0], [2.0, 0.0, 0.0]], &[1.0; 3], 0, [0.0, 10.0, 0.0]);
        let mut materials = [[0.0; 15]; 3];
        for (i, m) in materials.iter_mut().enumerate() { m[9] = i as f32; m[12] = i as f32; }
        materials[1][6] = -1.0;
        materials[2][0] = 0.73;
        world.set_block_materials(1, &materials);
        assert!(!world.colliders[world.kontras[&1].colliders[1]].is_enabled(), "liquid slot is collidable");
        assert!(world.remove_block_at_local_offset(1, [1, 0, 0]));
        world.set_block_materials(1, &[materials[0], materials[2]]);
        let last = &world.colliders[world.kontras[&1].colliders[1]];
        assert!(last.is_enabled() && (last.friction() - 0.73).abs() < 1.0e-6,
            "removing fluid changed the following solid's material");
        assert!(world.add_block_at_local_offset(1, [1.0, 0.0, 0.0], 1.0));
        world.set_block_materials(1, &[materials[0], materials[2], materials[1]]);
        assert!(!world.colliders[world.kontras[&1].colliders[2]].is_enabled(), "new liquid slot remained solid");
    }

    #[test]
    fn flush_bearing_parts_keep_exact_material_order() {
        let mut world = KhysWorld::new();
        world.spawn_kontraktion_from_offsets(1,
            vec![[0.0, 0.0, 0.0], [0.49, 0.0, 0.0]], &[1.0; 2], 0, [0.0, 10.0, 0.0]);
        let mut materials = [[0.0; 15]; 2];
        materials[0][9] = 0.49;
        materials[0][12] = 0.49;
        materials[0][0] = 0.73;
        world.set_block_materials(1, &materials);
        assert_eq!(world.kontras[&1].block_offsets[0], [0.49, 0.0, 0.0],
            "flush wheel material was applied to the rotor's native slot");
        assert_eq!(world.kontras[&1].block_offsets[1], [0.0, 0.0, 0.0]);
    }

    #[test]
    fn removing_flush_wheel_keeps_rotor_slot_and_occupancy() {
        let mut world = KhysWorld::new();
        world.spawn_kontraktion_from_offsets(1,
            vec![[0.0, 0.0, 0.0], [0.49, 0.0, 0.0]], &[1.0; 2], 0, [0.0, 10.0, 0.0]);
        assert!(world.remove_block_at_exact_offset(1, [0.49, 0.0, 0.0]));
        assert_eq!(world.kontras[&1].block_offsets, vec![[0.0, 0.0, 0.0]], "wheel removal took the rotor slot");
        assert!(world.kontras[&1].block_set.contains(&[0, 0, 0]), "rotor lost native occupancy");
    }

    #[test]
    fn micro_grid_material_builds_exact_subcell_collider() {
        let mut world = KhysWorld::new();
        world.gravity = Vec3::ZERO;
        world.spawn_kontraktion_from_offsets(
            1, vec![[0.0, 0.0, 0.0]], &[1.0], 0, [0.0, 10.0, 0.0]);
        let cells = 1u64;
        world.set_block_materials(1, &[[
            0.8, 0.0, 0.0, 0.0, 1.0, 0.0, 4.0,
            f32::from_bits(cells as u32), f32::from_bits((cells >> 32) as u32),
            0.0, 0.0, 0.0, 0.0, 0.0, 0.0,
        ]]);
        let collider = world.colliders.get(world.kontras[&1].colliders[0]).unwrap();
        let aabb = collider.shape().compute_local_aabb();
        assert!((aabb.extents().x - 0.25).abs() < 1.0e-4);
        assert!((aabb.extents().y - 0.25).abs() < 1.0e-4);
        assert!((aabb.extents().z - 0.25).abs() < 1.0e-4);
        assert!((aabb.center() - Vec3::splat(-0.375)).length() < 1.0e-4);
    }

    #[test]
    fn wheel_material_moves_the_real_cylinder_to_the_rendered_wheel() {
        let mut world = KhysWorld::new();
        world.spawn_kontraktion_from_offsets(
            1, vec![[0.0, 0.0, 0.0]], &[8.0], 0, [0.0, 5.0, 0.0]);
        world.set_block_materials(1, &[[
            1.5, 0.0, 1.0, 1.0, 0.0, 0.0,
            0.0, 0.0, 0.0, 0.5, 0.125, -0.25, 0.0, 0.0, 0.0,
        ]]);
        let collider = world.colliders.get(world.kontras[&1].colliders[0]).unwrap();
        assert!((collider.position_wrt_parent().unwrap().translation
            - Vec3::new(0.5, 0.125, -0.25)).length() < 1.0e-5);
        let aabb = collider.shape().compute_local_aabb();
        assert!((aabb.extents() - Vec3::new(1.06, 0.25, 1.06)).length() < 1.0e-5);
    }

    #[test]
    fn wheel_material_radius_sizes_the_cylinder() {
        let mut world = KhysWorld::new();
        world.spawn_kontraktion_from_offsets(
            1, vec![[0.0, 0.0, 0.0]], &[8.0], 0, [0.0, 5.0, 0.0]);
        world.set_block_materials(1, &[[
            1.5, 0.0, 0.8125, 1.0, 0.0, 0.0,
            0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0,
        ]]);
        let collider = world.colliders.get(world.kontras[&1].colliders[0]).unwrap();
        let aabb = collider.shape().compute_local_aabb();
        assert!((aabb.extents() - Vec3::new(1.625, 0.25, 1.625)).length() < 1.0e-5);
    }

    #[test]
    fn idle_shifted_wheel_keeps_the_revolute_anchors_together() {
        let mut world = KhysWorld::new();
        let mut floor = Box::new([0u64; 64]);
        for z in 0..16usize {
            for x in 0..16usize {
                let idx = (15 * 16 + z) * 16 + x;
                floor[idx >> 6] |= 1u64 << (idx & 63);
            }
        }
        world.sections.upload([0, -1, 0], floor, 0);
        world.spawn_kontraktion_from_offsets(
            1, vec![[0.0, 0.0, 0.0]], &[8.0], 0, [8.0, 0.53, 8.0]);
        world.spawn_kontraktion_from_offsets(
            2, vec![[0.0, 0.0, 0.0]], &[8.0], 0, [8.0, 0.53, 8.0]);
        world.set_block_materials(2, &[[
            1.5, 0.0, 1.0, 1.0, 0.0, 0.0,
            0.0, 0.0, 0.0, 0.5, 0.125, -0.25, 0.0, 0.0, 0.0,
        ]]);
        world.process_cmd(PhysicsCmd::CreateRevoluteJoint {
            joint_id: 8,
            a: 1,
            b: 2,
            anchor_a: [0.0, 0.0, 0.0],
            anchor_b: [0.0, 0.0, 0.0],
            axis: [1.0, 0.0, 0.0],
        });
        for _ in 0..600 { world.step(1.0 / 60.0); }

        let a = world.bodies.get(world.kontras[&1].body).unwrap().translation();
        let b = world.bodies.get(world.kontras[&2].body).unwrap().translation();
        assert!((a - b).length() < 0.003, "idle wheel anchors separated by {}", (a - b).length());
        let state = world.build_snapshot().joints[&8];
        assert!(state[1].abs() < 0.01, "idle wheel spun without input at {}", state[1]);
    }

    #[test]
    fn loaded_wheel_does_not_shake_sideways_on_its_revolute() {
        let mut world = KhysWorld::new();
        let mut floor = Box::new([0u64; 64]);
        for z in 0..16usize {
            for x in 0..16usize {
                let idx = (15 * 16 + z) * 16 + x;
                floor[idx >> 6] |= 1u64 << (idx & 63);
            }
        }
        world.sections.upload([0, -1, 0], floor, 0);
        world.spawn_kontraktion_from_offsets(
            1, vec![[0.0, 0.0, 0.0]], &[8.0], 0, [8.0, 0.53, 8.0]);
        world.spawn_kontraktion_from_offsets(
            2, vec![[0.0, 0.0, 0.0]], &[8.0], 0, [8.0, 0.53, 8.0]);
        world.set_block_materials(2, &[[
            1.5, 0.0, 1.0, 1.0, 0.0, 0.0,
            0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0,
        ]]);
        assert!(world.add_block_at_local_offset(2, [0.0, 1.0, 0.0], 8.0));
        world.process_cmd(PhysicsCmd::CreateRevoluteJoint {
            joint_id: 8,
            a: 1,
            b: 2,
            anchor_a: [0.0, 0.0, 0.0],
            anchor_b: [0.0, 0.0, 0.0],
            axis: [1.0, 0.0, 0.0],
        });

        let mut max_anchor_error = 0.0f32;
        for _ in 0..600 {
            world.step(1.0 / 60.0);
            let a = world.bodies.get(world.kontras[&1].body).unwrap().translation();
            let b = world.bodies.get(world.kontras[&2].body).unwrap().translation();
            max_anchor_error = max_anchor_error.max((a - b).length());
        }
        let wheel = world.bodies.get(world.kontras[&2].body).unwrap();
        let sideways_spin = Vec3::new(0.0, wheel.angvel().y, wheel.angvel().z).length();
        assert!(max_anchor_error < 0.01, "loaded wheel anchor shook by {max_anchor_error}");
        assert!(sideways_spin < 0.03, "loaded wheel gained sideways spin {sideways_spin}");
    }

    #[test]
    fn model_hitbox_boxes_become_a_rapier_compound() {
        let mut world = KhysWorld::new();
        world.spawn_kontraktion_from_offsets(
            1, vec![[0.0, 0.0, 0.0]], &[4.0], 0, [0.0, 5.0, 0.0]);
        world.set_block_materials(1, &[[
            0.8, 0.0, 0.0, 0.0, 1.0, 0.0,
            0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0,
        ]]);
        world.set_block_shapes(1, &[
            [0.0, -0.25, 0.0, 0.0, 0.25, 0.5, 0.5, 0.0, 0.0, 0.0, 1.0],
            [0.0, 0.375, 0.0, 0.0, 0.125, 0.25, 0.25, 0.0, 0.0, 0.0, 1.0],
        ]);
        let collider = world.colliders.get(world.kontras[&1].colliders[0]).unwrap();
        let aabb = collider.shape().compute_local_aabb();
        assert!((aabb.mins.x + 0.5).abs() < 1.0e-5);
        assert!((aabb.maxs.x - 0.5).abs() < 1.0e-5);
        assert!((aabb.extents().y - 1.0).abs() < 1.0e-5);
    }

    #[test]
    fn block_material_refresh_keeps_each_collider_on_its_block_after_removal() {
        let mut world = KhysWorld::new();
        world.spawn_kontraktion_from_offsets(
            1,
            vec![[0.0, 0.0, 0.0], [1.0, 0.0, 0.0], [2.0, 0.0, 0.0]],
            &[1.0, 1.0, 1.0],
            0,
            [0.0, 10.0, 0.0],
        );
        assert!(world.remove_block_at_local_offset(1, [1, 0, 0]));
        world.set_block_materials(1, &[
            [0.8, 0.0, 0.0, 0.0, 1.0, 0.0, 0.0, 0.0, 0.0,
                0.0, 0.0, 0.0, 0.0, 0.0, 0.0],
            [0.8, 0.0, 0.0, 0.0, 1.0, 0.0, 0.0, 0.0, 0.0,
                2.0, 0.0, 0.0, 2.0, 0.0, 0.0],
        ]);
        let kontra = &world.kontras[&1];
        let positions: Vec<Vec3> = kontra.colliders.iter()
            .map(|handle| world.colliders[*handle].position_wrt_parent().unwrap().translation)
            .collect();
        assert_eq!(positions, vec![Vec3::ZERO, Vec3::new(2.0, 0.0, 0.0)]);

        assert!(world.remove_block_at_local_offset(1, [2, 0, 0]));
        let kontra = &world.kontras[&1];
        assert_eq!(kontra.colliders.len(), 1);
        assert_eq!(
            world.colliders[kontra.colliders[0]].position_wrt_parent().unwrap().translation,
            Vec3::ZERO,
        );
    }

    #[test]
    fn model_shape_refresh_does_not_drag_an_offset_block_to_body_origin() {
        let mut world = KhysWorld::new();
        world.spawn_kontraktion_from_offsets(
            1, vec![[2.0, 0.0, 0.0]], &[1.0], 0, [0.0, 10.0, 0.0]);
        world.set_block_materials(1, &[[
            0.8, 0.0, 0.0, 0.0, 1.0, 0.0,
            0.0, 0.0, 0.0, 2.0, 0.0, 0.0, 2.0, 0.0, 0.0,
        ]]);
        world.set_block_shapes(1, &[[
            0.0, 0.0, 0.0, 0.0, 0.25, 0.25, 0.25, 0.0, 0.0, 0.0, 1.0,
        ]]);
        let collider = world.colliders[world.kontras[&1].colliders[0]].position_wrt_parent().unwrap();
        assert_eq!(collider.translation, Vec3::new(2.0, 0.0, 0.0));
    }

    #[test]
    fn off_center_hit_moves_and_turns_the_body_in_the_hit_direction() {
        let mut world = KhysWorld::new();
        world.gravity = Vec3::ZERO;
        world.spawn_kontraktion_from_offsets(
            1, vec![[0.0, 0.0, 0.0]], &[4.0], 0, [0.0, 10.0, 0.0]);
        world.apply_impulse_at_point(1, [12.0, 0.0, 0.0], [0.0, 11.0, 0.0]);

        let body = world.bodies.get(world.kontras[&1].body).unwrap();
        assert!(body.linvel().x > 0.1, "hit did not move the body along the impulse");
        assert!(body.angvel().z.abs() > 0.1, "off-center hit did not turn the body");
    }

    #[test]
    fn local_impulse_keeps_its_direction_and_lever_arm_at_the_live_pose() {
        for origin in [[0.0, 100.0, 0.0], [6600.0, 200.0, 2600.0], [20_000_000.0, 200.0, 20_000_000.0]] {
            for rotation in [Quat::IDENTITY, Quat::from_rotation_z(std::f32::consts::FRAC_PI_2)] {
                let mut world = KhysWorld::new();
                world.gravity = Vec3::ZERO;
                world.spawn_kontraktion_from_offsets(1, vec![[0.25, -0.5, 0.125]], &[4.0], 0, [0.0, 100.0, 0.0]);
                let handle = world.kontras[&1].body;
                world.bodies.get_mut(handle).unwrap().recompute_mass_properties_from_colliders(&world.colliders);
                world.set_transform(1, origin, rotation.to_array());
                world.process_cmd(PhysicsCmd::ApplyLocalImpulseAtPoint {
                    id: 1, imp: [12.0, 0.0, 0.0], point: [0.25, 0.5, 0.125],
                });
                let body = world.bodies.get(handle).unwrap();
                assert!((body.linvel() - rotation * Vec3::new(3.0, 0.0, 0.0)).length() < 0.001,
                    "local impulse pointed away from the live pose at {origin:?}");
                // A unit cube of mass 4 has inertia 2/3; a one-block arm gives -12 angular impulse.
                assert!((body.angvel() - Vec3::new(0.0, 0.0, -18.0)).length() < 0.001,
                    "local lever arm changed at {origin:?}: {:?}", body.angvel());
            }
        }
    }

    #[test]
    fn local_impulse_rejects_non_finite_vectors() {
        let mut world = KhysWorld::new();
        world.spawn_kontraktion_from_offsets(1, vec![[0.0, 0.0, 0.0]], &[4.0], 0, [0.0, 100.0, 0.0]);
        for invalid in [f32::NAN, f32::INFINITY, f32::NEG_INFINITY] {
            for component in 0..3 {
                let mut vector = [0.0; 3];
                vector[component] = invalid;
                world.process_cmd(PhysicsCmd::ApplyLocalImpulseAtPoint { id: 1, imp: vector, point: [0.0; 3] });
                world.process_cmd(PhysicsCmd::ApplyLocalImpulseAtPoint { id: 1, imp: [12.0, 0.0, 0.0], point: vector });
            }
        }
        let body = world.bodies.get(world.kontras[&1].body).unwrap();
        assert_eq!(body.linvel(), Vec3::ZERO);
        assert_eq!(body.angvel(), Vec3::ZERO);
    }

    #[test]
    fn rope_couplings_pull_a_chain_and_follow_body_lifetime() {
        let mut world = KhysWorld::new();
        world.gravity = Vec3::ZERO;
        for id in 1..=3 {
            world.spawn_kontraktion_from_offsets(id, vec![[0.0, 0.0, 0.0]], &[1.0], 0,
                [(id - 1) as f32 * 5.0, 100.0, 0.0]);
        }
        for a in 1..=2 {
            world.process_cmd(PhysicsCmd::CreateRopeJoint {
                joint_id: 10 + a, a, b: a + 1,
                anchor_a: [1.0, 0.0, 0.0], anchor_b: [-1.0, 0.0, 0.0], length: 4.0,
            });
        }
        let first = world.kontras[&1].body;
        let third = world.kontras[&3].body;
        world.bodies[first].set_linvel(Vec3::new(-12.0, 0.0, 0.0), true);
        for _ in 0..120 { world.step(1.0 / 60.0); }
        let a = world.bodies[first].translation().x;
        let c = world.bodies[third].translation().x;
        assert!(c < 8.0, "the last body was never pulled: x={c}");
        assert!(c - a <= 12.2, "rope limit failed: {}", c - a);

        world.destroy_contraption(2);
        assert!(world.rope_joints.is_empty());
        world.step(1.0 / 60.0);
    }

    #[test]
    fn destroying_a_jointed_kontra_keeps_the_world_alive() {
        let mut world = KhysWorld::new();
        world.spawn_kontraktion_from_offsets(1, vec![[0.0, 0.0, 0.0]], &[1.0], 0, [0.0, 100.0, 0.0]);
        world.spawn_kontraktion_from_offsets(2, vec![[0.0, 0.0, 0.0]], &[1.0], 0, [2.0, 100.0, 0.0]);
        world.process_cmd(PhysicsCmd::CreateRevoluteJoint {
            joint_id: 9, a: 1, b: 2,
            anchor_a: [1.0, 0.0, 0.0], anchor_b: [-1.0, 0.0, 0.0], axis: [0.0, 1.0, 0.0],
        });
        for _ in 0..10 { world.step(1.0 / 60.0); }
        world.destroy_contraption(1);
        assert!(world.joints.is_empty(), "joint record survived its kontra");
        for _ in 0..10 { world.step(1.0 / 60.0); } // must not panic on the dangling handle
        assert!(world.build_snapshot().joints.is_empty());
    }

    // a plus of four flat plates, spun about +Y and held in place: the average push per step.
    // flat is how every real micro block rotor looks, blocks can't be twisted
    fn koper_rotor(spin: f32, tilt_deg: f32) -> f32 {
        let mut world = KhysWorld::new();
        let offsets = vec![[1.0, 0.0, 0.0], [0.0, 0.0, 1.0], [-1.0, 0.0, 0.0], [0.0, 0.0, -1.0]];
        world.spawn_kontraktion_from_offsets(1, offsets.clone(), &[1.0, 1.0, 1.0, 1.0], 0, [0.0, 100.0, 0.0]);
        let kontra = world.kontras.get_mut(&1).unwrap();
        kontra.aero_mode = AeroMode::Correct;
        let tilt = tilt_deg.to_radians();
        for off in &offsets {
            let arm = Vec3::from(*off);
            let mut surface = wing();
            surface.off = arm;
            // tilt 90 = a paddle standing across the spin, not a blade
            surface.normal = (Vec3::Y * tilt.cos() + arm.normalize() * tilt.sin()).normalize();
            kontra.aero.push(surface);
        }
        let handle = kontra.body;
        // on a hub like on a bearing: the joint axis (+Y, out of the hub) is the way it pushes
        world.spawn_kontraktion_from_offsets(2, vec![[0.0, 0.0, 0.0]], &[1.0], 0, [0.0, 98.0, 0.0]);
        world.process_cmd(PhysicsCmd::CreateRevoluteJoint {
            joint_id: 5, a: 2, b: 1, anchor_a: [0.0, 2.0, 0.0], anchor_b: [0.0, 0.0, 0.0], axis: [0.0, 1.0, 0.0],
        });
        let hub = world.kontras[&2].body;
        let mut sum = 0.0;
        for _ in 0..30 {
            for h in [handle, hub] { world.bodies.get_mut(h).unwrap().set_linvel(Vec3::ZERO, true); }
            world.bodies.get_mut(handle).unwrap().set_angvel(Vec3::new(0.0, spin, 0.0), true);
            world.bodies.get_mut(hub).unwrap().set_angvel(Vec3::ZERO, true);
            world.step(1.0 / 60.0);
            sum += world.bodies.get(handle).unwrap().linvel().y;
        }
        sum / 30.0
    }

    #[test]
    fn a_spinning_plus_of_flat_plates_is_a_propeller() {
        let still = koper_rotor(0.0, 0.0);
        let forward = koper_rotor(20.0, 0.0);
        let backward = koper_rotor(-20.0, 0.0);
        let faster = koper_rotor(30.0, 0.0);
        assert!(forward > still + 0.2, "spinning plus gave no thrust: still={still} spun={forward}");
        // Reversing motion keeps the same blade twist and reverses thrust.
        assert!(backward < still - 0.2, "turned against its twist it should push in: still={still} back={backward}");
        assert!(((forward - still) + (backward - still)).abs() < 0.05,
            "one spin direction pushes harder than the other: up={forward} down={backward}");
        assert!(faster > forward, "spinning faster should push harder: 20={forward} 30={faster}");
        let paddles = koper_rotor(20.0, 90.0);
        assert!((paddles - still).abs() < 0.2, "plates standing across the spin are not blades: {paddles}");
    }

    #[test]
    fn proper_wings_keep_gliding_without_becoming_a_motor() {
        let low = glider(AeroMode::Low);
        let correct = glider(AeroMode::Correct);
        let extreme = glider(AeroMode::Extreme);
        assert!(low.0 > 10.0 && low.1 < correct.1, "Low lost its basic arcade glide: {low:?}");
        assert!(correct.0 > 28.0, "Correct stopped instead of gliding: {correct:?}");
        assert!(extreme.0 > 28.0, "Extreme stopped instead of gliding: {extreme:?}");
        // energy height: a glider launched below flying speed trades height for speed first, so judge
        // height + v²/2g, not height. the start is y=100 at ~16 m/s
        let energy = |g: (f32, f32, f32)| g.1 + g.2 * g.2 / (2.0 * 28.0);
        let start = 100.0 + (1.0f32 + 256.0) / (2.0 * 28.0);
        for (name, g) in [("Correct", correct), ("Extreme", extreme)] {
            let lost = start - energy(g);
            assert!(lost > 0.0, "{name} glider manufactured energy: {g:?}");
            assert!(g.0 / lost > 2.5, "{name} glide ratio is still a brick: {g:?}, lost {lost}");
        }
        assert!((correct.0 - extreme.0).abs() > 1.0 || (correct.1 - extreme.1).abs() > 1.0,
            "Correct and Extreme collapsed into the same model");
    }

    // ── the vehicle toolkit ──────────────────────────────────────────────────

    fn lone_block(gravity: Vec3, mass: f32) -> KhysWorld {
        let mut world = KhysWorld::new();
        world.gravity = gravity;
        world.spawn_kontraktion_from_offsets(1, vec![[0.0, 0.0, 0.0], [1.0, 0.0, 0.0]], &[mass, mass], 0,
            [0.0, 100.0, 0.0]);
        world
    }

    fn y_of(world: &KhysWorld) -> f32 { world.bodies.get(world.kontras[&1].body).unwrap().translation().y }

    #[test]
    fn a_held_push_keeps_working_every_step() {
        let mut world = lone_block(Vec3::new(0.0, -28.0, 0.0), 1.0);
        // exactly the weight: a one-step force would let it fall at 2/3 g, a held one hovers
        world.process_cmd(PhysicsCmd::SetHeldPush { id: 1, force: [0.0, 2.0 * 28.0, 0.0], torque: [0.0; 3] });
        for _ in 0..120 { world.step(1.0 / 60.0); }
        let y = y_of(&world);
        assert!((y - 100.0).abs() < 0.5, "held push should hover the body, it went to y={y}");
        world.process_cmd(PhysicsCmd::SetHeldPush { id: 1, force: [0.0; 3], torque: [0.0; 3] });
        for _ in 0..60 { world.step(1.0 / 60.0); }
        assert!(y_of(&world) < 95.0, "clearing the push should let it fall");
    }

    static PUSH_CALLS: std::sync::atomic::AtomicU32 = std::sync::atomic::AtomicU32::new(0);
    extern "C" fn hover_pusher(id: i64, state: *const f32, out: *mut f32) {
        if id != 4242 { return; }
        PUSH_CALLS.fetch_add(1, std::sync::atomic::Ordering::Relaxed);
        let s = unsafe { std::slice::from_raw_parts(state, BODY_STATE_LEN) };
        let o = unsafe { std::slice::from_raw_parts_mut(out, 6) };
        // cancel gravity and brake the vertical speed with fresh velocity — a servo that only works
        // if the state really is this step's
        let mass = s[19];
        o[1] = -s[30] * mass - s[8] * mass * 10.0;
    }

    #[test]
    fn the_pusher_sees_fresh_state_and_holds_a_body() {
        let mut world = KhysWorld::new();
        world.gravity = Vec3::new(0.0, -28.0, 0.0);
        world.spawn_kontraktion_from_offsets(4242, vec![[0.0, 0.0, 0.0]], &[3.0], 0, [0.0, 100.0, 0.0]);
        PUSHER.store(hover_pusher as usize, std::sync::atomic::Ordering::Release);
        world.process_cmd(PhysicsCmd::SetPushed { id: 4242, on: true });
        for _ in 0..180 { world.step(1.0 / 60.0); }
        let y = world.bodies.get(world.kontras[&4242].body).unwrap().translation().y;
        assert!(PUSH_CALLS.load(std::sync::atomic::Ordering::Relaxed) >= 180, "pusher not called every step");
        assert!((y - 100.0).abs() < 0.5, "pusher failed to hold the body, y={y}");
    }

    // the wagons of one train on its rails never push each other apart (owner's recording 2026-11-24)
    #[test]
    fn no_contact_bodies_overlap_without_pushing_apart() {
        let spread = |no_contact: bool| {
            let mut world = KhysWorld::new();
            world.gravity = Vec3::ZERO;
            // two blocks half inside each other
            world.spawn_kontraktion_from_offsets(11, vec![[0.0, 0.0, 0.0]], &[3.0], 0, [0.0, 100.0, 0.0]);
            world.spawn_kontraktion_from_offsets(12, vec![[0.0, 0.0, 0.0]], &[3.0], 0, [0.5, 100.0, 0.0]);
            if no_contact { world.process_cmd(PhysicsCmd::SetNoContact { a: 12, b: 11, on: true }); }
            for _ in 0..60 { world.step(1.0 / 60.0); }
            let x = |id: i64| world.bodies.get(world.kontras[&id].body).unwrap().translation().x;
            x(12) - x(11)
        };
        let apart = spread(false);
        let together = spread(true);
        assert!(apart > 0.9, "overlapping bodies should push apart, gap {apart}");
        assert!((together - 0.5).abs() < 1e-3, "no-contact bodies moved apart to {together}");
    }

    // dropped from many heights, so every phase of "how far over the slime did the step find it" is in there
    #[test]
    fn slime_throws_a_body_back_from_any_height() {
        let mut flat = Vec::new();
        for i in 0..24 {
            let mut world = slab_world(0);
            for x in 0..4 { for z in 0..4 {
                world.process_cmd(PhysicsCmd::SetTerrainMaterial { pos: [x, 0, z], material: Some([0.8, 0.8]) });
            }}
            let start = 4.5 + i as f32 * 0.037;
            world.spawn_kontraktion_from_offsets(31, vec![[0.0, 0.0, 0.0], [1.0, 0.0, 0.0]], &[1.0, 1.0], 0, [1.5, start, 1.5]);
            let (mut low, mut rise) = (f32::MAX, 0f32);
            for _ in 0..180 {
                world.step(1.0 / 60.0);
                let y = world.bodies.get(world.kontras[&31].body).unwrap().translation().y;
                low = low.min(y);
                rise = rise.max(y - low);
            }
            if rise < 0.6 { flat.push((start, rise)); }
        }
        assert!(flat.is_empty(), "no bounce off slime from {flat:?}");
    }

    // a wagon's nose reaches into the bank of a ramp (under the rail line) and passes, a wall above it stops it
    #[test]
    fn a_wagon_on_rails_passes_its_track_bed_and_not_a_wall() {
        let reached = |wall: bool, bed: bool| {
            let mut world = slab_world(0);
            world.gravity = Vec3::ZERO;
            // the step in front of it: one block high, or five
            for y in 0..if wall { 5 } else { 1 } { for z in -2..3 {
                world.process_cmd(PhysicsCmd::SetTerrainBlock { pos: [6, 1 + y, z], solid: true, boxes: Vec::new() });
            }}
            world.spawn_kontraktion_from_offsets(21, vec![[0.0, 0.0, 0.0]], &[3.0], 0, [2.5, if wall { 4.0 } else { 1.55 }, 0.5]);
            if bed { world.process_cmd(PhysicsCmd::SetRailBed { id: 21, deck: 0, up: 1.0,
                points: vec![[-4.0, 1.0, 0.5], [4.0, 1.0, 0.5], [6.0, 2.0, 0.5], [20.0, 2.0, 0.5]] }); }
            for _ in 0..90 {
                let body = world.kontras[&21].body;
                world.bodies.get_mut(body).unwrap().set_linvel(Vec3::new(4.0, 0.0, 0.0), true);
                world.step(1.0 / 60.0);
            }
            world.bodies.get(world.kontras[&21].body).unwrap().translation().x
        };
        assert!(reached(false, false) < 6.2, "the step should stop a plain body, x {}", reached(false, false));
        assert!(reached(false, true) > 7.5, "the bed under the rails stopped its wagon, x {}", reached(false, true));
        assert!(reached(true, true) < 6.2, "a wall over the rails let the wagon through, x {}", reached(true, true));
    }

    #[test]
    fn an_angular_impulse_spins_without_moving() {
        let mut world = lone_block(Vec3::ZERO, 1.0);
        world.process_cmd(PhysicsCmd::ApplyAngularImpulse { id: 1, imp: [0.0, 2.0, 0.0] });
        world.step(1.0 / 60.0);
        let b = world.bodies.get(world.kontras[&1].body).unwrap();
        assert!(b.angvel().y > 0.5, "no spin: {:?}", b.angvel());
        assert!(b.linvel().length() < 1e-3, "spin kick moved the body: {:?}", b.linvel());
    }

    #[test]
    fn body_state_reports_mass_com_and_inertia() {
        let mut world = lone_block(Vec3::new(0.0, -28.0, 0.0), 2.0);
        world.step(1.0 / 60.0);
        let snap = world.build_snapshot();
        let s = snap.kontras[&1].state;
        assert!((s[19] - 4.0).abs() < 1e-3, "mass {}", s[19]);
        // two equal blocks at x=0 and x=1: COM halfway
        assert!((s[16] - 0.5).abs() < 1e-3, "local com x {}", s[16]);
        // about the x axis each cube is m/6, about y/z the pair adds m*0.5^2 each
        assert!((s[20] - 2.0 * 2.0 / 6.0).abs() < 1e-2, "Ixx {}", s[20]);
        assert!((s[24] - (2.0 * 2.0 / 6.0 + 4.0 * 0.25)).abs() < 1e-2, "Iyy {}", s[24]);
        assert!((s[30] + 28.0).abs() < 1e-3, "gravity {}", s[30]);
    }

    #[test]
    fn gravity_scale_zero_floats_in_air() {
        let mut world = lone_block(Vec3::new(0.0, -28.0, 0.0), 1.0);
        world.process_cmd(PhysicsCmd::SetGravityScale { id: 1, scale: 0.0 });
        for _ in 0..60 { world.step(1.0 / 60.0); }
        assert!((y_of(&world) - 100.0).abs() < 0.05);
    }

    #[test]
    fn buoyancy_scale_zero_sinks_a_floater() {
        let mut world = KhysWorld::new();
        flood(&mut world, 0, 40);
        world.spawn_kontraktion_from_offsets(1, vec![[0.0, 0.0, 0.0]], &[0.5], 0, [8.0, 38.0, 8.0]);
        world.process_cmd(PhysicsCmd::SetBuoyancyScale { id: 1, scale: 0.0 });
        for _ in 0..600 { world.step(1.0 / 60.0); }
        assert!(y_of(&world) < 34.0, "a zero buoyancy block still floats at {}", y_of(&world));
    }

    // a 5x5 tub two walls high, too heavy for its own planks: 57 blocks displace 57, weigh 62.7
    fn tub(world: &mut KhysWorld, y: f32, mouths: bool) { tub_of(world, 5, 5, 2, y, mouths); }

    // a w x l tub with walls h high, planks a bit heavier than water
    fn tub_of(world: &mut KhysWorld, w: i32, l: i32, h: i32, y: f32, mouths: bool) {
        let mut offsets = Vec::new();
        for x in 0..w { for z in 0..l { offsets.push([x as f32, 0.0, z as f32]); } }
        for hy in 1..=h { for x in 0..w { for z in 0..l {
            if x == 0 || x == w - 1 || z == 0 || z == l - 1 { offsets.push([x as f32, hy as f32, z as f32]); }
        } } }
        let masses = vec![1.1; offsets.len()];
        world.spawn_kontraktion_from_offsets(1, offsets, &masses, 0, [8.0, y, 8.0]);
        let (mut cells, mut open) = (Vec::new(), Vec::new());
        for x in 1..w - 1 { for z in 1..l - 1 {
            for hy in 1..=h { cells.push([x as f32, hy as f32, z as f32]); }
            open.push([x as f32, (h + 1) as f32, z as f32]);
        } }
        world.process_cmd(PhysicsCmd::SetHullAir { id: 1, volume: 1.0, cells, mouths: if mouths { open } else { Vec::new() } });
    }

    #[test]
    fn a_hull_floats_on_the_air_it_holds() {
        let mut bare = KhysWorld::new();
        flood(&mut bare, 0, 40);
        tub(&mut bare, 41.0, true);
        bare.process_cmd(PhysicsCmd::SetHullAir { id: 1, volume: 1.0, cells: Vec::new(), mouths: Vec::new() });
        for _ in 0..900 { bare.step(1.0 / 60.0); }
        assert!(y_of(&bare) < 30.0, "a tub heavier than its planks floats without its air, y {}", y_of(&bare));

        let mut world = KhysWorld::new();
        flood(&mut world, 0, 40);
        tub(&mut world, 41.0, true);
        for _ in 0..900 { world.step(1.0 / 60.0); }
        assert!(y_of(&world) > 37.0, "a tub does not float on its air, y {}", y_of(&world));
        assert!(world.kontras[&1].flood < 0.05, "a floating tub took on water: {}", world.kontras[&1].flood);
        let r = world.bodies.get(world.kontras[&1].body).unwrap().rotation();
        let up = Quat::from_xyzw(r.x, r.y, r.z, r.w) * Vec3::Y;
        assert!(up.y > 0.98, "the floating tub does not sit level: up.y {}", up.y);
    }

    // owner 2026-11-28: a ship set down on water hopped for a very long time. the air it floats on gave
    // lift and no drag, so only the planks damped it: a spring with almost no damper
    #[test]
    fn a_hull_dropped_on_water_settles_instead_of_bobbing() {
        // a small tub, a ship-sized one (mostly air) and a long one four walls high
        for (w, l, h) in [(5, 5, 2), (9, 15, 3), (7, 21, 4)] {
            let mut world = KhysWorld::new();
            flood(&mut world, 0, 40);
            tub_of(&mut world, w, l, h, 42.0, false);
            let mut ys = Vec::new();
            for _ in 0..900 { world.step(1.0 / 60.0); ys.push(y_of(&world)); }
            let swing = |from: usize, to: usize| {
                let part = &ys[from..to];
                part.iter().cloned().fold(f32::MIN, f32::max) - part.iter().cloned().fold(f32::MAX, f32::min)
            };
            let (early, late) = (swing(60, 240), swing(360, 600));
            eprintln!("bob {w}x{l}x{h}: swing 1-4 s {early:.3}, 6-10 s {late:.3}, final y {:.3}", ys[899]);
            assert!(late < 0.05, "a {w}x{l}x{h} hull still bobs {late:.3} blocks 6-10 s after the drop (1-4 s: {early:.3})");
        }
    }

    #[test]
    fn an_open_hull_under_water_floods_and_a_sealed_one_rises() {
        let mut open = KhysWorld::new();
        flood(&mut open, 0, 40);
        tub(&mut open, 20.0, true);
        for _ in 0..900 { open.step(1.0 / 60.0); }
        assert!(open.kontras[&1].flood > 0.99, "an open hull deep under water stayed dry: {}", open.kontras[&1].flood);
        assert!(y_of(&open) < 15.0, "a flooded hull did not sink, y {}", y_of(&open));

        let mut sealed = KhysWorld::new();
        flood(&mut sealed, 0, 40);
        tub(&mut sealed, 20.0, false);
        for _ in 0..900 { sealed.step(1.0 / 60.0); }
        assert!(y_of(&sealed) > 30.0, "sealed air did not lift its hull, y {}", y_of(&sealed));
    }

    #[test]
    fn block_mass_can_change_in_place() {
        let mut world = lone_block(Vec3::ZERO, 1.0);
        world.process_cmd(PhysicsCmd::SetBlockMass { id: 1, offset: [1.0, 0.0, 0.0], mass: 9.0 });
        world.step(1.0 / 60.0);
        let s = world.build_snapshot().kontras[&1].state;
        assert!((s[19] - 10.0).abs() < 1e-3, "mass after change {}", s[19]);
        assert!((s[16] - 0.9).abs() < 1e-3, "com should follow the heavy block, {}", s[16]);
    }
}

#[cfg(test)]
mod koper_plane_tests {
    use super::*;

    fn plate(off: Vec3, normal: Vec3) -> AeroSurface {
        AeroSurface { off, normal, area: 1.0, cd: 0.8, cl: 2.0, propeller: 2.0, buoy: 0.0, chunky: false }
    }

    // a plus of four flat plates on its own body, jointed to `chassis` at `at` spinning about `axis`
    fn prop(world: &mut KhysWorld, id: i64, chassis: i64, chassis_pos: Vec3, at: Vec3, axis: Vec3, joint: i64, vel: f32) {
        let (u, v) = if axis.x.abs() > 0.5 { (Vec3::Y, Vec3::Z) } else if axis.y.abs() > 0.5 { (Vec3::X, Vec3::Z) } else { (Vec3::X, Vec3::Y) };
        let arms = [u, -u, v, -v];
        let offsets: Vec<[f32; 3]> = arms.iter().map(|a| [a.x, a.y, a.z]).collect();
        let centre = chassis_pos + at + axis;
        world.spawn_kontraktion_from_offsets(id, offsets, &[0.2, 0.2, 0.2, 0.2], 0, [centre.x, centre.y, centre.z]);
        let k = world.kontras.get_mut(&id).unwrap();
        k.aero_mode = AeroMode::Correct;
        for a in arms { k.aero.push(plate(a, axis)); }
        world.process_cmd(PhysicsCmd::CreateRevoluteJoint {
            joint_id: joint, a: chassis, b: id,
            anchor_a: [at.x + axis.x * 0.5, at.y + axis.y * 0.5, at.z + axis.z * 0.5],
            anchor_b: [-axis.x * 0.5, -axis.y * 0.5, -axis.z * 0.5],
            axis: [axis.x, axis.y, axis.z],
        });
        world.process_cmd(PhysicsCmd::JointSetMotor { joint_id: joint, target_vel: vel, max_force: 4000.0 });
    }

    // owner 2026-12-11, MechanikaCraft: a plane copy hung at y 190 over terrain the server had not sent. the
    // engine held it there every step, but its parts' velocity kept growing while they stood still, up to the
    // 10000 b/s runaway cap, and the terrain look-ahead built from that velocity asked for ten million
    // sections a step: 2.5 s per step. a held plane must keep the speed it had and stay cheap
    #[test]
    fn a_plane_held_without_terrain_keeps_its_speed_and_stays_cheap() {
        let mut world = KhysWorld::new();
        world.terrain_y_bounds = Some((-4, 19));
        let pos = Vec3::new(1784.0, 190.0, 2042.0);
        let mut frame = Vec::new();
        for x in -10..10 { for z in -6..7 { for y in 0..2 { frame.push([x as f32, y as f32, z as f32]); } } }
        let masses = vec![1.0; frame.len()];
        world.spawn_kontraktion_from_offsets(1, frame, &masses, 0, [pos.x, pos.y, pos.z]);
        assert!(world.kontras[&1].hull.is_some(), "the frame has to be a giant to be held");
        prop(&mut world, 2, 1, pos, Vec3::new(0.0, 0.5, 7.0), Vec3::Z, 10, 30.0);
        // its engine pods pushed: thrusters (the parts that ran away on the server carried three each)
        world.process_cmd(PhysicsCmd::SetHeldPush { id: 2, force: [0.0, 0.0, 400.0], torque: [0.0; 3] });
        let (mut fastest, mut slowest_step) = (0.0f32, 0.0f64);
        for i in 0..600 {
            // whatever crept the parts up on the server: every step something adds speed to the held engine pod
            let creep = body(&world, 2).linvel() + Vec3::new(4.5, 3.0, 4.5);
            world.process_cmd(PhysicsCmd::SetVelocity { id: 2, v: [creep.x, creep.y, creep.z] });
            if i == 599 { break; }
            let t = std::time::Instant::now();
            world.step(1.0 / 60.0);
            slowest_step = slowest_step.max(t.elapsed().as_secs_f64() * 1000.0);
            for id in [1i64, 2] { fastest = fastest.max(body(&world, id).linvel().length()); }
        }
        let moved = (Vec3::from(body(&world, 1).translation()) - pos).length();
        let wanted = world.wanted_sections().len();
        world.step(1.0 / 60.0);
        fastest = fastest.max(body(&world, 2).linvel().length());
        eprintln!("held plane: fastest {fastest:.1} b/s, frame moved {moved:.2}, wanted {wanted}, slowest step {slowest_step:.1} ms");
        assert!(moved < 1.0, "the frame was not held: it moved {moved:.2}");
        assert!(fastest < 50.0, "a held part reached {fastest:.1} b/s while standing still");
        assert!(wanted < 5000, "the held plane asks for {wanted} terrain sections");
        assert!(slowest_step < 20.0, "a step of the held plane took {slowest_step:.1} ms");
    }

    // MechanikaCraft 2026-12-15: a parked plane out of the loaded chunks waited with its kept speed and was woken
    // with it every step, so it never slept and kept the solver at 7-10 ms. waiting must cost nothing and the
    // plane must go on with its speed once the terrain is there
    #[test]
    fn a_giant_waiting_for_terrain_is_out_of_the_solver_and_keeps_its_speed() {
        let mut world = KhysWorld::new();
        world.terrain_y_bounds = Some((-4, 19));
        let pos = Vec3::new(40.0, 120.0, 40.0);
        let mut frame = Vec::new();
        for x in -10..10 { for z in -6..7 { for y in 0..2 { frame.push([x as f32, y as f32, z as f32]); } } }
        let masses = vec![1.0; frame.len()];
        world.spawn_kontraktion_from_offsets(1, frame, &masses, 0, [pos.x, pos.y, pos.z]);
        prop(&mut world, 2, 1, pos, Vec3::new(0.0, 0.5, 7.0), Vec3::Z, 10, 0.0);
        for id in [1i64, 2] { world.process_cmd(PhysicsCmd::SetVelocity { id, v: [20.0, 0.0, 0.0] }); }
        for _ in 0..120 { world.step(1.0 / 60.0); }
        let moved = (Vec3::from(body(&world, 1).translation()) - pos).length();
        let [_, awake, _, _] = world.load_counts();
        assert!(moved < 0.5, "the waiting giant moved {moved:.2}");
        assert_eq!(awake, 0.0, "a giant waiting for terrain is still in the solver");
        for sx in -2..=8 { for sz in -2..=8 { for sy in -4..=19 {
            world.sections.upload([sx, sy, sz], Box::new([0u64; 64]), world.step_count);
        }}}
        world.process_cmd(PhysicsCmd::SetGravityScale { id: 1, scale: 0.0 });
        world.process_cmd(PhysicsCmd::SetGravityScale { id: 2, scale: 0.0 });
        world.step(1.0 / 60.0);
        world.step(1.0 / 60.0);
        let v = body(&world, 1).linvel().x;
        assert!(body(&world, 1).is_dynamic(), "the giant was not let go once its terrain arrived");
        assert!((v - 20.0).abs() < 2.0, "the giant went on at {v:.2} b/s instead of 20");
    }

    // fuselage along +z (nose at +z), wing at z=0, tailplane at z=-4
    fn airframe(world: &mut KhysWorld, pos: Vec3) { airframe_with(world, pos, true) }

    fn airframe_with(world: &mut KhysWorld, pos: Vec3, tail: bool) {
        let mut offsets = Vec::new();
        let mut masses = Vec::new();
        for z in -4..=3 { offsets.push([0.0, 0.0, z as f32]); masses.push(1.0); }
        for x in [-4, -3, -2, -1, 1, 2, 3, 4] { offsets.push([x as f32, 0.0, 0.0]); masses.push(0.3); }
        for x in [-1, 1] { offsets.push([x as f32, 0.0, -4.0]); masses.push(0.3); }
        world.spawn_kontraktion_from_offsets(1, offsets, &masses, 0, [pos.x, pos.y, pos.z]);
        let k = world.kontras.get_mut(&1).unwrap();
        k.aero_mode = AeroMode::Correct;
        for x in -4..=4 { k.aero.push(plate(Vec3::new(x as f32, 0.0, 0.0), Vec3::Y)); }
        if tail { for x in -1..=1 { k.aero.push(plate(Vec3::new(x as f32, 0.0, -4.0), Vec3::Y)); } }
    }

    fn body(world: &KhysWorld, id: i64) -> &RigidBody { world.bodies.get(world.kontras[&id].body).unwrap() }

    // Counter-rotation needs explicitly mirrored blades, fixed before either motor runs.
    #[test]
    fn explicit_blade_pitch_rejects_invalid_hands_and_survives_motor_retuning() {
        let mut world = KhysWorld::new();
        let pos = Vec3::new(0.0, 150.0, 0.0);
        world.spawn_kontraktion_from_offsets(1, vec![[0.0; 3]], &[100.0], 0, pos.to_array());
        prop(&mut world, 2, 1, pos, Vec3::Z, Vec3::Z, 10, 60.0);
        world.process_cmd(PhysicsCmd::JointSetBladeHandedness { joint_id: 10, hand: -1.0 });
        for hand in [0.0, 3.0, 0.5, f32::NAN, f32::INFINITY] { // 2.0 means water blades now (blade_medium)
            world.process_cmd(PhysicsCmd::JointSetBladeHandedness { joint_id: 10, hand });
            assert_eq!(world.joints[&10].hand, -1.0, "invalid pitch erased the selected blade hand");
        }
        for target_vel in [-60.0, 0.0, 60.0] {
            world.process_cmd(PhysicsCmd::JointSetMotor { joint_id: 10, target_vel, max_force: 4000.0 });
            assert_eq!(world.joints[&10].hand, -1.0, "changing motor direction changed blade pitch");
        }
        world.process_cmd(PhysicsCmd::JointSetBladeHandedness { joint_id: 10, hand: 1.0 });
        assert_eq!(world.joints[&10].hand, 1.0);
    }

    #[test]
    fn counter_rotating_props_both_pull_forward() {
        let mut world = KhysWorld::new();
        let pos = Vec3::new(0.0, 150.0, 0.0);
        world.spawn_kontraktion_from_offsets(1, vec![[0.0, 0.0, 0.0], [0.0, 0.0, 1.0], [0.0, 0.0, -1.0]],
            &[1.0, 1.0, 1.0], 0, [pos.x, pos.y, pos.z]);
        prop(&mut world, 2, 1, pos, Vec3::new(-2.0, 0.0, 1.0), Vec3::Z, 10, 60.0);
        prop(&mut world, 3, 1, pos, Vec3::new(2.0, 0.0, 1.0), Vec3::Z, 11, -60.0);
        world.process_cmd(PhysicsCmd::JointSetBladeHandedness { joint_id: 11, hand: -1.0 });
        // a bare stick with props in front and no tail loops soon after, like a real one would
        for _ in 0..12 { world.step(1.0 / 60.0); }
        let b = body(&world, 1);
        let r = b.rotation();
        let nose = Quat::from_xyzw(r.x, r.y, r.z, r.w) * Vec3::Z;
        assert!(b.linvel().z > 15.0, "the pair did not pull forward: {:?}", b.linvel());
        assert!(b.linvel().x.abs() < 1.0 && nose.z > 0.98, "went sideways: vel={:?} nose={nose:?}", b.linvel());
    }

    #[test]
    fn koper_big_prop_probe() {
        let mut world = KhysWorld::new();
        let pos = Vec3::new(0.0, 150.0, 0.0);
        let mut chassis = Vec::new();
        for x in -6..=6 { for z in -5..=4 { chassis.push([x as f32, 0.0, z as f32]); } }
        let masses = vec![1.0; chassis.len()];
        world.spawn_kontraktion_from_offsets(1, chassis, &masses, 0, [pos.x, pos.y, pos.z]);
        for (id, x, vel, joint) in [(4i64, -5.0f32, 88.0f32, 3i64), (5, 6.0, -88.0, 4)] {
            let axis = Vec3::new(0.0, 0.0, -1.0);
            let mut offsets = vec![[0.0, 0.0, 0.0]];
            let mut arms = Vec::new();
            for r in 1..=3 { for a in [Vec3::X, -Vec3::X, Vec3::Y, -Vec3::Y] { let o = a * r as f32 + axis; offsets.push([o.x, o.y, o.z]); arms.push(o); } }
            let centre = pos + Vec3::new(x, 2.0, -6.0);
            let m = vec![0.2; offsets.len()];
            world.spawn_kontraktion_from_offsets(id, offsets, &m, 0, [centre.x, centre.y, centre.z]);
            let k = world.kontras.get_mut(&id).unwrap();
            k.aero_mode = AeroMode::Correct;
            for a in arms { k.aero.push(plate(a, Vec3::Z)); }
            world.process_cmd(PhysicsCmd::CreateRevoluteJoint { joint_id: joint, a: 1, b: id,
                anchor_a: [x, 2.0, -5.5], anchor_b: [0.0, 0.0, 0.5], axis: [0.0, 0.0, -1.0] });
            world.process_cmd(PhysicsCmd::JointSetMotor { joint_id: joint, target_vel: vel, max_force: 20000.0 });
        }
        for i in 0..300 {
            world.step(1.0 / 60.0);
            if i % 60 == 59 {
                let snap = world.build_snapshot();
                let b = body(&world, 1);
                eprintln!("KOPERBIG t={} j3={:?} j4={:?} vel={:?} ang={:?}", (i + 1) / 60, snap.joints.get(&3), snap.joints.get(&4), b.linvel(), b.angvel());
            }
        }
    }

    // the same propeller on the same hull, in air and under water. buoyancy and water drag are off
    // the hull here (a sealed zero volume), only the blades meet the water
    #[test]
    fn a_propeller_under_water_pushes_harder_than_in_air() {
        let run = |wet: bool, mode: AeroMode, spin: f32| {
            let mut world = KhysWorld::new();
            if wet { super::aero_tests::flood(&mut world, 130, 170); }
            let pos = Vec3::new(0.0, 150.0, 0.0);
            world.spawn_kontraktion_from_offsets(1, vec![[0.0; 3]], &[100.0], 0, [pos.x, pos.y, pos.z]);
            prop(&mut world, 2, 1, pos, Vec3::new(0.0, 0.0, 1.0), Vec3::Z, 10, spin);
            // under water it is a boat screw: water blades (blade_medium), in air the plane's air blades
            if wet { world.process_cmd(PhysicsCmd::JointSetBladeHandedness { joint_id: 10, hand: 2.0 }); }
            for s in &mut world.kontras.get_mut(&2).unwrap().aero { s.cl = 0.0; s.propeller = 22.0; }
            let k = world.kontras.get_mut(&2).unwrap();
            k.aero_mode = mode;
            let pieces = std::mem::take(&mut k.aero).into_iter().map(|surface|
                aero_geometry::AeroPiece { surface, size: Vec3::ONE }).collect();
            k.aero = aero_geometry::panels(pieces);
            for id in [1, 2] {
                world.process_cmd(PhysicsCmd::SetGravityScale { id, scale: 0.0 });
                world.process_cmd(PhysicsCmd::SetBuoyancyScale { id, scale: 0.0 });
            }
            for _ in 0..60 { world.step(1.0 / 60.0); }
            body(&world, 1).linvel().z
        };
        for mode in [AeroMode::Correct, AeroMode::Extreme] {
            // the same weak motor aiming for a slow spin: the water loads it harder, so it turns
            // slower than in air and still pushes at least as much
            let (air, water) = (run(false, mode, 8.0), run(true, mode, 8.0));
            assert!(air > 0.0 && water > air * 1.05, "{mode:?}: slow propeller, speed after a second in air {air}, under water {water}");
            // turning fast it cavitates: the push stops growing and never reaches six times the air's
            let (air, water) = (run(false, mode, 60.0), run(true, mode, 60.0));
            assert!(water > 0.5 && water < air * 2.0, "{mode:?}: fast propeller, speed after a second in air {air}, under water {water}");
        }
    }

    // owner 2026-11-16: props flew a plane into a lake and back out. air blades (code +-1) stop pulling
    // under water, water blades (+-2) only pull under water, in every aero mode
    #[test]
    fn blades_pull_only_in_their_own_medium() {
        let run = |wet: bool, mode: AeroMode, code: f32| {
            let mut world = KhysWorld::new();
            if wet { super::aero_tests::flood(&mut world, 130, 170); }
            let pos = Vec3::new(0.0, 150.0, 0.0);
            world.spawn_kontraktion_from_offsets(1, vec![[0.0; 3]], &[100.0], 0, [pos.x, pos.y, pos.z]);
            prop(&mut world, 2, 1, pos, Vec3::new(0.0, 0.0, 1.0), Vec3::Z, 10, 20.0);
            world.process_cmd(PhysicsCmd::JointSetBladeHandedness { joint_id: 10, hand: code });
            for s in &mut world.kontras.get_mut(&2).unwrap().aero { s.cl = 0.0; s.propeller = 22.0; }
            let k = world.kontras.get_mut(&2).unwrap();
            k.aero_mode = mode;
            let pieces = std::mem::take(&mut k.aero).into_iter().map(|surface|
                aero_geometry::AeroPiece { surface, size: Vec3::ONE }).collect();
            k.aero = aero_geometry::panels(pieces);
            for id in [1, 2] {
                world.process_cmd(PhysicsCmd::SetGravityScale { id, scale: 0.0 });
                world.process_cmd(PhysicsCmd::SetBuoyancyScale { id, scale: 0.0 });
            }
            for _ in 0..60 { world.step(1.0 / 60.0); }
            body(&world, 1).linvel().z
        };
        for mode in [AeroMode::Low, AeroMode::Correct, AeroMode::Extreme] {
            let air_in_air = run(false, mode, 1.0);
            let water_in_air = run(false, mode, 2.0);
            assert!(air_in_air > 0.1, "{mode:?}: air blades in air do not pull: {air_in_air}");
            assert!(water_in_air.abs() < air_in_air * 0.05, "{mode:?}: water blades pull in air: {water_in_air} vs {air_in_air}");
            if mode == AeroMode::Low { continue; } // low mode keeps no water model beyond the medium switch
            let water_in_water = run(true, mode, 2.0);
            let air_in_water = run(true, mode, 1.0);
            assert!(water_in_water > 0.1, "{mode:?}: water blades under water do not push: {water_in_water}");
            assert!(air_in_water.abs() < water_in_water * 0.05, "{mode:?}: air blades push under water: {air_in_water} vs {water_in_water}");
        }
    }

    #[test]
    fn dedicated_zero_wing_propeller_produces_axial_thrust() {
        for mode in [AeroMode::Low, AeroMode::Correct, AeroMode::Extreme] {
            let mut world = KhysWorld::new();
            let pos = Vec3::new(0.0, 150.0, 0.0);
            world.spawn_kontraktion_from_offsets(1, vec![[0.0; 3]], &[100.0], 0, [pos.x, pos.y, pos.z]);
            prop(&mut world, 2, 1, pos, Vec3::new(0.0, 0.0, 1.0), Vec3::Z, 10, 60.0);
            for s in &mut world.kontras.get_mut(&2).unwrap().aero { s.cl = 0.0; s.propeller = 22.0; }
            let k = world.kontras.get_mut(&2).unwrap();
            k.aero_mode = mode;
            let pieces = std::mem::take(&mut k.aero).into_iter().map(|surface|
                aero_geometry::AeroPiece { surface, size: Vec3::ONE }).collect();
            k.aero = aero_geometry::panels(pieces);
            for id in [1, 2] { world.process_cmd(PhysicsCmd::SetGravityScale { id, scale: 0.0 }); }
            for _ in 0..120 { world.step(1.0 / 60.0); }
            let v = body(&world, 1).linvel();
            assert!(v.z > 0.05, "dedicated propeller lacks axial thrust in {mode:?}: {v:?}");
        }
    }

    // A fixed bearing bench isolates motor load from airframe trim and translation.
    fn powered_material_bench(mode: AeroMode, mass: f32, coefficient: f32, reverse: bool) -> (f32, f32, f32, f32) {
        let mut world = KhysWorld::new();
        let pos = Vec3::new(0.0, 200.0, 0.0);
        // A heavy stand keeps the assembly safety cap above the measured blade forces.
        world.spawn_kontraktion_from_offsets(1, vec![[0.0; 3]], &[100.0], 0, [pos.x, pos.y, pos.z]);
        prop(&mut world, 2, 1, pos, Vec3::Z, Vec3::Z, 10, 66.67);
        world.set_parked(1, true);
        world.process_cmd(PhysicsCmd::SetGravityScale { id: 2, scale: 0.0 });
        for off in world.kontras[&2].block_offsets.clone() { world.set_block_mass(2, off, mass); }
        let h = world.kontras[&2].body;
        world.bodies.get_mut(h).unwrap().recompute_mass_properties_from_colliders(&world.colliders);
        let k = world.kontras.get_mut(&2).unwrap();
        k.aero_mode = mode;
        for surface in &mut k.aero { surface.cl = 0.0; surface.propeller = coefficient; }
        let pieces = std::mem::take(&mut k.aero).into_iter().map(|surface|
            aero_geometry::AeroPiece { surface, size: Vec3::ONE }).collect();
        k.aero = aero_geometry::panels(pieces);
        let mut force = 0.0;
        let mut spin = 0.0;
        let mut min_spin = f32::INFINITY;
        let mut max_spin = f32::NEG_INFINITY;
        for step in 0..240 {
            world.process_cmd(PhysicsCmd::JointSetMotor {
                joint_id: 10, target_vel: if reverse && step >= 60 { -66.67 } else { 66.67 }, max_force: 2340.0,
            });
            world.step(1.0 / 60.0);
            if step >= 180 {
                world.apply_aero(1.0 / 60.0);
                let b = body(&world, 2);
                force += b.user_force().z;
                spin += b.angvel().z;
                min_spin = min_spin.min(b.angvel().z);
                max_spin = max_spin.max(b.angvel().z);
                let b = world.bodies.get_mut(h).unwrap();
                b.reset_forces(false);
                b.reset_torques(false);
            }
        }
        (force / 60.0, spin / 60.0, min_spin, max_spin)
    }

    // PF-03: once the engine lets go a still-air propeller must run down, not keep its RPM
    #[test]
    fn unpowered_propeller_runs_down_in_still_air() {
        for mode in [AeroMode::Low, AeroMode::Correct, AeroMode::Extreme] {
            let mut world = KhysWorld::new();
            let pos = Vec3::new(0.0, 200.0, 0.0);
            world.spawn_kontraktion_from_offsets(1, vec![[0.0; 3]], &[100.0], 0, [pos.x, pos.y, pos.z]);
            prop(&mut world, 2, 1, pos, Vec3::Z, Vec3::Z, 10, 66.67);
            world.set_parked(1, true);
            world.process_cmd(PhysicsCmd::SetGravityScale { id: 2, scale: 0.0 });
            for off in world.kontras[&2].block_offsets.clone() { world.set_block_mass(2, off, 0.18); }
            let h = world.kontras[&2].body;
            world.bodies.get_mut(h).unwrap().recompute_mass_properties_from_colliders(&world.colliders);
            let k = world.kontras.get_mut(&2).unwrap();
            k.aero_mode = mode;
            for surface in &mut k.aero { surface.cl = 0.0; surface.propeller = 22.0; }
            let pieces = std::mem::take(&mut k.aero).into_iter().map(|surface|
                aero_geometry::AeroPiece { surface, size: Vec3::ONE }).collect();
            k.aero = aero_geometry::panels(pieces);
            world.process_cmd(PhysicsCmd::JointSetMotor { joint_id: 10, target_vel: 66.67, max_force: 2340.0 });
            for _ in 0..180 { world.step(1.0 / 60.0); }
            let powered = body(&world, 2).angvel().z;
            world.process_cmd(PhysicsCmd::JointSetMotor { joint_id: 10, target_vel: 0.0, max_force: 0.0 });
            let mut trace = Vec::new();
            for i in 0..1200 {
                world.step(1.0 / 60.0);
                if i % 120 == 119 { trace.push(body(&world, 2).angvel().z); }
            }
            assert!(powered > 20.0, "{mode:?} bench never spun up: {powered}");
            assert!(trace.windows(2).all(|w| w[1].abs() <= w[0].abs() + 1.0e-4),
                "{mode:?} an unpowered prop gained speed: {trace:?}");
            assert!(trace[4].abs() < powered * 0.05,
                "{mode:?} unpowered prop still turns after 10 s: powered={powered} trace={trace:?}");
        }
    }

    // owner 2026-12-07 (spinplane): two free props side by side, one with mirrored blades, on a frame
    // that turns about its up axis. nothing drives them, so the turning has to die out. OPEN: it keeps
    // going and the total kinetic energy doubles (10.7k -> ~20k). found so far: without the linearly
    // implicit axial rotor step everything dies out in seconds; with it the frame and props flip between
    // two states every tick (frame spin y 7 <-> 2, axial blade load -5000 <-> +1700) and the tumble is fed.
    // a passivity check after that step alone brings it to ~2.7k but breaks the inflow chatter test;
    // capping the slope, capping the sideways drag by the frame's effective mass and reading the spin
    // relative to the frame did not help. ignored until fixed, run it with --ignored
    #[test]
    #[ignore]
    fn free_props_on_a_turning_frame_do_not_keep_it_turning() {
        let mut results = Vec::new();
        for mode in [AeroMode::Correct, AeroMode::Extreme, AeroMode::Low] {
            let mut world = KhysWorld::new();
            let pos = Vec3::new(0.0, 200.0, 0.0);
            let mut frame = Vec::new();
            for x in -3..=3 { frame.push([x as f32, 0.0, 0.0]); }
            world.spawn_kontraktion_from_offsets(1, frame, &[1.0; 7], 0, [pos.x, pos.y, pos.z]);
            world.process_cmd(PhysicsCmd::SetGravityScale { id: 1, scale: 0.0 });
            for (id, x, joint, hand) in [(2i64, -3.5f32, 10i64, -1.0f32), (3, 3.5, 11, 1.0)] {
                prop(&mut world, id, 1, pos, Vec3::new(x, 0.0, 0.5), Vec3::Z, joint, 0.0);
                world.process_cmd(PhysicsCmd::SetGravityScale { id, scale: 0.0 });
                for off in world.kontras[&id].block_offsets.clone() { world.set_block_mass(id, off, 0.18); }
                let h = world.kontras[&id].body;
                world.bodies.get_mut(h).unwrap().recompute_mass_properties_from_colliders(&world.colliders);
                let k = world.kontras.get_mut(&id).unwrap();
                k.aero_mode = mode;
                for surface in &mut k.aero { surface.cl = 0.0; surface.propeller = 22.0; }
                let pieces = std::mem::take(&mut k.aero).into_iter().map(|surface|
                    aero_geometry::AeroPiece { surface, size: Vec3::ONE }).collect();
                k.aero = aero_geometry::panels(pieces);
                world.process_cmd(PhysicsCmd::JointSetMotor { joint_id: joint, target_vel: 0.0, max_force: 0.0 });
                world.process_cmd(PhysicsCmd::JointSetBladeHandedness { joint_id: joint, hand });
            }
            // the frame turning the way it was left when W came off, its props still running
            world.process_cmd(PhysicsCmd::SetAngularVelocity { id: 1, v: [0.0, 12.0, 0.0] });
            world.process_cmd(PhysicsCmd::SetAngularVelocity { id: 2, v: [0.0, 12.0, -60.0] });
            world.process_cmd(PhysicsCmd::SetAngularVelocity { id: 3, v: [0.0, 12.0, -60.0] });
            let mut trace = Vec::new();
            for i in 0..900 {
                world.step(1.0 / 60.0);
                if i % 60 == 59 {
                    let e: f32 = [1, 2, 3].iter().map(|id| body(&world, *id).kinetic_energy()).sum();
                    trace.push((body(&world, 1).angvel().y, body(&world, 2).angvel().z, e));
                }
            }
            eprintln!("{mode:?} yaw/spin trace: {trace:?}");
            results.push((mode, trace));
        }
        for (mode, trace) in results {
            let last = trace.last().unwrap();
            assert!(last.0.abs() < 2.0, "{mode:?} the frame still turns at {} rad/s after 15 s: {trace:?}", last.0);
        }
    }

    // PF-03/PF-04: flying into the air must not wind a prop past what the motor and the inflow allow.
    // the owner's plane rolled at 32 b/s and its prop sat on the 120 rad/s clamp with the engine off
    #[test]
    fn inflow_does_not_wind_a_prop_onto_the_spin_clamp() {
        for mode in [AeroMode::Correct, AeroMode::Extreme, AeroMode::Low] {
        for (target, wind) in [(66.67f32, -32.0f32), (66.67, 32.0), (-66.67, -32.0), (-66.67, 32.0), (0.0, 32.0), (0.0, -32.0)] {
            let mut world = KhysWorld::new();
            let pos = Vec3::new(0.0, 200.0, 0.0);
            world.spawn_kontraktion_from_offsets(1, vec![[0.0; 3]], &[100.0], 0, [pos.x, pos.y, pos.z]);
            prop(&mut world, 2, 1, pos, Vec3::Z, Vec3::Z, 10, target);
            world.set_parked(1, true);
            world.process_cmd(PhysicsCmd::SetGravityScale { id: 2, scale: 0.0 });
            for off in world.kontras[&2].block_offsets.clone() { world.set_block_mass(2, off, 0.18); }
            let h = world.kontras[&2].body;
            world.bodies.get_mut(h).unwrap().recompute_mass_properties_from_colliders(&world.colliders);
            let k = world.kontras.get_mut(&2).unwrap();
            k.aero_mode = mode;
            for surface in &mut k.aero { surface.cl = 0.0; surface.propeller = 22.0; }
            let pieces = std::mem::take(&mut k.aero).into_iter().map(|surface|
                aero_geometry::AeroPiece { surface, size: Vec3::ONE }).collect();
            k.aero = aero_geometry::panels(pieces);
            world.wind = Vec3::Z * wind;
            world.process_cmd(PhysicsCmd::JointSetMotor { joint_id: 10, target_vel: target, max_force: if target == 0.0 { 0.0 } else { 2340.0 } });
            // a prop already turning hard, the way it is when the engine is cut in flight
            world.process_cmd(PhysicsCmd::SetAngularVelocity { id: 2, v: [0.0, 0.0, if target < 0.0 { -60.0 } else { 60.0 }] });
            let mut peak = 0.0f32;
            let (mut low, mut high) = (f32::INFINITY, f32::NEG_INFINITY);
            for i in 0..300 {
                world.step(1.0 / 60.0);
                let spin = body(&world, 2).angvel().z;
                peak = peak.max(spin.abs());
                if i >= 240 { low = low.min(spin); high = high.max(spin); }
            }
            // no motor: an ideal windmill turns at inflow / pitch, give it a third more
            let ceiling = if target == 0.0 { 32.0 / PROP_PITCH * 1.35 } else { target.abs() * 1.02 };
            assert!(peak <= ceiling.max(61.0),
                "{mode:?} target={target} wind={wind}: inflow wound the prop to {peak} rad/s");
            assert!(high - low < 2.0,
                "{mode:?} target={target} wind={wind}: prop speed chatters between {low} and {high}");
        }
        }
    }

    // a prop disk meeting the air at an angle keeps only a small sideways force
    #[test]
    fn prop_normal_force_at_an_angle() {
        for mode in [AeroMode::Correct, AeroMode::Extreme] {
        for deg in [0.0f32, 5.0, 10.0, 20.0] {
            let mut world = KhysWorld::new();
            let pos = Vec3::new(0.0, 200.0, 0.0);
            world.spawn_kontraktion_from_offsets(1, vec![[0.0; 3]], &[100.0], 0, [pos.x, pos.y, pos.z]);
            prop(&mut world, 2, 1, pos, Vec3::Z, Vec3::Z, 10, 50.0);
            world.set_parked(1, true);
            world.process_cmd(PhysicsCmd::SetGravityScale { id: 2, scale: 0.0 });
            let k = world.kontras.get_mut(&2).unwrap();
            k.aero_mode = mode;
            for surface in &mut k.aero { surface.propeller = 22.0; }
            let pieces = std::mem::take(&mut k.aero).into_iter().map(|surface|
                aero_geometry::AeroPiece { surface, size: Vec3::ONE }).collect();
            k.aero = aero_geometry::panels(pieces);
            // flying toward +z (the way it pulls) with the nose 'deg' above the flight path: air from -y too
            let a = deg.to_radians();
            // well below the prop's pitch speed (0.6 x 50 = 30 b/s), where a real prop still pulls
            world.wind = -(Vec3::Z * a.cos() - Vec3::Y * a.sin()) * 18.0;
            world.process_cmd(PhysicsCmd::JointSetMotor { joint_id: 10, target_vel: 50.0, max_force: 2340.0 });
            for _ in 0..120 { world.step(1.0 / 60.0); }
            let h = world.kontras[&2].body;
            { let b = world.bodies.get_mut(h).unwrap(); b.reset_forces(false); b.reset_torques(false); }
            world.apply_aero(1.0 / 60.0);
            let b = body(&world, 2);
            let (thrust, normal) = (b.user_force().z, b.user_force().y);
            assert!(thrust > 100.0, "{mode:?} {deg} deg: prop lost its thrust: {thrust}");
            // the disk's normal force is that of plain block blades, not of the gained ones: with the
            // gain in it was 36% of thrust at 8 degrees, later still 17%, a canard on the nose that
            // outweighed the tail and stood every tractor plane on its tail. this bench gives 0.04 x thrust x
            // angle now, 0.13 with the old square root gain
            assert!(normal.abs() <= thrust * a.max(0.02) * 0.08,
                "{mode:?} {deg} deg: prop disk pushes sideways {normal} against thrust {thrust}");
        }
        }
    }

    // local wind pushes a body without jumping, and a dimension without air pushes nothing
    #[test]
    fn body_wind_eases_in_and_needs_air() {
        for density in [1.0f32, 0.0] {
            let mut world = KhysWorld::new();
            world.spawn_kontraktion_from_offsets(1, vec![[0.0; 3], [1.0, 0.0, 0.0], [0.0, 0.0, 1.0]], &[0.3; 3], 0, [0.0, 200.0, 0.0]);
            world.process_cmd(PhysicsCmd::SetGravityScale { id: 1, scale: 0.0 });
            world.process_cmd(PhysicsCmd::SetAir { density, sea_level: 64.0, scale_height: 180.0, min_density: 0.001 });
            world.process_cmd(PhysicsCmd::SetBodyWind { id: 1, v: [20.0, 0.0, 0.0] });
            world.step(1.0 / 60.0);
            let first = body(&world, 1).linvel().x;
            for _ in 0..120 { world.step(1.0 / 60.0); }
            let later = body(&world, 1).linvel().x;
            if density > 0.0 {
                assert!(later > 0.5 && later < 20.0, "wind did not carry the body: {later}");
                assert!(first < later * 0.2, "wind landed as a step instead of easing in: first={first} later={later}");
            } else {
                assert!(later.abs() < 1.0e-3, "airless dimension still blew the body along: {later}");
            }
            // handing the body back to the world wind (zero here) stops pushing it
            world.process_cmd(PhysicsCmd::SetBodyWind { id: 1, v: [f32::NAN; 3] });
            assert!(world.kontras[&1].wind_target.is_none());
        }
    }

    // the prop's drag reaches a free airframe through its motor; prop_reaction keeps that share of it
    #[test]
    fn prop_reaction_scales_the_airframe_roll() {
        let mut rolls = Vec::new();
        for share in [1.0f32, 0.25] {
            let mut world = KhysWorld::new();
            let pos = Vec3::new(0.0, 200.0, 0.0);
            // an airframe-like hull: much more roll inertia than the prop
            world.spawn_kontraktion_from_offsets(1, vec![[-4.0, 0.0, 0.0], [-2.0, 0.0, 0.0], [0.0; 3], [2.0, 0.0, 0.0], [4.0, 0.0, 0.0]],
                &[20.0; 5], 0, [pos.x, pos.y, pos.z]);
            prop(&mut world, 2, 1, pos, Vec3::Z, Vec3::Z, 10, 60.0);
            for id in [1, 2] { world.process_cmd(PhysicsCmd::SetGravityScale { id, scale: 0.0 }); }
            // the hull may only roll about the prop axis: a tailless stick with a tractor prop flies
            // off and tumbles, which is real but not what this measures
            world.process_cmd(PhysicsCmd::CreateRevoluteJoint { joint_id: 11, a: 1, b: 0,
                anchor_a: [0.0; 3], anchor_b: [pos.x, pos.y, pos.z], axis: [0.0, 0.0, 1.0] });
            let k = world.kontras.get_mut(&2).unwrap();
            for surface in &mut k.aero { surface.cl = 0.0; surface.propeller = 22.0; }
            let pieces = std::mem::take(&mut k.aero).into_iter().map(|surface|
                aero_geometry::AeroPiece { surface, size: Vec3::ONE }).collect();
            k.aero = aero_geometry::panels(pieces);
            world.process_cmd(PhysicsCmd::SetPropReaction(share));
            world.process_cmd(PhysicsCmd::JointSetMotor { joint_id: 10, target_vel: 60.0, max_force: 2340.0 });
            for _ in 0..120 { world.step(1.0 / 60.0); }
            let hull = body(&world, 1).angvel().z;
            rolls.push(hull);
            let relative = body(&world, 2).angvel().z - hull;
            assert!(relative > 10.0, "share {share}: the prop did not spin up: {relative}");
        }
        assert!(rolls[0] < -0.5, "the motor reaction did not roll the airframe: {rolls:?}");
        assert!(rolls[1].abs() < rolls[0].abs() * 0.5 && rolls[1] < 0.0,
            "prop_reaction 0.25 did not take most of the roll away: {rolls:?}");
    }

    // a wing surface swung past stall is a flat plate: no more lift than drag at 45 degrees
    #[test]
    fn stalled_wing_panel_is_a_flat_plate() {
        let a = 45f32.to_radians();
        let normal = Vec3::new(a.sin(), a.cos(), 0.0);
        let air = Vec3::new(-30.0, 0.0, 0.0); // flying toward +x
        let f = KhysWorld::aero_panel_force(air, normal, 1.0, 0.35, 4.392, 0.08, 4.0, false, None, 0.0, 1.0, 0.06, 0.0);
        let dir = air.normalize();
        let drag = -f.dot(dir);
        let lift = (f + dir * drag).length();
        assert!(drag > 0.0 && lift <= drag * 1.15, "stalled panel at 45 deg: lift {lift} drag {drag}");
        // below stall the wing keeps its polar
        let b = 5f32.to_radians();
        let g = KhysWorld::aero_panel_force(air, Vec3::new(b.sin(), b.cos(), 0.0), 1.0, 0.35, 4.392, 0.08, 4.0, false, None, 0.0, 1.0, 0.06, 0.0);
        let d2 = -g.dot(dir);
        let l2 = (g + dir * d2).length();
        assert!(l2 > d2 * 3.0, "attached wing lost its lift: lift {l2} drag {d2}");
    }

    // a tailplane put on its own bearing (an elevator) is still a tail: same lift as welded to the hull
    #[test]
    fn a_tail_on_a_bearing_flies_like_a_welded_tail() {
        for mode in [AeroMode::Correct, AeroMode::Extreme] {
            let mut lifts = Vec::new();
            for jointed in [false, true] {
                let mut world = KhysWorld::new();
                let pos = Vec3::new(0.0, 200.0, 0.0);
                let hull: Vec<[f32; 3]> = (-3..=3).map(|z| [0.0, 0.0, z as f32]).collect();
                world.spawn_kontraktion_from_offsets(1, hull, &[5.0; 7], 0, [pos.x, pos.y, pos.z]);
                let tail_at = Vec3::new(0.0, 0.0, -6.0);
                if jointed {
                    world.spawn_kontraktion_from_offsets(2, vec![[0.0; 3]], &[0.3], 0, [pos.x, pos.y, pos.z + tail_at.z]);
                    world.kontras.get_mut(&2).unwrap().aero.push(plate(Vec3::ZERO, Vec3::Y));
                    world.process_cmd(PhysicsCmd::CreateRevoluteJoint { joint_id: 9, a: 1, b: 2,
                        anchor_a: [0.0, 0.0, -5.5], anchor_b: [0.0, 0.0, 0.5], axis: [1.0, 0.0, 0.0] });
                } else {
                    world.kontras.get_mut(&1).unwrap().aero.push(plate(tail_at, Vec3::Y));
                }
                for k in world.kontras.values_mut() { k.aero_mode = mode; }
                let ids: Vec<i64> = world.kontras.keys().copied().collect();
                for id in &ids {
                    world.process_cmd(PhysicsCmd::SetGravityScale { id: *id, scale: 0.0 });
                    let h = world.kontras[id].body;
                    world.bodies.get_mut(h).unwrap().set_linvel(Vec3::new(0.0, -2.0, 30.0), true);
                }
                world.apply_aero(1.0 / 60.0);
                let lift: f32 = ids.iter().map(|id| world.bodies.get(world.kontras[id].body).unwrap().user_force().y).sum();
                lifts.push(lift);
            }
            assert!((lifts[0] - lifts[1]).abs() <= lifts[0].abs() * 0.1 + 1.0,
                "{mode:?}: a tail on a bearing lifts {} but welded {}", lifts[1], lifts[0]);
        }
    }

    #[test]
    fn reversing_a_powered_propeller_reverses_sustained_thrust() {
        for mode in [AeroMode::Low, AeroMode::Correct, AeroMode::Extreme] {
            let forward = powered_material_bench(mode, 0.18, 22.0, false);
            let reverse = powered_material_bench(mode, 0.18, 22.0, true);
            assert!(forward.0 > 1.0 && forward.1 > 5.0, "{mode:?} forward bench: {forward:?}");
            assert!(reverse.0 < -1.0 && reverse.1 < -5.0,
                "{mode:?} reversed motor still pushes forward: forward={forward:?} reverse={reverse:?}");
        }
    }

    #[test]
    fn magic_propeller_has_more_sustained_thrust_on_the_same_engine() {
        for mode in [AeroMode::Low, AeroMode::Correct, AeroMode::Extreme] {
            let ordinary = powered_material_bench(mode, 0.18, 22.0, false);
            let magic = powered_material_bench(mode, 0.06, 44.0, false);
            eprintln!("MATERIAL_BENCH {mode:?} ordinary={ordinary:?} magic={magic:?}");
            assert!(magic.0 > ordinary.0 * 1.25 && magic.1.abs() > ordinary.1.abs() * 0.75,
                "{mode:?} magic propeller loses its advantage under motor load: ordinary={ordinary:?} magic={magic:?}");
            assert!(magic.2 > 10.0 && magic.3 < 83.0,
                "{mode:?} magic rotor stalls or overshoots under steady motor load: {magic:?}");
        }
    }

    #[test]
    fn velocity_motor_supports_its_torque_budget_on_light_rotors() {
        for mass in [0.06, 0.18] {
            let mut world = KhysWorld::new();
            let pos = Vec3::new(0.0, 200.0, 0.0);
            world.spawn_kontraktion_from_offsets(1, vec![[0.0; 3]], &[100.0], 0, [pos.x, pos.y, pos.z]);
            prop(&mut world, 2, 1, pos, Vec3::Z, Vec3::Z, 10, 20.0);
            world.set_parked(1, true);
            world.atmosphere_scale = 0.0;
            world.process_cmd(PhysicsCmd::SetGravityScale { id: 2, scale: 0.0 });
            for off in world.kontras[&2].block_offsets.clone() { world.set_block_mass(2, off, mass); }
            let h = world.kontras[&2].body;
            world.bodies.get_mut(h).unwrap().recompute_mass_properties_from_colliders(&world.colliders);
            world.process_cmd(PhysicsCmd::JointSetMotor { joint_id: 10, target_vel: 20.0, max_force: 100.0 });
            for _ in 0..180 {
                world.bodies.get_mut(h).unwrap().add_torque(Vec3::NEG_Z * 50.0, true);
                world.step(1.0 / 60.0);
            }
            let spin = body(&world, 2).angvel().z;
            assert!((spin - 19.5).abs() < 0.1,
                "mass={mass} motor fails to supply a 50 Nm load within its 100 Nm budget: spin={spin}");
        }
    }

    fn instantaneous_rotor_wrench(world_anchor: bool, model: MotorModel, powered: bool) -> (Vec3, Vec3) {
        let mut world = KhysWorld::new();
        let pos = Vec3::new(0.0, 200.0, 0.0);
        world.spawn_kontraktion_from_offsets(1, vec![[0.0; 3]], &[100.0], 0, [pos.x, pos.y, pos.z]);
        prop(&mut world, 2, 1, pos, Vec3::Z, Vec3::Z, 10, 60.0);
        world.set_parked(1, true);
        if world_anchor {
            world.destroy_joint(10);
            world.process_cmd(PhysicsCmd::CreateRevoluteJoint {
                joint_id: 10, a: 2, b: 0, anchor_a: [0.0; 3],
                anchor_b: [0.0, 200.0, 2.0], axis: [0.0, 0.0, 1.0],
            });
        }
        world.atmosphere_scale = 0.001;
        let k = world.kontras.get_mut(&2).unwrap();
        for s in &mut k.aero { s.cl = 0.0; s.propeller = 22.0; }
        let pieces = std::mem::take(&mut k.aero).into_iter().map(|surface|
            aero_geometry::AeroPiece { surface, size: Vec3::ONE }).collect();
        k.aero = aero_geometry::panels(pieces);
        world.process_cmd(PhysicsCmd::JointSetMotor {
            joint_id: 10, target_vel: if world_anchor { -60.0 } else { 60.0 },
            max_force: if powered { 100.0 } else { 0.0 },
        });
        let handle = world.joints[&10].handle;
        world.impulse_joints.get_mut(handle, true).unwrap().data.set_motor_model(JointAxis::AngX, model);
        world.process_cmd(PhysicsCmd::SetAngularVelocity { id: 2, v: [0.0, 0.0, 80.0] });
        world.apply_aero(1.0 / 60.0);
        let b = body(&world, 2);
        (b.user_force(), b.user_torque())
    }

    #[test]
    fn world_anchored_rotor_uses_the_fixed_endpoint_motor_frame() {
        let parent = instantaneous_rotor_wrench(false, MotorModel::ForceBased, true);
        let fixed = instantaneous_rotor_wrench(true, MotorModel::ForceBased, true);
        assert!((parent.0 - fixed.0).length() < 1.0e-4 && (parent.1 - fixed.1).length() < 1.0e-4,
            "equivalent fixed bearings disagree while braking an overspeed rotor: parent={parent:?} world={fixed:?}");
    }

    #[test]
    fn acceleration_motor_is_not_interpreted_as_a_force_motor_in_aero_load() {
        let unsupported = instantaneous_rotor_wrench(false, MotorModel::AccelerationBased, true);
        let coast = instantaneous_rotor_wrench(false, MotorModel::AccelerationBased, false);
        assert!((unsupported.0 - coast.0).length() < 1.0e-4 && (unsupported.1 - coast.1).length() < 1.0e-4,
            "acceleration damping was incorrectly treated as a torque coefficient: motor={unsupported:?} coast={coast:?}");
    }

    #[test]
    fn a_stationary_wing_on_a_bearing_keeps_its_aerodynamic_moment() {
        for mode in [AeroMode::Correct, AeroMode::Extreme] {
            let mut wrenches = Vec::new();
            for mounted in [false, true] {
                let mut world = KhysWorld::new();
                world.spawn_kontraktion_from_offsets(1, vec![[0.0; 3]], &[100.0], 0, [0.0, 200.0, 0.0]);
                world.spawn_kontraktion_from_offsets(2,
                    vec![[0.0, 0.0, -1.0], [0.0; 3], [0.0, 0.0, 1.0]],
                    &[0.3; 3], 0, [2.0, 200.0, 0.0]);
                world.set_parked(1, true);
                let k = world.kontras.get_mut(&2).unwrap();
                k.aero_mode = mode;
                k.aero.push(plate(Vec3::Z, Vec3::Y));
                if mounted {
                    world.process_cmd(PhysicsCmd::CreateRevoluteJoint {
                        joint_id: 10, a: 1, b: 2, anchor_a: [2.0, 0.0, 0.0],
                        anchor_b: [0.0; 3], axis: [1.0, 0.0, 0.0],
                    });
                }
                world.process_cmd(PhysicsCmd::SetVelocity { id: 2, v: [0.0, 0.0, 8.0] });
                world.apply_aero(1.0 / 60.0);
                let b = body(&world, 2);
                wrenches.push((b.user_force(), b.user_torque()));
            }
            assert!(wrenches[0].1.length() > 0.1, "{mode:?} asymmetric wing has no aerodynamic moment");
            assert!((wrenches[0].0 - wrenches[1].0).length() < 1.0e-4
                && (wrenches[0].1 - wrenches[1].1).length() < 1.0e-4,
                "{mode:?} adding a bearing discarded the stationary wing's moment: {wrenches:?}");
        }
    }

    #[test]
    fn aerodynamic_wrench_is_independent_of_the_body_coordinate_origin() {
        for mode in [AeroMode::Correct, AeroMode::Extreme] {
            let mut wrenches = Vec::new();
            for shift in [Vec3::ZERO, Vec3::new(4.0, 0.0, 0.0)] {
                let mut world = KhysWorld::new();
                let offsets = [Vec3::ZERO, Vec3::Z * 2.0].map(|off| (off + shift).to_array());
                world.spawn_kontraktion_from_offsets(1, offsets.into(), &[9.0, 1.0], 0,
                    (Vec3::new(0.0, 200.0, 0.0) - shift).to_array());
                let k = world.kontras.get_mut(&1).unwrap();
                k.aero_mode = mode;
                k.aero.push(plate(Vec3::Z + shift, Vec3::Y));
                world.process_cmd(PhysicsCmd::SetVelocity { id: 1, v: [0.0, 0.0, 8.0] });
                world.process_cmd(PhysicsCmd::SetAngularVelocity { id: 1, v: [0.1, 0.2, 0.3] });
                world.apply_aero(1.0 / 60.0);
                let b = body(&world, 1);
                wrenches.push((b.user_force(), b.user_torque()));
            }
            assert!((wrenches[0].0 - wrenches[1].0).length() < 1.0e-4
                && (wrenches[0].1 - wrenches[1].1).length() < 1.0e-4,
                "{mode:?} shifting only local coordinates changed the physical aero wrench: {wrenches:?}");
        }
    }

    #[test]
    fn propeller_pitch_radius_stays_on_the_bearing_when_ballast_moves_the_com() {
        let mut thrust = Vec::new();
        for ballast_x in [0.0, 1.0] {
            let mut world = KhysWorld::new();
            let pos = Vec3::new(0.0, 200.0, 0.0);
            world.spawn_kontraktion_from_offsets(1, vec![[0.0; 3]], &[100.0], 0, pos.to_array());
            prop(&mut world, 2, 1, pos, Vec3::Z, Vec3::Z, 10, 20.0);
            world.set_parked(1, true);
            world.process_cmd(PhysicsCmd::AddBlock { id: 2, offset: [ballast_x, 0.0, 2.0], mass: 100.0 });
            let handle = world.kontras[&2].body;
            let b = world.bodies.get_mut(handle).unwrap();
            b.recompute_mass_properties_from_colliders(&world.colliders);
            let omega = Vec3::Z * 20.0;
            b.set_angvel(omega, true);
            b.set_linvel(omega.cross(b.local_center_of_mass()), true);
            world.apply_aero(1.0e-9);
            thrust.push(body(&world, 2).user_force().z);
        }
        assert!(thrust[0] > 1.0 && (thrust[0] - thrust[1]).abs() < 1.0e-3,
            "moving non-aerodynamic ballast changed blade pitch at the same actual panel velocities: {thrust:?}");
    }

    #[test]
    fn explicit_propeller_coefficients_order_real_axial_acceleration() {
        for mode in [AeroMode::Low, AeroMode::Correct, AeroMode::Extreme] {
            let mut speeds = Vec::new();
            for coefficient in [2.0, 2.64, 4.0, 8.0, 22.0, 44.0] {
                let mut world = KhysWorld::new();
                let pos = Vec3::new(0.0,150.0,0.0);
                world.spawn_kontraktion_from_offsets(1,vec![[0.0;3]],&[100.0],0,[pos.x,pos.y,pos.z]);
                prop(&mut world,2,1,pos,Vec3::new(0.0,0.0,1.0),Vec3::Z,10,60.0);
                for id in [1,2] { world.process_cmd(PhysicsCmd::SetGravityScale { id, scale:0.0 }); }
                world.process_cmd(PhysicsCmd::SetAngularVelocity { id:2, v:[0.0,0.0,60.0] });
                let k=world.kontras.get_mut(&2).unwrap(); k.aero_mode=mode;
                for s in &mut k.aero { s.cl=0.0; s.propeller=coefficient; }
                let pieces = std::mem::take(&mut k.aero).into_iter().map(|surface|
                    aero_geometry::AeroPiece { surface, size: Vec3::ONE }).collect();
                k.aero = aero_geometry::panels(pieces);
                world.step(1.0/60.0);
                speeds.push(body(&world,1).linvel().z);
            }
            assert!(speeds.windows(2).all(|w| w[1]>w[0]), "{mode:?} propeller speeds {speeds:?}");
        }
    }

    #[test]
    fn contiguous_full_cube_strip_pulls_along_its_bearing_axis() {
        for mode in [AeroMode::Low, AeroMode::Correct, AeroMode::Extreme] {
            let mut world=KhysWorld::new(); let pos=Vec3::new(0.0,150.0,0.0);
            world.spawn_kontraktion_from_offsets(1,vec![[0.0;3]],&[100.0],0,[pos.x,pos.y,pos.z]);
            prop(&mut world,2,1,pos,Vec3::new(0.0,0.0,1.0),Vec3::Z,10,60.0);
            for id in [1,2] { world.process_cmd(PhysicsCmd::SetGravityScale {id,scale:0.0}); }
            let k=world.kontras.get_mut(&2).unwrap(); k.aero_mode=mode;
            let pieces=[-1.5,-0.5,0.5,1.5].map(|x| {
                let mut surface=plate(Vec3::new(x,0.0,0.0),Vec3::Z);
                surface.cl=0.0; surface.propeller=22.0;
                aero_geometry::AeroPiece { surface, size:Vec3::ONE }
            });
            k.aero=aero_geometry::panels(pieces.into());
            for _ in 0..120 { world.step(1.0/60.0); }
            let speed=body(&world,1).linvel().z;
            assert!(speed>0.05,"{mode:?} contiguous fullcube blade did not pull: {speed}");
        }
    }

    #[test]
    fn strong_light_rotor_drag_cannot_reverse_angular_momentum_in_one_step() {
        for mode in [AeroMode::Low, AeroMode::Correct, AeroMode::Extreme] {
            for coefficient in [22.0, 44.0] {
                let mut world = KhysWorld::new();
                let pos = Vec3::new(0.0, 150.0, 0.0);
                world.spawn_kontraktion_from_offsets(1, vec![[0.0; 3]], &[100.0], 0, [pos.x, pos.y, pos.z]);
                prop(&mut world, 2, 1, pos, Vec3::Z, Vec3::Z, 10, 60.0);
                world.process_cmd(PhysicsCmd::JointSetMotor { joint_id: 10, target_vel: 0.0, max_force: 0.0 });
                let offsets = world.kontras[&2].block_offsets.clone();
                for off in offsets { world.set_block_mass(2, off, 0.06); }
                let h = world.kontras[&2].body;
                world.bodies.get_mut(h).unwrap().recompute_mass_properties_from_colliders(&world.colliders);
                world.process_cmd(PhysicsCmd::SetAngularVelocity { id: 2, v: [0.0, 0.0, 60.0] });
                let k = world.kontras.get_mut(&2).unwrap();
                k.aero_mode = mode;
                for surface in &mut k.aero { surface.cl = 0.0; surface.propeller = coefficient; }
                let pieces = std::mem::take(&mut k.aero).into_iter().map(|surface|
                    aero_geometry::AeroPiece { surface, size: Vec3::ONE }).collect();
                k.aero = aero_geometry::panels(pieces);
                let dt = 1.0 / 60.0;
                world.apply_aero(dt);
                let b = body(&world, 2);
                let predicted = b.angvel() + b.mass_properties().effective_world_inv_inertia * b.user_torque() * dt;
                assert!(predicted.z >= 0.0, "{mode:?} coefficient={coefficient} aerodynamic drag reverses the rotor: {predicted:?}");
            }
        }
    }

    #[test]
    fn centered_single_block_rotor_produces_thrust() {
        for mode in [AeroMode::Low, AeroMode::Correct, AeroMode::Extreme] {
            let mut speeds = Vec::new();
            for size in [1.0, 0.5, 0.25] {
                let mut world = KhysWorld::new();
                let pos = Vec3::new(0.0, 150.0, 0.0);
                world.spawn_kontraktion_from_offsets(1, vec![[0.0; 3]], &[100.0], 0, [pos.x, pos.y, pos.z]);
                prop(&mut world, 2, 1, pos, Vec3::new(0.0, 0.0, 1.0), Vec3::Z, 10, 60.0);
                for id in [1, 2] { world.process_cmd(PhysicsCmd::SetGravityScale { id, scale: 0.0 }); }
                world.process_cmd(PhysicsCmd::SetAngularVelocity { id: 2, v: [0.0, 0.0, 60.0] });
                let mut surface = plate(Vec3::ZERO, Vec3::ZERO);
                surface.cl = 0.0; surface.propeller = 22.0;
                let k = world.kontras.get_mut(&2).unwrap();
                k.aero_mode = mode;
                k.aero = aero_geometry::panels(vec![aero_geometry::AeroPiece { surface, size: Vec3::splat(size) }]);
                world.step(1.0 / 60.0);
                let speed = body(&world, 1).linvel().z;
                assert!(speed > 0.000001, "{mode:?} centered {size} block rotor has no thrust: {speed}");
                speeds.push(speed);
            }
            assert!(speeds.windows(2).all(|v| v[0] > v[1]), "{mode:?} micro blade forces: {speeds:?}");
        }
    }

    #[test]
    fn rotor_force_is_invariant_under_identical_slab_subdivision() {
        for mode in [AeroMode::Low,AeroMode::Correct,AeroMode::Extreme] {
            let mut speeds=Vec::new();
            for cell in [1.0_f32,0.5,0.25] {
                let mut world=KhysWorld::new(); let pos=Vec3::new(0.0,150.0,0.0);
                world.spawn_kontraktion_from_offsets(1,vec![[0.0;3]],&[100.0],0,[pos.x,pos.y,pos.z]);
                prop(&mut world,2,1,pos,Vec3::new(0.0,0.0,1.0),Vec3::Z,10,60.0);
                for id in [1,2] { world.process_cmd(PhysicsCmd::SetGravityScale {id,scale:0.0}); }
                world.process_cmd(PhysicsCmd::SetAngularVelocity {id:2,v:[0.0,0.0,60.0]});
                let mut pieces=Vec::new();
                for x in 0..(8.0/cell) as i32 { for y in 0..(1.0/cell) as i32 { for z in 0..(2.0/cell) as i32 {
                    let mut surface=plate(Vec3::new((x as f32+0.5)*cell-4.0,
                        (y as f32+0.5)*cell-0.5,(z as f32+0.5)*cell-1.0),Vec3::ZERO);
                    surface.cl=0.0; surface.propeller=22.0; surface.chunky=false; surface.area=cell*cell;
                    pieces.push(aero_geometry::AeroPiece {surface,size:Vec3::splat(cell)});
                }}}
                let k=world.kontras.get_mut(&2).unwrap(); k.aero_mode=mode;
                k.aero=aero_geometry::panels(pieces);
                world.step(1.0/60.0);
                speeds.push(body(&world,1).linvel().z);
            }
            assert!(speeds[0]>0.05,"{mode:?} solid slab did not pull: {speeds:?}");
            assert!(speeds.iter().all(|v| (v-speeds[0]).abs()<1.0e-4),
                "{mode:?} same slab changes thrust with subdivision: {speeds:?}");
        }
    }

    // Full cubes also reverse their axial thrust when the motor reverses.
    #[test]
    fn a_prop_of_full_blocks_pulls_along_its_axle() {
        for vel in [88.0f32, -88.0] {
            let mut world = KhysWorld::new();
            let pos = Vec3::new(0.0, 150.0, 0.0);
            world.spawn_kontraktion_from_offsets(1, vec![[0.0, 0.0, 0.0], [0.0, 0.0, 1.0], [0.0, 0.0, -1.0]],
                &[3.0, 3.0, 3.0], 0, [pos.x, pos.y, pos.z]);
            prop(&mut world, 2, 1, pos, Vec3::new(0.0, 0.0, 1.0), Vec3::Z, 10, vel);
            for s in world.kontras.get_mut(&2).unwrap().aero.iter_mut() { s.chunky = true; s.normal = Vec3::Y; }
            for _ in 0..30 { world.step(1.0 / 60.0); }
            let spin = world.build_snapshot().joints[&10][1];
            let v = body(&world, 1).linvel();
            assert!(spin.abs() > 60.0, "cube prop could not spin up: {spin}");
            assert!(v.z * vel.signum() > 3.0, "cube prop spun {vel} has wrong axial thrust: {v:?}");
        }
    }

    // the same prop under extreme aero. the rotor rules lived only in correct mode, so under extreme
    // (what koper plays on) a prop of full blocks was a stack of plates facing up: no pull
    #[test]
    fn a_prop_of_full_blocks_pulls_in_extreme_mode_too() {
        for vel in [88.0f32, -88.0] {
            let mut world = KhysWorld::new();
            let pos = Vec3::new(0.0, 150.0, 0.0);
            world.spawn_kontraktion_from_offsets(1, vec![[0.0, 0.0, 0.0], [0.0, 0.0, 1.0], [0.0, 0.0, -1.0]],
                &[3.0, 3.0, 3.0], 0, [pos.x, pos.y, pos.z]);
            prop(&mut world, 2, 1, pos, Vec3::new(0.0, 0.0, 1.0), Vec3::Z, 10, vel);
            for s in world.kontras.get_mut(&2).unwrap().aero.iter_mut() { s.chunky = true; s.normal = Vec3::Y; }
            for id in [1, 2] { world.process_cmd(PhysicsCmd::SetAeroMode { id, mode: AeroMode::Extreme }); }
            for _ in 0..30 { world.step(1.0 / 60.0); }
            let spin = world.build_snapshot().joints[&10][1];
            let v = body(&world, 1).linvel();
            assert!(spin.abs() > 60.0, "cube prop could not spin up under extreme: {spin}");
            assert!(v.z * vel.signum() > 3.0, "cube prop spun {vel} has wrong axial thrust under extreme: {v:?}");
        }
    }

    // a plain block plane: wing on the centre, flat tailplane and a fin at the back, two counter
    // props. it has to keep flying level on its own, not dive, loop or tumble
    #[test]
    fn a_block_plane_with_a_tail_flies_level() {
        let mut world = KhysWorld::new();
        let pos = Vec3::new(0.0, 150.0, 0.0);
        airframe(&mut world, pos);
        // Nose engine ballast trims the real center of mass against the wing and tail moments.
        world.set_block_mass(1, [0.0, 0.0, 3.0], 3.0);
        world.kontras.get_mut(&1).unwrap().aero.push(plate(Vec3::new(0.0, 1.0, -4.0), Vec3::X));
        prop(&mut world, 2, 1, pos, Vec3::new(-2.0, 0.0, 1.0), Vec3::Z, 10, 60.0);
        prop(&mut world, 3, 1, pos, Vec3::new(2.0, 0.0, 1.0), Vec3::Z, 11, -60.0);
        world.process_cmd(PhysicsCmd::JointSetBladeHandedness { joint_id: 11, hand: -1.0 });
        let h = world.kontras[&1].body;
        world.bodies.get_mut(h).unwrap().set_linvel(Vec3::new(0.0, 0.0, 20.0), true);
        for i in 0..600 {
            world.step(1.0 / 60.0);
            let b = body(&world, 1);
            let r = b.rotation();
            let nose = Quat::from_xyzw(r.x, r.y, r.z, r.w) * Vec3::Z;
            assert!(nose.z > 0.9, "lost its heading or flipped at step {i}: nose={nose:?}");
            assert!((b.translation().y - 150.0).abs() < 12.0, "could not hold height at step {i}: {:?}", b.translation());
        }
        assert!(body(&world, 1).linvel().z > 25.0, "props could not get it to flying speed");
    }
}

#[cfg(test)]
mod flight_tests {
    use super::*;
    fn rocket() -> KhysWorld {
        let mut w=KhysWorld::new(); w.set_gravity(0.0,0.0,0.0); w.fast_flight=Some(10000.0);
        w.spawn_kontraktion_from_offsets(1,vec![[0.0,0.0,0.0]],&[1.0],0,[8.0,8.0,8.0]);
        w.set_velocity(1,[1000.0,0.0,0.0]); w
    }
    #[test] fn first_step_wide_hull_waits_for_its_whole_corridor() {
        let mut w=rocket();
        w.spawn_kontraktion_from_offsets(2,vec![[0.0,0.0,0.0],[40.0,0.0,0.0]],&[1.0,1.0],0,[8.0,8.0,8.0]);
        w.set_velocity(2,[1000.0,0.0,0.0]);
        for x in 0..=2 {for y in 0..=1 {for z in 0..=1 {w.sections.upload([x,y,z],Box::new([0;64]),0);}}}
        let h=w.kontras[&2].body; w.step(1.0/60.0);
        assert!((w.bodies[h].translation().x-8.0).abs()<0.01,"wide hull entered unknown sections on its first step");
    }
    #[test] fn fast_flight_waits_for_unknown_terrain_without_losing_velocity() {
        let mut w=rocket(); let h=w.kontras[&1].body; w.step(1.0/60.0);
        assert!((w.bodies[h].translation().x-8.0).abs()<0.01);
        assert!(w.bodies[h].linvel().x>900.0); assert!(!w.sections.missing.is_empty());
    }
    #[test] fn fast_flight_advances_after_empty_sections_arrive() {
        let mut w=rocket(); let h=w.kontras[&1].body;
        for x in -1..=8 {for y in -1..=2 {for z in -1..=2 {w.sections.upload([x,y,z],Box::new([0;64]),0);}}}
        w.step(1.0/60.0); assert!(w.bodies[h].translation().x>20.0);
    }
    #[test] fn fast_flight_ccd_stops_at_a_thin_wall() {
        let mut w=rocket(); let h=w.kontras[&1].body;
        for x in -1..=8 {for y in -1..=2 {for z in -1..=2 {
            let mut bits=Box::new([0u64;64]);
            if x==1 && y==0 && z==0 {let i=(8*16+8)*16; bits[i>>6]|=1u64<<(i&63);}
            w.sections.upload([x,y,z],bits,0);
        }}}
        w.step(1.0/60.0); assert!(w.bodies[h].translation().x<16.0,"rocket crossed a one-block wall");
    }
    #[test] fn space_above_build_range_needs_no_empty_chunk_uploads() {
        let mut w=rocket(); w.terrain_y_bounds=Some((0,1));
        let h=w.kontras[&1].body;
        w.bodies.get_mut(h).unwrap().set_translation(Vec3::new(8.0,1000.0,8.0),true);
        w.step(1.0/60.0);assert!(w.bodies[h].translation().x>20.0);
        assert!(w.sections.missing.is_empty());
    }
    #[test] fn vacuum_preserves_linear_and_angular_momentum() {
        let mut w=rocket(); w.process_cmd(PhysicsCmd::SetAtmosphere{drag:0.0});
        w.process_cmd(PhysicsCmd::SetAeroMode{id:1,mode:AeroMode::Correct});
        w.terrain_y_bounds=Some((0,1));
        let h=w.kontras[&1].body;
        w.bodies.get_mut(h).unwrap().set_translation(Vec3::new(8.0,1000.0,8.0),true);
        w.bodies.get_mut(h).unwrap().set_angvel(Vec3::new(0.0,2.0,0.0),true);
        for _ in 0..60 {w.step(1.0/60.0);}
        assert!((w.bodies[h].linvel().x-1000.0).abs()<0.01);
        assert!((w.bodies[h].angvel().y-2.0).abs()<0.01);
    }
    #[test] fn fast_flight_ccd_stops_opposing_bodies() {
        let mut w=rocket(); w.process_cmd(PhysicsCmd::SetAtmosphere{drag:0.0});
        w.terrain_y_bounds=Some((0,1));
        let h=w.kontras[&1].body;
        w.bodies.get_mut(h).unwrap().set_translation(Vec3::new(8.0,1000.0,8.0),true);
        w.spawn_kontraktion_from_offsets(2,vec![[0.0,0.0,0.0]],&[1.0],0,[30.0,1000.0,8.0]);
        w.set_velocity(2,[-1000.0,0.0,0.0]);
        w.step(1.0/60.0);
        let x=w.bodies[h].translation().x;let other=w.bodies[w.kontras[&2].body].translation().x;
        assert!(x<other,"opposing fast bodies crossed: {x} >= {other}");
    }
    // the same for two builds big enough to be hulls of many chunk colliders: the sweep asks the
    // tree once per body and walks only the other fast build, and that shortcut must still catch them.
    // speeds a step apart so only the sweep can stop them, never the contact solver
    #[test] fn fast_flight_ccd_stops_opposing_hulls() {
        let mut w = KhysWorld::new();
        w.set_gravity(0.0, 0.0, 0.0);
        w.process_cmd(PhysicsCmd::SetAtmosphere { drag: 0.0 });
        let mut shell = Vec::new();
        for x in 0..100 { for y in 0..12 { for z in 0..12 {
            if x == 0 || x == 99 || y == 0 || y == 11 || z == 0 || z == 11 {
                shell.push([x as f32, y as f32, z as f32]);
            }
        }}}
        let masses = vec![1.0; shell.len()];
        w.spawn_kontraktion_from_offsets(1, shell.clone(), &masses, 0, [0.0, 1000.0, 0.0]);
        w.spawn_kontraktion_from_offsets(2, shell, &masses, 0, [160.0, 1000.0, 0.0]);
        let (a, b) = (w.kontras[&1].body, w.kontras[&2].body);
        w.set_velocity(1, [600.0, 0.0, 0.0]);
        w.set_velocity(2, [-600.0, 0.0, 0.0]);
        for _ in 0..6 { w.step(1.0 / 60.0); }
        // chunk colliders are flushed by the first step
        assert!(w.kontras[&1].hull.is_some() && w.bodies[a].colliders().len() > 4,
            "the build must be a hull of several colliders for this test to mean anything, got {}",
            w.bodies[a].colliders().len());
        let (xa, xb) = (w.bodies[a].translation().x, w.bodies[b].translation().x);
        assert!(xa + 99.0 < xb + 1.0, "opposing fast hulls crossed: bow of the first at {}, stern of the second at {xb}", xa + 99.0);
    }
    #[test] fn configured_probe_speeds_advance_in_known_void() {
        for speed in [100.0,320.0,1000.0,10000.0] {
            let mut w=rocket(); w.process_cmd(PhysicsCmd::SetAtmosphere{drag:0.0});
            w.process_cmd(PhysicsCmd::SetAeroMode{id:1,mode:AeroMode::Correct});
            w.terrain_y_bounds=Some((0,1));let h=w.kontras[&1].body;
            w.bodies.get_mut(h).unwrap().set_translation(Vec3::new(8.0,1000.0,8.0),true);
            w.set_velocity(1,[speed,0.0,0.0]);
            for _ in 0..60 {w.step(1.0/60.0);}
            assert!((w.bodies[h].translation().x-8.0-speed).abs()<0.1,"failed speed {speed}");
            assert!((w.bodies[h].linvel().x-speed).abs()<0.01);
        }
    }
    #[test] fn swept_sections_are_bounded_for_diagonal_flight() {
        let (keys,complete)=flight_sections(Vec3::ZERO,Vec3::splat(500.0),1.0,512);
        assert!(complete);assert!(keys.len()<=512);assert!(keys.contains(&[31,31,31]));
        let (keys,complete)=flight_sections(Vec3::ZERO,Vec3::splat(1000000.0),100.0,512);
        assert!(!complete);assert!(keys.len()<=512);
    }
}

fn flight_sections(start: Vec3,end: Vec3,radius: f32,budget: usize) -> (HashSet<[i32;3]>,bool) {
    let mut out=HashSet::new();
    if !start.is_finite() || !end.is_finite() || !radius.is_finite() || radius<0.0 || budget==0 {return (out,false);}
    let delta=end-start;
    let steps=(delta.abs().max_element()/8.0).ceil().max(1.0) as usize;
    if steps>budget.saturating_mul(4) {return (out,false);}
    for i in 0..steps {
        let a=start+delta*(i as f32/steps as f32);
        let b=start+delta*((i+1) as f32/steps as f32);
        let min=(a.min(b)-Vec3::splat(radius))/16.0;
        let max=(a.max(b)+Vec3::splat(radius))/16.0;
        for x in min.x.floor() as i32..=max.x.floor() as i32 {
            for y in min.y.floor() as i32..=max.y.floor() as i32 {
                for z in min.z.floor() as i32..=max.z.floor() as i32 {
                    if !out.contains(&[x,y,z]) && out.len()==budget {return (out,false);}
                    out.insert([x,y,z]);
                }
            }
        }
    }
    (out,true)
}

#[cfg(test)]
mod broad_phase_tests {
    use super::*;

    fn deck(world: &mut KhysWorld, id: i64, at: [f32; 3], liquid_every: usize) {
        let mut offsets = Vec::new();
        for x in -2..=2 { for z in -3..=3 { offsets.push([x as f32, 0.0, z as f32]); } }
        let masses = vec![1.0; offsets.len()];
        world.spawn_kontraktion_from_offsets(id, offsets.clone(), &masses, 0, at);
        if liquid_every == 0 { return; }
        let materials: Vec<[f32; 15]> = offsets.iter().enumerate().map(|(i, o)| {
            let mut m = [0.0f32; 15];
            m[0] = 0.6;
            m[4] = 1.0;
            m[6] = if i % liquid_every == 0 { -1.0 } else { 0.0 };
            m[12] = o[0]; m[13] = o[1]; m[14] = o[2];
            m
        }).collect();
        world.set_block_materials(id, &materials);
    }

    // a deck carrying water (disabled liquid colliders) destroyed, then another body made: the
    // broad phase BVH rebuild panicked with "key not present" and took the whole game down
    #[test]
    fn destroying_a_deck_with_water_slots_keeps_the_broad_phase_sound() {
        let mut world = KhysWorld::new();
        for round in 0..20i64 {
            let id = 1 + round * 2;
            deck(&mut world, id, [0.0, 150.0, 0.0], 3);
            for _ in 0..20 { world.step(1.0 / 60.0); }
            world.destroy_contraption(id);
            deck(&mut world, id + 1, [-40.0, 200.0, 120.0], 0);
            for _ in 0..20 { world.step(1.0 / 60.0); }
            world.destroy_contraption(id + 1);
        }
    }
}

#[cfg(test)]
#[path = "control_surface_tests.rs"]
mod control_surface_tests;

#[cfg(test)]
#[path = "steering_tests.rs"]
mod steering_tests;

#[cfg(test)]
#[path = "khysics_bench.rs"]
mod khysics_bench;

#[cfg(test)]
#[path = "hull_tests.rs"]
mod hull_tests;
#[cfg(test)]
#[path = "jenga_stall_tests.rs"]
mod jenga_stall_tests;
#[cfg(test)]
#[path = "sleep_gate_tests.rs"]
mod sleep_gate_tests;

#[path = "aero_geometry.rs"]
pub mod aero_geometry;

#[cfg(test)]
mod ragdoll_tests {
    use super::*;

    fn floor_world() -> KhysWorld {
        let mut world = KhysWorld::new();
        for sx in -1..=1 { for sz in -1..=1 {
            let mut floor = Box::new([0u64; 64]);
            for z in 0..16usize { for x in 0..16usize {
                let idx = (15 * 16 + z) * 16 + x;
                floor[idx >> 6] |= 1u64 << (idx & 63);
            }}
            world.sections.upload([sx, -1, sz], floor, 0);
            for sy in 0..=2 { world.sections.upload([sx, sy, sz], Box::new([0u64; 64]), 0); }
        }}
        world
    }

    fn biped() -> (Vec<RagdollBone>, Vec<RagdollJoint>) {
        let q = [0.0, 0.0, 0.0, 1.0];
        let bones = vec![
            RagdollBone { half: [0.25, 0.375, 0.125], pos: [8.0, 21.125, 8.0], rot: q, mass: 30.0 },
            RagdollBone { half: [0.125, 0.375, 0.125], pos: [8.12, 20.375, 8.0], rot: q, mass: 10.0 },
            RagdollBone { half: [0.25, 0.25, 0.25], pos: [8.0, 21.75, 8.0], rot: q, mass: 6.0 },
        ];
        let joints = vec![
            RagdollJoint { parent: 0, child: 1, anchor_parent: [0.12, -0.375, 0.0], anchor_child: [0.0, 0.375, 0.0], swing: 1.3 },
            RagdollJoint { parent: 0, child: 2, anchor_parent: [0.0, 0.375, 0.0], anchor_child: [0.0, -0.25, 0.0], swing: 1.3 },
        ];
        (bones, joints)
    }

    fn bone(world: &KhysWorld, id: i64, i: usize) -> [f32; 7] {
        let s = &world.build_snapshot().ragdolls[&id];
        let o = i * RAGDOLL_BONE_LEN;
        [s[o], s[o + 1], s[o + 2], s[o + 3], s[o + 4], s[o + 5], s[o + 6]]
    }

    #[test]
    fn a_fast_falling_ragdoll_lands_on_terrain_and_stays_in_one_piece() {
        let mut world = floor_world();
        let (bones, joints) = biped();
        world.process_cmd(PhysicsCmd::SpawnRagdoll { id: 1, bones, joints,
            vel: [6.0, -40.0, 0.0], spin: [0.0, 0.0, 9.0], center: [8.0, 21.0, 8.0] });
        for _ in 0..600 { world.step(1.0 / 60.0); }
        let (bones, _) = biped();
        let mut deepest = f32::MAX;
        for i in 0..3 {
            let b = bone(&world, 1, i);
            assert!(b.iter().all(|v| v.is_finite()), "bone {i} went non-finite");
            assert!(b[1] > -0.05 && b[1] < 1.0, "bone {i} is not lying on the floor: y={}", b[1]);
            let q = Quat::from_xyzw(b[3], b[4], b[5], b[6]);
            let h = bones[i].half;
            for c in 0..8 {
                let local = Vec3::new(if c & 1 == 0 { -h[0] } else { h[0] }, if c & 2 == 0 { -h[1] } else { h[1] }, if c & 4 == 0 { -h[2] } else { h[2] });
                deepest = deepest.min(b[1] + (q * local).y);
            }
        }
        eprintln!("RAGDOLL deepest corner {deepest}");
        assert!(deepest > -0.03, "a bone sank into the floor: deepest corner y={deepest}");
        // the joint still holds: hip anchor on the trunk meets the leg's top anchor
        let (t, l) = (bone(&world, 1, 0), bone(&world, 1, 1));
        let tq = Quat::from_xyzw(t[3], t[4], t[5], t[6]);
        let lq = Quat::from_xyzw(l[3], l[4], l[5], l[6]);
        let hip = Vec3::new(t[0], t[1], t[2]) + tq * Vec3::new(0.12, -0.375, 0.0);
        let top = Vec3::new(l[0], l[1], l[2]) + lq * Vec3::new(0.0, 0.375, 0.0);
        assert!(hip.distance(top) < 0.08, "leg came off the trunk: gap={}", hip.distance(top));
    }

    #[test]
    fn a_ragdoll_waits_for_terrain_it_has_not_got() {
        let mut world = KhysWorld::new();
        let (bones, joints) = biped();
        world.process_cmd(PhysicsCmd::SpawnRagdoll { id: 3, bones, joints, vel: [0.0, -20.0, 0.0], spin: [0.0; 3], center: [8.0, 21.0, 8.0] });
        for _ in 0..120 { world.step(1.0 / 60.0); }
        let held = bone(&world, 3, 0);
        assert!((held[1] - 21.125).abs() < 1.0e-3, "ragdoll moved without terrain: y={}", held[1]);
        assert!(!world.sections.missing.is_empty(), "nobody asked for the missing terrain");
        let missing: Vec<[i32; 3]> = world.sections.missing.clone();
        for key in missing {
            let mut bits = Box::new([0u64; 64]);
            if key[1] == -1 { for z in 0..16usize { for x in 0..16usize {
                let idx = (15 * 16 + z) * 16 + x;
                bits[idx >> 6] |= 1u64 << (idx & 63);
            }}}
            world.sections.upload(key, bits, world.step_count());
        }
        for _ in 0..30 { world.step(1.0 / 60.0); }
        assert!(bone(&world, 3, 0)[1] < 21.0, "ragdoll did not fall once its terrain arrived");
    }

    // lying on rough ground a limb must not flick back toward the standing pose: the joint limits
    // used to fight gravity there and snap whole limbs between two poses
    #[test]
    fn a_resting_ragdoll_on_rough_ground_does_not_flick_its_limbs() {
        let mut world = KhysWorld::new();
        for sx in -1..=1 { for sz in -1..=1 {
            let mut bits = Box::new([0u64; 64]);
            for z in 0..16usize { for x in 0..16usize {
                let h = 13 + ((x / 2 + z / 3) % 3);
                for y in 0..=h { let idx = (y * 16 + z) * 16 + x; bits[idx >> 6] |= 1u64 << (idx & 63); }
            }}
            world.sections.upload([sx, -1, sz], bits, 0);
            for sy in 0..=2 { world.sections.upload([sx, sy, sz], Box::new([0u64; 64]), 0); }
        }}
        let q = [0.0, 0.0, 0.0, 1.0];
        let bones = vec![
            RagdollBone { half: [0.25, 0.375, 0.125], pos: [8.0, 4.125, 8.0], rot: q, mass: 30.0 },
            RagdollBone { half: [0.25, 0.25, 0.25], pos: [8.0, 4.75, 8.0], rot: q, mass: 6.0 },
            RagdollBone { half: [0.125, 0.375, 0.125], pos: [8.375, 4.125, 8.0], rot: q, mass: 5.0 },
            RagdollBone { half: [0.125, 0.375, 0.125], pos: [7.625, 4.125, 8.0], rot: q, mass: 5.0 },
            RagdollBone { half: [0.125, 0.375, 0.125], pos: [8.12, 3.375, 8.0], rot: q, mass: 10.0 },
            RagdollBone { half: [0.125, 0.375, 0.125], pos: [7.88, 3.375, 8.0], rot: q, mass: 10.0 },
        ];
        let j = |child: usize, ap: [f32; 3], ac: [f32; 3]| RagdollJoint { parent: 0, child, anchor_parent: ap, anchor_child: ac, swing: 1.3 };
        let joints = vec![
            j(1, [0.0, 0.375, 0.0], [0.0, -0.25, 0.0]),
            j(2, [0.3125, 0.25, 0.0], [-0.0625, 0.375, 0.0]),
            j(3, [-0.3125, 0.25, 0.0], [0.0625, 0.375, 0.0]),
            j(4, [0.12, -0.375, 0.0], [0.0, 0.375, 0.0]),
            j(5, [-0.12, -0.375, 0.0], [0.0, 0.375, 0.0]),
        ];
        world.process_cmd(PhysicsCmd::SpawnRagdoll { id: 4, bones, joints, vel: [3.0, 3.0, 1.0], spin: [2.0, 0.0, 7.0], center: [8.0, 4.0, 8.0] });
        let rel = |w: &KhysWorld, i: usize| {
            let (t, l) = (bone(w, 4, 0), bone(w, 4, i));
            Quat::from_xyzw(t[3], t[4], t[5], t[6]).inverse() * Quat::from_xyzw(l[3], l[4], l[5], l[6])
        };
        // wait for it to actually lie still. a tumbling launch is chaotic: a fixed 240 steps sometimes
        // caught it mid-roll and blamed the rolling on the limbs
        let still = |w: &KhysWorld| w.ragdolls[&4].bones.iter().all(|h| {
            let (v, a) = (w.bodies[*h].linvel(), w.bodies[*h].angvel());
            Vec3::new(v.x, v.y, v.z).length() < 0.1 && Vec3::new(a.x, a.y, a.z).length() < 0.3
        });
        let mut settled = 0;
        for _ in 0..900 {
            world.step(1.0 / 60.0);
            settled = if still(&world) { settled + 1 } else { 0 };
            if settled >= 30 { break; }
        }
        assert!(settled >= 30, "the ragdoll never came to rest in 15 s");
        let mut last: Vec<Quat> = (1..6).map(|i| rel(&world, i)).collect();
        let mut worst = 0.0f32;
        for _ in 0..600 {
            world.step(1.0 / 60.0);
            for i in 1..6 {
                let now = rel(&world, i);
                worst = worst.max((last[i - 1].inverse() * now).to_axis_angle().1.min(std::f32::consts::TAU - (last[i - 1].inverse() * now).to_axis_angle().1));
                last[i - 1] = now;
            }
        }
        eprintln!("RAGDOLL worst limb change per step at rest {worst}");
        assert!(worst < 0.05, "a resting limb flicked by {worst} rad in one step");
    }

    #[test]
    fn a_destroyed_ragdoll_leaves_no_bodies() {
        let mut world = floor_world();
        let before = world.bodies.len();
        let (bones, joints) = biped();
        world.process_cmd(PhysicsCmd::SpawnRagdoll { id: 2, bones, joints, vel: [0.0; 3], spin: [0.0; 3], center: [8.0, 21.0, 8.0] });
        world.step(1.0 / 60.0);
        assert_eq!(world.bodies.len(), before + 3);
        world.process_cmd(PhysicsCmd::DestroyRagdoll { id: 2 });
        assert_eq!(world.bodies.len(), before);
        assert!(world.impulse_joints.iter().next().is_none());
        assert!(!world.build_snapshot().ragdolls.contains_key(&2));
    }

    // the same pile without the ground, so nothing ever sleeps: every body awake, every step the full price
    #[test]
    #[ignore = "measurement, run by hand"]
    fn awake_pile_step_cost() {
        let mut world = KhysWorld::new();
        let (sy, ly) = (sections::sec_coord(99), sections::sec_local(99));
        for sx in -6..=6 { for sz in -2..=2 {
            let mut bits = Box::new([0u64; 64]);
            for lz in 0..16 { for lx in 0..16 {
                let idx = ((ly * 16 + lz) * 16 + lx) as usize;
                bits[idx >> 6] |= 1u64 << (idx & 63);
            }}
            world.sections.upload([sx, sy, sz], bits, 0);
        }}
        let mut id = 0;
        for y in 0..8 { for gz in 0..16 { for gx in 0..32 {
            id += 1;
            world.spawn_kontraktion_from_offsets(id, vec![[0.0; 3]], &[1.5], 0,
                [-40.0 + gx as f32 * 2.0, 102.0 + y as f32 * 1.5, -16.0 + gz as f32 * 2.0]);
        }}}
        let mut ms: Vec<f64> = Vec::new();
        for tick in 0..300 {
            // a nudge keeps the pile awake
            if tick % 20 == 0 { for i in 1..=id { world.process_cmd(PhysicsCmd::SetVelocity { id: i, v: [0.0, 1.0, 0.3] }); } }
            let t = std::time::Instant::now();
            world.step(1.0 / 60.0);
            ms.push(t.elapsed().as_secs_f64() * 1000.0);
        }
        ms.sort_by(f64::total_cmp);
        println!("BENCH bodies {id} p50 {:.3} ms p90 {:.3} ms mean {:.3} ms", ms[150], ms[270], ms.iter().sum::<f64>() / 300.0);
    }

    // Measurement, not a pass/fail check: piles of 3x3x3 stone cubes dropped on flat ground, the
    // shape of the khysload bench (kopernik/tasks/bench). Prints how many bodies are asleep and the
    // step cost each simulated second. Settled piles should end asleep and nearly free.
    // cargo test --release -p koperlib-khysics settle_pile_sleep_profile -- --ignored --nocapture
    #[test]
    #[ignore = "measurement, run by hand"]
    fn settle_pile_sleep_profile() {
        let mut world = KhysWorld::new();
        // flat stone floor at y=99 under the whole grid
        let (sy, ly) = (sections::sec_coord(99), sections::sec_local(99));
        for sx in -6..=6 { for sz in -2..=2 {
            let mut bits = Box::new([0u64; 64]);
            for lz in 0..16 { for lx in 0..16 {
                let idx = ((ly * 16 + lz) * 16 + lx) as usize;
                bits[idx >> 6] |= 1u64 << (idx & 63);
            }}
            world.sections.upload([sx, sy, sz], bits, 0);
        }}
        let mut cube = Vec::new();
        for y in 0..3 { for z in 0..3 { for x in 0..3 {
            cube.push([x as f32 - 1.0, y as f32 - 1.0, z as f32 - 1.0]);
        }}}
        let masses = vec![1.5; cube.len()];
        let mut id = 0;
        // 32 x 8 spots 5 blocks apart, two cubes dropped on every spot: 512 bodies
        for layer in 0..2 { for gz in 0..8 { for gx in 0..32 {
            id += 1;
            let pos = [-80.0 + gx as f32 * 5.0 + 0.5, 104.0 + layer as f32 * 6.0, -28.0 + gz as f32 * 5.0 + 0.5];
            world.spawn_kontraktion_from_offsets(id, cube.clone(), &masses, 0, pos);
        }}}
        for second in 1..=20 {
            let t = std::time::Instant::now();
            for _ in 0..60 { world.step(1.0 / 60.0); }
            let ms = t.elapsed().as_secs_f64() * 1000.0 / 60.0;
            let asleep = world.kontras.values()
                .filter(|k| world.bodies.get(k.body).is_some_and(|b| b.is_sleeping())).count();
            println!("t={second:>2}s  asleep {asleep:>3}/{id}  step {ms:.2} ms");
        }
    }

    #[test]
    fn falling_body_emits_impact_and_resting_body_stays_quiet() {
        let mut world = KhysWorld::new();
        let (sy, ly) = (sections::sec_coord(0), sections::sec_local(0));
        let mut bits = Box::new([0u64; 64]);
        for lz in 0..16 { for lx in 0..16 {
            let idx = ((ly * 16 + lz) * 16 + lx) as usize;
            bits[idx >> 6] |= 1u64 << (idx & 63);
        }}
        world.sections.upload([0, sy, 0], bits, 0);

        world.spawn_kontraktion_from_offsets(7, vec![[0.0, 0.0, 0.0]], &[2.0], 0, [4.5, 6.0, 4.5]);
        let mut hit_impacts = Vec::new();
        for _ in 0..120 {
            world.step(1.0 / 60.0);
            hit_impacts.extend(world.take_pending_impacts());
        }
        assert!(!hit_impacts.is_empty(), "falling body must emit an impact event on landing");
        assert!(hit_impacts.iter().any(|e| e.body_a == 7 && e.body_b == 0 && e.speed > 2.0 && e.impulse > 0.0),
            "expected terrain impact for body 7, got {:?}", hit_impacts);

        // once settled, further steps must not spam impacts
        for _ in 0..120 {
            world.step(1.0 / 60.0);
            let _ = world.take_pending_impacts();
        }
        let mut quiet = Vec::new();
        for _ in 0..60 {
            world.step(1.0 / 60.0);
            quiet.extend(world.take_pending_impacts());
        }
        assert!(quiet.is_empty(), "resting body must not emit impacts, got {:?}", quiet);
    }

    #[test]
    fn colliding_bodies_emit_pair_impact() {
        let mut world = KhysWorld::new();
        world.gravity = Vec3::ZERO;
        world.spawn_kontraktion_from_offsets(10, vec![[0.0, 0.0, 0.0]], &[2.0], 0, [0.0, 10.0, 0.0]);
        world.spawn_kontraktion_from_offsets(11, vec![[0.0, 0.0, 0.0]], &[2.0], 0, [2.5, 10.0, 0.0]);
        world.process_cmd(PhysicsCmd::SetVelocity { id: 10, v: [8.0, 0.0, 0.0] });
        world.process_cmd(PhysicsCmd::SetVelocity { id: 11, v: [-8.0, 0.0, 0.0] });

        let mut impacts = Vec::new();
        for _ in 0..30 {
            world.step(1.0 / 60.0);
            impacts.extend(world.take_pending_impacts());
        }
        assert!(impacts.iter().any(|e|
            ((e.body_a == 10 && e.body_b == 11) || (e.body_a == 11 && e.body_b == 10)) && e.speed > 5.0),
            "expected body-body impact between 10 and 11, got {:?}", impacts);
    }
}

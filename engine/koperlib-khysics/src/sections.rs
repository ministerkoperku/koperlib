// section terrain — 16^3 occupancy bitsets streamed from Java, one static collider per section.
// replaces the old scan-bubble global compound: only the touched section re-meshes, every other
// section keeps its contacts alive → no stale-contact ejects, no radius cap, huge kontras covered.
use rapier3d::prelude::*;
use glam::Vec3;
use std::collections::{HashMap, HashSet};


pub const SEC: i32 = 16;
// a section nobody wanted for this many steps gets dropped (60Hz → ~10s)
const STALE_STEPS: u64 = 600;
// plain ground. a block with its own material (ice, slime) overrides it per contact, see materials
pub const TERRAIN_FRICTION: f32 = 0.7;
pub const TERRAIN_RESTITUTION: f32 = 0.0;

pub struct Section {
    pub bits: Box<[u64; 64]>, // 4096 cells, bit index = (ly*16 + lz)*16 + lx
    // water occupancy, same indexing. None = dry section (most of them) — no 512B for deserts
    pub fluid: Option<Box<[u64; 64]>>,
    pub collider: Option<ColliderHandle>,
    // blocks that are not a whole cube (slabs, stairs, paths, carpets): their own collision boxes,
    // block-local 0..1 min/max, keyed by bit index. their bit stays 0. treating a slab as a cube was
    // "nothing drives up onto a slab" and "a car parks half a block above slabs"
    pub shapes: HashMap<u16, Vec<[f32; 6]>>,
    // blocks whose surface is not plain ground: ice slides, slime bounces, honey grips. (friction,
    // restitution) keyed by bit index. read per contact by the solver hook, so no re-mesh is needed
    pub materials: HashMap<u16, [f32; 2]>,
    pub dirty: bool,
    pub last_wanted: u64,
}

impl Section {
    #[inline]
    pub fn get(&self, lx: i32, ly: i32, lz: i32) -> bool {
        let idx = ((ly * 16 + lz) * 16 + lx) as usize;
        self.bits[idx >> 6] & (1u64 << (idx & 63)) != 0
    }

    // returns true when the bit actually flipped
    #[inline]
    pub fn set(&mut self, lx: i32, ly: i32, lz: i32, solid: bool) -> bool {
        let idx = ((ly * 16 + lz) * 16 + lx) as usize;
        let word = idx >> 6;
        let mask = 1u64 << (idx & 63);
        let was = self.bits[word] & mask != 0;
        if was == solid { return false; }
        if solid { self.bits[word] |= mask; } else { self.bits[word] &= !mask; }
        true
    }

    pub fn is_empty(&self) -> bool {
        self.shapes.is_empty() && self.bits.iter().all(|w| *w == 0)
    }

    // inside a whole block, or inside one of a partial block's boxes
    pub fn solid_point(&self, lx: i32, ly: i32, lz: i32, inner: Vec3) -> bool {
        if self.get(lx, ly, lz) { return true; }
        let Some(boxes) = self.shapes.get(&(((ly * 16 + lz) * 16 + lx) as u16)) else { return false };
        boxes.iter().any(|b| inner.x >= b[0] && inner.x <= b[3] && inner.y >= b[1] && inner.y <= b[4]
            && inner.z >= b[2] && inner.z <= b[5])
    }

    #[inline]
    pub fn get_fluid(&self, lx: i32, ly: i32, lz: i32) -> bool {
        let f = match &self.fluid { Some(f) => f, None => return false };
        let idx = ((ly * 16 + lz) * 16 + lx) as usize;
        f[idx >> 6] & (1u64 << (idx & 63)) != 0
    }

    #[inline]
    pub fn set_fluid_bit(&mut self, lx: i32, ly: i32, lz: i32, fluid: bool) {
        if self.fluid.is_none() {
            if !fluid { return; } // clearing a bit in a dry section = nothing to do
            self.fluid = Some(Box::new([0u64; 64]));
        }
        let f = self.fluid.as_mut().unwrap();
        let idx = ((ly * 16 + lz) * 16 + lx) as usize;
        if fluid { f[idx >> 6] |= 1u64 << (idx & 63); } else { f[idx >> 6] &= !(1u64 << (idx & 63)); }
    }
}

// floor-div that works for negative world coords (Rust / truncates toward zero, we need floor)
#[inline]
pub fn sec_coord(v: i32) -> i32 { v.div_euclid(SEC) }
#[inline]
pub fn sec_local(v: i32) -> i32 { v.rem_euclid(SEC) }

pub struct SectionStore {
    pub sections: HashMap<[i32; 3], Section>,
    // wanted but not uploaded yet — Java polls this and feeds us the bitsets
    pub missing: Vec<[i32; 3]>,
    // count of sections that carry any fluid — lets the water pass bail in one branch on dry worlds
    wet_sections: u32,
}

impl SectionStore {
    pub fn new() -> Self {
        Self { sections: HashMap::new(), missing: Vec::new(), wet_sections: 0 }
    }

    pub fn upload(&mut self, pos: [i32; 3], bits: Box<[u64; 64]>, step: u64) {
        self.upload_shaped(pos, bits, HashMap::new(), step);
    }

    pub fn upload_shaped(&mut self, pos: [i32; 3], bits: Box<[u64; 64]>,
                         shapes: HashMap<u16, Vec<[f32; 6]>>, step: u64) {
        // Only re-mesh when the occupancy ACTUALLY changed. This used to set dirty unconditionally,
        // and TerrainSlurper re-uploads wanted sections every server tick (plus primeArea before
        // every spawn), so identical bits still tore the section collider down and built a new one.
        // Every rebuild removes the collider with wake_bodies=true: every kontra resting on that
        // section loses its resting contacts and their warm-start impulses, wakes up, sinks for a
        // step, and gets shoved back out by penetration recovery. That is why placing or breaking a
        // block — a lift, a bearing, anything — kicked every build standing nearby at once, and why
        // it happened again on every spawn.
        if let Some(s) = self.sections.get_mut(&pos) {
            if *s.bits != *bits { s.bits = bits; s.dirty = true; }
            if s.shapes != shapes { s.shapes = shapes; s.dirty = true; }
            s.last_wanted = step;
            return;
        }
        self.sections.insert(pos, Section {
            bits, fluid: None, collider: None, shapes, materials: HashMap::new(), dirty: true, last_wanted: step });
    }

    // fluid bits land ONLY on a section whose solids were already uploaded — Java sends the pair
    // solids-first, so an unknown section here means the solids upload is right behind in the queue.
    // true when the water in the section actually changed (the slurper re-sends identical bits)
    pub fn upload_fluids(&mut self, pos: [i32; 3], bits: Box<[u64; 64]>) -> bool {
        if let Some(s) = self.sections.get_mut(&pos) {
            let has_any = bits.iter().any(|w| *w != 0);
            let had_any = s.fluid.is_some();
            let changed = match &s.fluid { Some(old) => **old != *bits, None => has_any };
            s.fluid = if has_any { Some(bits) } else { None };
            match (had_any, has_any) {
                (false, true) => self.wet_sections += 1,
                (true, false) => self.wet_sections = self.wet_sections.saturating_sub(1),
                _ => {}
            }
            return changed;
        }
        false
    }

    // true when the block's water actually flipped
    pub fn set_fluid(&mut self, wx: i32, wy: i32, wz: i32, fluid: bool) -> bool {
        let key = [sec_coord(wx), sec_coord(wy), sec_coord(wz)];
        if let Some(s) = self.sections.get_mut(&key) {
            let (lx, ly, lz) = (sec_local(wx), sec_local(wy), sec_local(wz));
            if s.get_fluid(lx, ly, lz) == fluid { return false; }
            let had = s.fluid.is_some();
            s.set_fluid_bit(lx, ly, lz, fluid);
            if !had && s.fluid.is_some() { self.wet_sections += 1; }
            return true;
        }
        false
    }

    pub fn fluid_at(&self, wx: i32, wy: i32, wz: i32) -> bool {
        let key = [sec_coord(wx), sec_coord(wy), sec_coord(wz)];
        match self.sections.get(&key) {
            Some(s) => s.get_fluid(sec_local(wx), sec_local(wy), sec_local(wz)),
            None => false,
        }
    }

    pub fn any_fluid(&self) -> bool { self.wet_sections > 0 }

    // the whole material list of one section, sent right after its solids like the fluids. an empty
    // list clears it, a re-upload must drop a block of ice that was mined meanwhile
    pub fn upload_materials(&mut self, pos: [i32; 3], materials: HashMap<u16, [f32; 2]>) {
        if let Some(s) = self.sections.get_mut(&pos) { s.materials = materials; }
    }

    // one block's surface. None = plain ground again
    pub fn set_material(&mut self, wx: i32, wy: i32, wz: i32, material: Option<[f32; 2]>) {
        let key = [sec_coord(wx), sec_coord(wy), sec_coord(wz)];
        if let Some(s) = self.sections.get_mut(&key) {
            let idx = ((sec_local(wy) * 16 + sec_local(wz)) * 16 + sec_local(wx)) as u16;
            match material { Some(m) => { s.materials.insert(idx, m); } None => { s.materials.remove(&idx); } }
        }
    }

    // (friction, restitution) of the block at a world cell, None for plain ground or an unknown section
    pub fn material_at(&self, wx: i32, wy: i32, wz: i32) -> Option<[f32; 2]> {
        let s = self.sections.get(&[sec_coord(wx), sec_coord(wy), sec_coord(wz)])?;
        if s.materials.is_empty() { return None; }
        let idx = ((sec_local(wy) * 16 + sec_local(wz)) * 16 + sec_local(wx)) as u16;
        s.materials.get(&idx).copied()
    }

    // single world cell flip from a block change — ignored if we don't cache that section
    pub fn set_block(&mut self, wx: i32, wy: i32, wz: i32, solid: bool) {
        self.set_block_shaped(wx, wy, wz, solid, Vec::new());
    }

    // boxes non-empty = a partial block: bit off, boxes on. solid with no boxes = a whole cube
    pub fn set_block_shaped(&mut self, wx: i32, wy: i32, wz: i32, solid: bool, boxes: Vec<[f32; 6]>) {
        let key = [sec_coord(wx), sec_coord(wy), sec_coord(wz)];
        if let Some(s) = self.sections.get_mut(&key) {
            let (lx, ly, lz) = (sec_local(wx), sec_local(wy), sec_local(wz));
            let partial = solid && !boxes.is_empty();
            if s.set(lx, ly, lz, solid && !partial) { s.dirty = true; }
            let idx = ((ly * 16 + lz) * 16 + lx) as u16;
            if partial {
                if s.shapes.get(&idx) != Some(&boxes) { s.shapes.insert(idx, boxes); s.dirty = true; }
            } else if s.shapes.remove(&idx).is_some() {
                s.dirty = true;
            }
        }
    }

    // a point in world space inside terrain, partial blocks by their real boxes
    pub fn solid_point_at(&self, p: Vec3) -> bool {
        let (wx, wy, wz) = (p.x.floor() as i32, p.y.floor() as i32, p.z.floor() as i32);
        let key = [sec_coord(wx), sec_coord(wy), sec_coord(wz)];
        match self.sections.get(&key) {
            Some(s) => s.solid_point(sec_local(wx), sec_local(wy), sec_local(wz),
                Vec3::new(p.x - wx as f32, p.y - wy as f32, p.z - wz as f32)),
            None => false,
        }
    }

    pub fn solid_at(&self, wx: i32, wy: i32, wz: i32) -> bool {
        let key = [sec_coord(wx), sec_coord(wy), sec_coord(wz)];
        match self.sections.get(&key) {
            Some(s) => s.get(sec_local(wx), sec_local(wy), sec_local(wz)),
            None => false,
        }
    }

    // walks the sections a ball touches. a titan chunk asks this every rescue pass, and the answer is
    // no for everything in the air, so keep it to a handful of map reads
    fn any_section_around(&self, at: Vec3, reach: f32, test: impl Fn(&Section) -> bool) -> bool {
        let lo = at - Vec3::splat(reach);
        let hi = at + Vec3::splat(reach);
        for sx in sec_coord(lo.x.floor() as i32)..=sec_coord(hi.x.floor() as i32) {
            for sy in sec_coord(lo.y.floor() as i32)..=sec_coord(hi.y.floor() as i32) {
                for sz in sec_coord(lo.z.floor() as i32)..=sec_coord(hi.z.floor() as i32) {
                    if self.sections.get(&[sx, sy, sz]).is_some_and(&test) { return true; }
                }
            }
        }
        false
    }

    pub fn any_solid_around(&self, at: Vec3, reach: f32) -> bool {
        self.any_section_around(at, reach, |s| s.collider.is_some())
    }

    pub fn any_fluid_around(&self, at: Vec3, reach: f32) -> bool {
        self.wet_sections > 0 && self.any_section_around(at, reach, |s| s.fluid.is_some())
    }

    pub fn has(&self, key: &[i32; 3]) -> bool {
        self.sections.contains_key(key)
    }

    // re-mesh every dirty section: swap ONLY its collider, neighbours keep their contacts.
    // wake_bodies=true on remove so a resting kontra re-detects the fresh surface.
    pub fn rebuild_dirty(
        &mut self,
        colliders: &mut ColliderSet,
        islands: &mut IslandManager,
        bodies: &mut RigidBodySet,
        groups: InteractionGroups,
    ) -> (u32, u32) {
        let (mut rebuilt, mut boxes) = (0u32, 0u32);
        for (key, s) in self.sections.iter_mut() {
            if !s.dirty { continue; }
            s.dirty = false;
            rebuilt += 1;
            if let Some(old) = s.collider.take() {
                colliders.remove(old, islands, bodies, true);
            }
            if s.is_empty() { continue; }

            // collect local coords → greedy mesh → compound anchored at the section origin
            let mut cells = crate::hull::CellGrid::empty();
            for ly in 0..SEC { for lz in 0..SEC { for lx in 0..SEC {
                if s.get(lx, ly, lz) { cells.insert(lx, ly, lz); }
            }}}
            let mut shapes: Vec<(Pose, SharedShape)> = Vec::new();
            cells.drain_boxes(|min, size| {
                let half = Vec3::new(size[0] as f32, size[1] as f32, size[2] as f32) * 0.5;
                let centre = Vec3::new(min[0] as f32, min[1] as f32, min[2] as f32) + half;
                shapes.push((Pose::from_translation(centre), SharedShape::cuboid(half.x, half.y, half.z)));
            });
            for (idx, boxes) in &s.shapes {
                let idx = *idx as i32;
                let cell = Vec3::new((idx & 15) as f32, (idx >> 8) as f32, ((idx >> 4) & 15) as f32);
                for b in boxes {
                    let half = Vec3::new(b[3] - b[0], b[4] - b[1], b[5] - b[2]) * 0.5;
                    if half.min_element() <= 1.0e-4 { continue; }
                    let centre = cell + Vec3::new(b[0], b[1], b[2]) + half;
                    shapes.push((Pose::from_translation(centre), SharedShape::cuboid(half.x, half.y, half.z)));
                }
            }
            if shapes.is_empty() { continue; }
            boxes += shapes.len() as u32;
            // no contact_skin here or on kontra blocks — the skins added up to a visible
            // ~0.04 hover gap between a parked kontra and the ground
            let col = ColliderBuilder::compound(shapes)
                .translation(Vec3::new(
                    (key[0] * SEC) as f32,
                    (key[1] * SEC) as f32,
                    (key[2] * SEC) as f32,
                ))
                .friction(TERRAIN_FRICTION)
                .restitution(TERRAIN_RESTITUTION)
                .collision_groups(groups)
                .build();
            s.collider = Some(colliders.insert(col));
        }
        (rebuilt, boxes)
    }

    pub fn count(&self) -> (usize, usize) { (self.sections.len(), self.missing.len()) }

    // wanted = sections any kontra could touch soon. refresh stamps, list what's missing,
    // drop what nobody wanted for a while.
    pub fn update_wanted(
        &mut self,
        wanted: &HashSet<[i32; 3]>,
        step: u64,
        colliders: &mut ColliderSet,
        islands: &mut IslandManager,
        bodies: &mut RigidBodySet,
    ) {
        self.missing.clear();
        for key in wanted {
            match self.sections.get_mut(key) {
                Some(s) => s.last_wanted = step,
                None => self.missing.push(*key),
            }
        }
        // stale cleanup — rare, so the drain-and-reinsert dance is fine
        let stale: Vec<[i32; 3]> = self.sections.iter()
            .filter(|(_, s)| step.saturating_sub(s.last_wanted) > STALE_STEPS)
            .map(|(k, _)| *k)
            .collect();
        for key in stale {
            if let Some(s) = self.sections.remove(&key) {
                if s.fluid.is_some() { self.wet_sections = self.wet_sections.saturating_sub(1); }
                if let Some(col) = s.collider {
                    colliders.remove(col, islands, bodies, true);
                }
            }
        }
    }
}

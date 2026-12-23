// hull colliders for giant bodies. one collider per block is fine for a car and fatal for an airliner:
// rapier moves every collider of an awake body every step and keeps each one in the broad phase, so
// 2 million blocks cost half a second per step before a single contact is solved.
//
// a body past HULL_MIN_BLOCKS therefore keeps its blocks as plain data and owns a small set of chunk
// colliders instead: one greedy-merged compound per 16^3 cell chunk and per friction+restitution pair.
// block ids, offsets and the wire order stay exactly what they were, only the collider side changes.
// mass and inertia are summed block by block, so the body weighs and turns like it did per cube.
use glam::{Quat, Vec3};
use rapier3d::prelude::*;
use std::collections::{HashMap, HashSet};

// a build this big never was a tiny precise mechanism, and everything below it keeps its exact per
// block colliders (wheels, bearings and every mechanism test live there)
pub const HULL_MIN_BLOCKS: usize = 512;

const CHUNK_SHIFT: i32 = 4;
const CHUNK_SIZE: i32 = 1 << CHUNK_SHIFT;
const NO_CUSTOM: u32 = u32::MAX;

// jround's twin, world.rs and this file must agree on which cell an offset lives in
#[inline] fn cell_of(v: f32) -> i32 { (v + 0.5).floor() as i32 }

#[inline]
pub fn chunk_of(off: [f32; 3]) -> [i32; 3] {
    [cell_of(off[0]) >> CHUNK_SHIFT, cell_of(off[1]) >> CHUNK_SHIFT, cell_of(off[2]) >> CHUNK_SHIFT]
}

#[derive(Clone, Copy)]
pub struct HullCell {
    pub mass: f32,
    pub friction: f32,
    pub restitution: f32,
    pub enabled: bool,
    pub custom: u32,
    // the collider sits this far from the block's own offset (a model with its origin off centre)
    pub delta: Vec3,
}

impl HullCell {
    pub fn plain(mass: f32) -> Self {
        Self { mass, friction: 0.8, restitution: 0.0, enabled: true, custom: NO_CUSTOM, delta: Vec3::ZERO }
    }
}

#[derive(Default)]
pub struct HullChunk {
    pub blocks: Vec<u32>,
    pub colliders: Vec<ColliderHandle>,
    // corner blocks of the merged boxes. on a box the block that sinks deepest into a floor is always
    // a corner, so the anti-clip rescue reads these instead of every block
    pub probes: Vec<[f32; 3]>,
    // coarse stand-ins for the per-block force passes, built on first use, dropped on any edit
    pub lumps: Option<Vec<Lump>>,
    pub faces: Option<Vec<FacePatch>>,
}

// blocks of a 4^3 corner of a chunk, as one sample for buoyancy
#[derive(Clone, Copy)]
pub struct Lump { pub off: Vec3, pub blocks: f32, pub volume: f32, pub height: f32 }

// open faces of one direction in a 4^3 corner of a chunk, as one sample for hull drag
#[derive(Clone, Copy)]
pub struct FacePatch { pub off: Vec3, pub normal: Vec3, pub faces: f32 }

pub const LUMP_SHIFT: i32 = 2;

pub struct HullBook {
    // every lattice block sits at n + base. offsets of one body share this fraction, whatever
    // centroid they were built around. a block off the lattice is simply a part of its own
    pub base: Vec3,
    pub cells: Vec<HullCell>,
    pub chunks: HashMap<[i32; 3], HullChunk>,
    pub dirty: HashSet<[i32; 3]>,
    customs: Vec<Vec<(Pose, SharedShape)>>,
    // customs slots nobody points at any more, reused before the list grows. without them every
    // material push left a full copy of a micro body's boxes behind (owner 2026-11-21: 40-50 GB)
    free_customs: Vec<u32>,
}

// the shape of one chunk+material pair, ready for its collider
pub struct BuiltPart {
    pub friction: f32,
    pub restitution: f32,
    pub shapes: Vec<(Pose, SharedShape)>,
    pub mass_props: MassProperties,
    pub probes: Vec<[f32; 3]>,
}

fn lattice_base(offsets: &[[f32; 3]]) -> Vec3 {
    let Some(first) = offsets.first() else { return Vec3::ZERO };
    Vec3::new(first[0] - cell_of(first[0]) as f32, first[1] - cell_of(first[1]) as f32,
              first[2] - cell_of(first[2]) as f32)
}

impl HullBook {
    pub fn new(offsets: &[[f32; 3]], cells: Vec<HullCell>) -> Self {
        let mut chunks: HashMap<[i32; 3], HullChunk> = HashMap::new();
        for (index, off) in offsets.iter().enumerate() {
            chunks.entry(chunk_of(*off)).or_default().blocks.push(index as u32);
        }
        let dirty = chunks.keys().copied().collect();
        Self { base: lattice_base(offsets), cells, chunks, dirty, customs: Vec::new(), free_customs: Vec::new() }
    }

    pub fn find_exact(&self, offsets: &[[f32; 3]], offset: [f32; 3]) -> Option<usize> {
        self.chunks.get(&chunk_of(offset))?.blocks.iter().map(|i| *i as usize)
            .find(|i| offsets[*i] == offset)
    }

    // first block that rounds to this cell, the same answer the per-block scan gave for a body
    // holding one block per cell
    pub fn find_cell(&self, offsets: &[[f32; 3]], local: [i32; 3]) -> Option<usize> {
        let key = [local[0] >> CHUNK_SHIFT, local[1] >> CHUNK_SHIFT, local[2] >> CHUNK_SHIFT];
        self.chunks.get(&key)?.blocks.iter().map(|i| *i as usize).find(|i| {
            let o = offsets[*i];
            [cell_of(o[0]), cell_of(o[1]), cell_of(o[2])] == local
        })
    }

    pub fn touch(&mut self, off: [f32; 3]) { self.dirty.insert(chunk_of(off)); }

    pub fn set_custom(&mut self, index: usize, parts: Vec<(Pose, SharedShape)>) {
        // Minecraft also sends the ordinary unit cube as an explicit collision box.
        if let [(pose, shape)] = parts.as_slice() {
            if pose.translation == Vec3::ZERO
                && (pose.rotation == Quat::IDENTITY || pose.rotation == -Quat::IDENTITY)
                && shape.as_cuboid().is_some_and(|cube| cube.half_extents == Vec3::splat(0.5))
            {
                self.clear_custom(index);
                return;
            }
        }
        let slot = self.cells[index].custom;
        if slot != NO_CUSTOM { self.customs[slot as usize] = parts; return; }
        if let Some(free) = self.free_customs.pop() {
            self.customs[free as usize] = parts;
            self.cells[index].custom = free;
            return;
        }
        self.cells[index].custom = self.customs.len() as u32;
        self.customs.push(parts);
    }

    pub fn clear_custom(&mut self, index: usize) {
        let slot = std::mem::replace(&mut self.cells[index].custom, NO_CUSTOM);
        self.release_custom(slot);
    }

    // drop a slot's shapes and keep the slot for the next custom
    fn release_custom(&mut self, slot: u32) {
        if slot == NO_CUSTOM { return; }
        self.customs[slot as usize] = Vec::new();
        self.free_customs.push(slot);
    }

    // shape lists held, live or waiting for reuse, for tests
    pub fn custom_slots(&self) -> usize { self.customs.len() }

    pub fn custom(&self, index: usize) -> Option<&[(Pose, SharedShape)]> {
        let slot = self.cells[index].custom;
        (slot != NO_CUSTOM).then(|| self.customs[slot as usize].as_slice())
    }

    pub fn push(&mut self, offsets: &[[f32; 3]], cell: HullCell) {
        let index = self.cells.len();
        self.cells.push(cell);
        let off = offsets[index];
        let key = chunk_of(off);
        self.chunks.entry(key).or_default().blocks.push(index as u32);
        self.dirty.insert(key);
    }

    // call BEFORE the swap_remove on the offsets: `index` leaves, the last block takes its number
    pub fn swap_remove(&mut self, offsets: &[[f32; 3]], index: usize) {
        let key = chunk_of(offsets[index]);
        if let Some(chunk) = self.chunks.get_mut(&key) {
            chunk.blocks.retain(|i| *i as usize != index);
        }
        self.dirty.insert(key);
        let last = self.cells.len() - 1;
        if index != last {
            let moved = chunk_of(offsets[last]);
            if let Some(chunk) = self.chunks.get_mut(&moved) {
                if let Some(slot) = chunk.blocks.iter_mut().find(|i| **i as usize == last) { *slot = index as u32; }
            }
        }
        let slot = self.cells[index].custom;
        self.release_custom(slot);
        self.cells.swap_remove(index);
    }

    // the wire order changed: every chunk's index list is stale
    pub fn reindex(&mut self, offsets: &[[f32; 3]]) {
        for chunk in self.chunks.values_mut() { chunk.blocks.clear(); }
        for (index, off) in offsets.iter().enumerate() {
            self.chunks.entry(chunk_of(*off)).or_default().blocks.push(index as u32);
        }
    }

    pub fn forget_samples(&mut self) {
        for chunk in self.chunks.values_mut() { chunk.lumps = None; chunk.faces = None; }
    }

    // buoyancy samples of one chunk. volume comes from the weight book through `volume_of`, a block
    // missing there displaces its full cell like the per-block pass assumed
    pub fn chunk_lumps(&mut self, key: [i32; 3], offsets: &[[f32; 3]],
                       volume_of: impl Fn([i32; 3]) -> f32) -> &[Lump] {
        let chunk = self.chunks.get_mut(&key).expect("lumps of a chunk that was just listed");
        if chunk.lumps.is_none() {
            let mut slots: HashMap<[i32; 3], (Vec3, f32, f32, f32, f32)> = HashMap::new();
            for index in &chunk.blocks {
                let off = offsets[*index as usize];
                let cell = [cell_of(off[0]), cell_of(off[1]), cell_of(off[2])];
                let slot = [cell[0] >> LUMP_SHIFT, cell[1] >> LUMP_SHIFT, cell[2] >> LUMP_SHIFT];
                let entry = slots.entry(slot).or_insert((Vec3::ZERO, 0.0, 0.0, f32::INFINITY, f32::NEG_INFINITY));
                let at = Vec3::from(off);
                entry.0 += at;
                entry.1 += 1.0;
                entry.2 += volume_of(cell);
                entry.3 = entry.3.min(at.y);
                entry.4 = entry.4.max(at.y);
            }
            chunk.lumps = Some(slots.into_values().map(|(sum, blocks, volume, lo, hi)| Lump {
                off: sum / blocks, blocks, volume, height: hi - lo + 1.0 }).collect());
        }
        chunk.lumps.as_deref().unwrap()
    }

    // hull drag samples: open faces per direction, the same faces the per-block pass pressed on
    pub fn chunk_faces(&mut self, key: [i32; 3], offsets: &[[f32; 3]], block_set: &HashSet<[i32; 3]>) -> &[FacePatch] {
        const DIRS: [([i32; 3], Vec3); 6] = [
            ([1, 0, 0], Vec3::X), ([-1, 0, 0], Vec3::NEG_X),
            ([0, 1, 0], Vec3::Y), ([0, -1, 0], Vec3::NEG_Y),
            ([0, 0, 1], Vec3::Z), ([0, 0, -1], Vec3::NEG_Z),
        ];
        let chunk = self.chunks.get_mut(&key).expect("faces of a chunk that was just listed");
        if chunk.faces.is_none() {
            let mut slots: HashMap<([i32; 3], u8), (Vec3, f32)> = HashMap::new();
            for index in &chunk.blocks {
                let off = offsets[*index as usize];
                let cell = [cell_of(off[0]), cell_of(off[1]), cell_of(off[2])];
                let slot = [cell[0] >> LUMP_SHIFT, cell[1] >> LUMP_SHIFT, cell[2] >> LUMP_SHIFT];
                for (dir, (step, _)) in DIRS.iter().enumerate() {
                    if block_set.contains(&[cell[0] + step[0], cell[1] + step[1], cell[2] + step[2]]) { continue; }
                    let entry = slots.entry((slot, dir as u8)).or_insert((Vec3::ZERO, 0.0));
                    entry.0 += Vec3::from(off);
                    entry.1 += 1.0;
                }
            }
            chunk.faces = Some(slots.into_iter().map(|((_, dir), (sum, faces))| FacePatch {
                off: sum / faces, normal: DIRS[dir as usize].1, faces }).collect());
        }
        chunk.faces.as_deref().unwrap()
    }

    pub fn mark_all_dirty(&mut self) {
        let keys: Vec<_> = self.chunks.keys().copied().collect();
        self.dirty.extend(keys);
    }

    // one chunk's blocks, grouped by material and merged. ordered so a rebuild hands each material the
    // collider it had before and its contacts survive the edit
    pub fn build_chunk(&self, key: [i32; 3], offsets: &[[f32; 3]]) -> Vec<BuiltPart> {
        let Some(chunk) = self.chunks.get(&key) else { return Vec::new() };
        let mut groups: Vec<(u32, u32, Vec<u32>)> = Vec::new();
        for index in &chunk.blocks {
            let cell = &self.cells[*index as usize];
            if !cell.enabled { continue; }
            let (f, r) = (cell.friction.to_bits(), cell.restitution.to_bits());
            match groups.iter_mut().find(|g| g.0 == f && g.1 == r) {
                Some(group) => group.2.push(*index),
                None => groups.push((f, r, vec![*index])),
            }
        }
        groups.sort_unstable_by_key(|g| (g.0, g.1));
        let origin = [key[0] << CHUNK_SHIFT, key[1] << CHUNK_SHIFT, key[2] << CHUNK_SHIFT];
        groups.into_iter().filter_map(|(f, r, members)| {
            self.build_group(origin, offsets, f32::from_bits(f), f32::from_bits(r), &members)
        }).collect()
    }

    fn build_group(&self, origin: [i32; 3], offsets: &[[f32; 3]], friction: f32, restitution: f32,
                   members: &[u32]) -> Option<BuiltPart> {
        let mut grid = CellGrid::empty();
        let mut shapes: Vec<(Pose, SharedShape)> = Vec::new();
        let mut mass = MassSum::default();
        for index in members {
            let index = *index as usize;
            let cell = &self.cells[index];
            let off = Vec3::from(offsets[index]) + cell.delta;
            if let Some(parts) = self.custom(index) {
                let at = Pose::from_translation(off);
                let total: f32 = parts.iter().map(|(_, s)| s.mass_properties(1.0).mass()).sum();
                let scale = if total > 1.0e-6 { cell.mass / total } else { 0.0 };
                for (pose, shape) in parts {
                    let placed = at * *pose;
                    mass.add_props(shape.mass_properties(1.0).transform_by(&placed), scale);
                    shapes.push((placed, shape.clone()));
                }
                continue;
            }
            mass.add_cube(off, cell.mass);
            let snapped = Vec3::new(cell_of(off.x) as f32, cell_of(off.y) as f32, cell_of(off.z) as f32) + self.base;
            let on_lattice = (off - snapped).abs().max_element() < 1.0e-4;
            let (x, y, z) = (cell_of(off.x) - origin[0], cell_of(off.y) - origin[1], cell_of(off.z) - origin[2]);
            if !on_lattice || !grid.insert(x, y, z) {
                shapes.push((Pose::from_translation(off), SharedShape::cuboid(0.5, 0.5, 0.5)));
            }
        }
        let mut probes: Vec<[f32; 3]> = shapes.iter().map(|(pose, _)| pose.translation.to_array()).collect();
        let corner = Vec3::new(origin[0] as f32, origin[1] as f32, origin[2] as f32) + self.base - Vec3::splat(0.5);
        grid.drain_boxes(|min, size| {
            let half = Vec3::new(size[0] as f32, size[1] as f32, size[2] as f32) * 0.5;
            let centre = corner + Vec3::new(min[0] as f32, min[1] as f32, min[2] as f32) + half;
            let reach = (half - Vec3::splat(0.5)).max(Vec3::ZERO);
            for sx in [-1.0f32, 1.0] { for sy in [-1.0f32, 1.0] { for sz in [-1.0f32, 1.0] {
                probes.push((centre + reach * Vec3::new(sx, sy, sz)).to_array());
            }}}
            shapes.push((Pose::from_translation(centre), SharedShape::cuboid(half.x, half.y, half.z)));
        });
        if shapes.is_empty() { return None; }
        Some(BuiltPart { friction, restitution, shapes, mass_props: mass.finish(), probes })
    }
}

#[derive(Default)]
struct MassSum { mass: f32, moment: Vec3, inertia: [[f32; 3]; 3] }

impl MassSum {
    // parallel axis theorem about the collider origin, the com gets pulled out in finish()
    fn add_point_inertia(&mut self, p: Vec3, m: f32) {
        let d = p.length_squared();
        let v = p.to_array();
        for row in 0..3 { for col in 0..3 {
            self.inertia[row][col] += m * ((if row == col { d } else { 0.0 }) - v[row] * v[col]);
        }}
    }

    fn add_cube(&mut self, at: Vec3, m: f32) {
        self.mass += m;
        self.moment += at * m;
        self.add_point_inertia(at, m);
        for axis in 0..3 { self.inertia[axis][axis] += m / 6.0; }
    }

    fn add_props(&mut self, props: MassProperties, scale: f32) {
        let m = props.mass() * scale;
        if m <= 0.0 { return; }
        let com = props.local_com;
        self.mass += m;
        self.moment += com * m;
        self.add_point_inertia(com, m);
        let own = props.reconstruct_inertia_matrix();
        let cols = [own.x_axis, own.y_axis, own.z_axis];
        for col in 0..3 {
            let c = cols[col].to_array();
            for row in 0..3 { self.inertia[row][col] += c[row] * scale; }
        }
    }

    fn finish(mut self) -> MassProperties {
        if self.mass <= 0.0 {
            return MassProperties::new(Vec3::ZERO, 0.01, Vec3::splat(0.01 / 6.0));
        }
        let com = self.moment / self.mass;
        // back from the collider origin to the centre of mass
        let d = com.length_squared();
        let v = com.to_array();
        for row in 0..3 { for col in 0..3 {
            self.inertia[row][col] -= self.mass * ((if row == col { d } else { 0.0 }) - v[row] * v[col]);
        }}
        let i = self.inertia;
        let matrix = glam::Mat3::from_cols(
            Vec3::new(i[0][0], i[1][0], i[2][0]),
            Vec3::new(i[0][1], i[1][1], i[2][1]),
            Vec3::new(i[0][2], i[1][2], i[2][2]));
        MassProperties::with_inertia_matrix(com, self.mass, matrix)
    }
}

// 16^3 occupancy bits with the greedy box walk. the terrain mesher does the same walk through a hash
// set, which is fine for a few sections and not for a hull's thousand chunks
pub(crate) struct CellGrid { rows: [u16; 256], any: bool }

impl CellGrid {
    pub(crate) fn empty() -> Self { Self { rows: [0; 256], any: false } }

    // false when the cell was taken (two blocks in one cell, or outside the chunk)
    pub(crate) fn insert(&mut self, x: i32, y: i32, z: i32) -> bool {
        if !(0..CHUNK_SIZE).contains(&x) || !(0..CHUNK_SIZE).contains(&y) || !(0..CHUNK_SIZE).contains(&z) { return false; }
        let row = &mut self.rows[(y * CHUNK_SIZE + z) as usize];
        let bit = 1u16 << x;
        if *row & bit != 0 { return false; }
        *row |= bit;
        self.any = true;
        true
    }

    pub(crate) fn drain_boxes(&mut self, mut out: impl FnMut([i32; 3], [i32; 3])) {
        if !self.any { return; }
        for y in 0..CHUNK_SIZE { for z in 0..CHUNK_SIZE {
            loop {
                let row = self.rows[(y * CHUNK_SIZE + z) as usize];
                if row == 0 { break; }
                let x = row.trailing_zeros() as i32;
                let width = ((row >> x) as u32).trailing_ones() as i32;
                let mask = (((1u32 << width) - 1) << x) as u16;
                let fits = |rows: &[u16; 256], y: i32, z: i32|
                    rows[(y * CHUNK_SIZE + z) as usize] & mask == mask;
                let mut depth = 1;
                while z + depth < CHUNK_SIZE && fits(&self.rows, y, z + depth) { depth += 1; }
                let mut height = 1;
                'grow: while y + height < CHUNK_SIZE {
                    for dz in 0..depth {
                        if !fits(&self.rows, y + height, z + dz) { break 'grow; }
                    }
                    height += 1;
                }
                for dy in 0..height { for dz in 0..depth {
                    self.rows[((y + dy) * CHUNK_SIZE + z + dz) as usize] &= !mask;
                }}
                out([x, y, z], [width, height, depth]);
            }
        }}
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn greedy_walk_merges_a_solid_chunk_into_one_box() {
        let mut grid = CellGrid::empty();
        for x in 0..16 { for y in 0..16 { for z in 0..16 { assert!(grid.insert(x, y, z)); } } }
        let mut boxes = Vec::new();
        grid.drain_boxes(|min, size| boxes.push((min, size)));
        assert_eq!(boxes.len(), 1);
        assert_eq!(boxes[0].1, [16, 16, 16]);
    }

    // every box must cover exactly its own cells, in the axis order callers read: x, y, z
    #[test]
    fn greedy_boxes_cover_exactly_the_filled_cells_of_any_shape() {
        let mut seed = 0x9E3779B97F4A7C15u64;
        for density in [3u64, 10, 40, 75, 97] {
            let mut grid = CellGrid::empty();
            let mut filled = [false; 4096];
            for i in 0..4096usize {
                seed ^= seed << 13; seed ^= seed >> 7; seed ^= seed << 17;
                // layers and a tall column, so a mixed-up axis cannot pass by symmetry
                let (x, y, z) = ((i & 15) as i32, (i >> 8) as i32, ((i >> 4) & 15) as i32);
                if seed % 100 < density || y < 2 || (x == 3 && z == 9) {
                    filled[i] = true;
                    assert!(grid.insert(x, y, z));
                }
            }
            let mut covered = [false; 4096];
            grid.drain_boxes(|min, size| {
                for dx in 0..size[0] { for dy in 0..size[1] { for dz in 0..size[2] {
                    let i = (((min[1] + dy) * 16 + min[2] + dz) * 16 + min[0] + dx) as usize;
                    assert!(filled[i], "box {min:?} {size:?} covers an empty cell");
                    assert!(!covered[i], "box {min:?} {size:?} overlaps another");
                    covered[i] = true;
                }}}
            });
            assert_eq!(filled, covered);
        }
    }

    #[test]
    fn hull_mass_matches_the_per_cube_sum() {
        let offsets: Vec<[f32; 3]> = (0..64).flat_map(|x| (0..3).map(move |y| [x as f32 - 32.0, y as f32 + 0.25, 0.25])).collect();
        let book = HullBook::new(&offsets, offsets.iter().map(|_| HullCell::plain(2.0)).collect());
        let mut total = 0.0;
        let mut moment = Vec3::ZERO;
        for key in book.chunks.keys() {
            for part in book.build_chunk(*key, &offsets) {
                total += part.mass_props.mass();
                moment += part.mass_props.local_com * part.mass_props.mass();
            }
        }
        assert!((total - 2.0 * offsets.len() as f32).abs() < 1.0e-2, "mass {total}");
        let expected = offsets.iter().map(|o| Vec3::from(*o)).sum::<Vec3>() * 2.0;
        assert!((moment - expected).length() < 0.2, "com moment {moment} vs {expected}");
    }

    #[test]
    fn merged_boxes_cover_exactly_the_blocks_on_a_fractional_lattice() {
        let offsets: Vec<[f32; 3]> = (0..20).map(|x| [x as f32 + 0.37, -3.21, 7.5 - 0.11]).collect();
        let book = HullBook::new(&offsets, offsets.iter().map(|_| HullCell::plain(1.0)).collect());
        let mut volume = 0.0;
        let mut min_x = f32::INFINITY;
        for key in book.chunks.keys() {
            for part in book.build_chunk(*key, &offsets) {
                for (pose, shape) in &part.shapes {
                    let half = shape.as_cuboid().unwrap().half_extents;
                    volume += 8.0 * half.x * half.y * half.z;
                    min_x = min_x.min(pose.translation.x - half.x);
                    assert!((pose.translation.y + 3.21).abs() < 1.0e-3);
                }
            }
        }
        assert!((volume - 20.0).abs() < 1.0e-3);
        assert!((min_x - (0.37 - 0.5)).abs() < 1.0e-3, "min_x {min_x}");
    }

    #[test]
    fn swap_remove_keeps_indices_pointing_at_their_blocks() {
        let mut offsets: Vec<[f32; 3]> = (0..100).map(|x| [x as f32, 0.0, 0.0]).collect();
        let mut book = HullBook::new(&offsets, offsets.iter().map(|_| HullCell::plain(1.0)).collect());
        book.swap_remove(&offsets, 3);
        offsets.swap_remove(3);
        assert_eq!(book.find_exact(&offsets, [99.0, 0.0, 0.0]), Some(3));
        assert_eq!(book.find_cell(&offsets, [3, 0, 0]), None);
        assert_eq!(book.find_cell(&offsets, [50, 0, 0]), Some(50));
    }
}

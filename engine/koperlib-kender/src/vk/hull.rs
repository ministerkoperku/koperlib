// kender hull: baked chunk meshes for giant bodies. the instanced path pays per block per frame on the
// java side and per model per frame on the gpu side, which is the right trade for a car and hopeless
// for ten airliners. here a body is a list of 16^3 chunks baked once in the body's own space. moving
// the body rewrites one matrix. culling and level of detail cost a few nanoseconds per chunk right
// here in rust, and java does nothing per block per frame.
//
// memory: one vertex pool per body per layer (never one allocation per chunk, drivers cap those near
// 4096). chunks live at offsets inside it, a freed range goes back to the list after the gpu stopped
// reading it, and a full pool doubles by copying.

#[cfg(feature = "vk")]
use ash::vk;
#[cfg(feature = "vk")]
use std::collections::HashMap;
#[cfg(feature = "vk")]
use std::sync::Mutex;
#[cfg(feature = "vk")]
use super::buffer::GpuBuf;
#[cfg(feature = "vk")]
use super::KenderVkCtx;

// x y z w(own light) u16 | u v u16 | normal i8x4 | tint u8x4
pub const HULL_VERTEX_BYTES: usize = 20;
#[cfg(feature = "vk")]
pub const CHUNK_RECORD_BYTES: usize = 28; // origin vec3, center light vec2, packed block and sky corners
#[cfg(feature = "vk")]
const FREE_AFTER_FRAMES: u64 = 4;
#[cfg(feature = "vk")]
const MAX_QUADS: u32 = 1 << 17;
pub const LOD_LEVELS: usize = 4;
pub const LAYERS: usize = 3; // index = geo material: 0 cutout, 1 translucent, 2 solid
#[cfg(feature = "vk")]
const DRAW_ORDER: [usize; LAYERS] = [2, 0, 1];

#[cfg(feature = "vk")]
pub const HULL_VERT: &str = r#"
struct Push { vp: mat4x4<f32>, sky: f32, material: f32, has_lm: f32, pad2: f32, rot: vec4<f32> };
var<push_constant> pc: Push;
struct VsIn {
    @location(0) p: vec4<f32>,
    @location(1) uv: vec2<f32>,
    @location(2) n: vec4<f32>,
    @location(3) tint: vec4<f32>,
    @location(4) origin: vec3<f32>,
    @location(5) light: vec2<f32>,
    @location(6) corners: vec2<u32>,
};
struct VsOut {
    @builtin(position) clip: vec4<f32>,
    @location(0) uv: vec2<f32>,
    @location(1) light: vec2<f32>,
    @location(2) tint: vec3<f32>,
    @location(3) normal: vec3<f32>,
    @location(4) fogd: vec2<f32>,
    @location(5) vpos: vec3<f32>,
};
fn light_probe(levels: vec2<u32>, index: u32) -> vec2<f32> {
    return vec2<f32>((levels >> vec2<u32>(index * 4u)) & vec2<u32>(15u)) / 15.0;
}

fn host_light(levels: vec2<u32>, center: vec2<f32>, t: vec3<f32>) -> vec2<f32> {
    let bottom = mix(mix(light_probe(levels, 0u), light_probe(levels, 1u), t.x),
                     mix(light_probe(levels, 4u), light_probe(levels, 5u), t.x), t.z);
    let top = mix(mix(light_probe(levels, 2u), light_probe(levels, 3u), t.x),
                  mix(light_probe(levels, 6u), light_probe(levels, 7u), t.x), t.z);
    let mid = vec3<f32>(1.0) - 2.0 * abs(t - vec3<f32>(0.5));
    return mix(mix(bottom, top, t.y), center, mid.x * mid.y * mid.z);
}

@vertex
fn main(v: VsIn) -> VsOut {
    // positions are k/2048 blocks from 8 blocks below the chunk origin, so every whole block lands on
    // an exact value and chunks meet without cracks
    let offset = v.p.xyz * (65535.0 / 2048.0) - vec3<f32>(8.0);
    let local = offset + v.origin;
    var o: VsOut;
    o.clip = pc.vp * vec4<f32>(local, 1.0);
    o.fogd = kfog_dist(o.clip);
    o.vpos = kfog_view(o.clip);
    o.clip.y = -o.clip.y;
    o.uv = v.uv;
    // v.p.w is the light this block makes on its own, the host world knows nothing about it
    let sample_pos = clamp((offset + vec3<f32>(0.5)) / 16.0, vec3<f32>(0.0), vec3<f32>(1.0));
    let host = host_light(v.corners, v.light, sample_pos);
    o.light = vec2<f32>(max(host.x, v.p.w * (65535.0 / 15.0)), host.y);
    o.tint = v.tint.rgb;
    let q = pc.rot;
    let t = 2.0 * cross(q.xyz, v.n.xyz);
    o.normal = v.n.xyz + q.w * t + cross(q.xyz, t);
    return o;
}
"#;

#[cfg(feature = "vk")]
#[repr(C)]
#[derive(Clone, Copy)]
pub struct HullPush { pub vp: [f32; 16], pub sky: f32, pub material: f32, pub has_lm: f32, pub time: f32, pub rot: [f32; 4] }

#[cfg(feature = "vk")]
#[derive(Clone, Copy, Default)]
struct Range { first_vertex: u32, quads: u32 }

#[cfg(feature = "vk")]
struct Pool {
    buf: Option<GpuBuf>,
    cap_vertices: u32,
    tail: u32,
    free: Vec<(u32, u32)>,             // start, vertices
    pending: Vec<(u64, u32, u32)>,     // usable from frame, start, vertices
    atlas: vk::ImageView,
}

#[cfg(feature = "vk")]
impl Pool {
    fn new() -> Self {
        Self { buf: None, cap_vertices: 0, tail: 0, free: Vec::new(), pending: Vec::new(), atlas: vk::ImageView::null() }
    }

    fn reclaim(&mut self, frame: u64) {
        let mut i = 0;
        while i < self.pending.len() {
            if self.pending[i].0 <= frame {
                let (_, start, n) = self.pending.swap_remove(i);
                self.free.push((start, n));
            } else { i += 1; }
        }
    }

    unsafe fn alloc(&mut self, ctx: &KenderVkCtx, retire: &mut dyn FnMut(GpuBuf), vertices: u32) -> Option<u32> {
        if let Some(i) = self.free.iter().position(|f| f.1 >= vertices) {
            let (start, have) = self.free[i];
            if have == vertices { self.free.swap_remove(i); } else { self.free[i] = (start + vertices, have - vertices); }
            return Some(start);
        }
        if self.tail + vertices > self.cap_vertices {
            let new_cap = (self.tail + vertices).next_power_of_two().max(1 << 14);
            let bytes = new_cap as u64 * HULL_VERTEX_BYTES as u64;
            let fresh = match GpuBuf::new(&ctx.device, &ctx.mem_props, bytes, vk::BufferUsageFlags::VERTEX_BUFFER) {
                Ok(buf) => buf,
                Err(e) => {
                    crate::kerr(&format!("[Kender] hull vertex pool of {} MB refused ({e:?}), this body's chunks stay missing", bytes >> 20));
                    return None;
                }
            };
            if let Some(old) = self.buf.take() {
                std::ptr::copy_nonoverlapping(old.mapped_ptr(), fresh.mapped_ptr(), self.tail as usize * HULL_VERTEX_BYTES);
                retire(old);
            }
            self.buf = Some(fresh);
            self.cap_vertices = new_cap;
        }
        let start = self.tail;
        self.tail += vertices;
        Some(start)
    }
}

#[cfg(feature = "vk")]
#[derive(Clone, Copy)]
struct HullChunk {
    centre: [f32; 3],
    radius: f32,
    lod: u8,
    ranges: [[Range; LOD_LEVELS]; LAYERS],
}

#[cfg(feature = "vk")]
struct HullBody {
    parent: [f32; 16],
    rot: [f32; 4],
    centre: [f32; 3],
    radius: f32,
    chunks: HashMap<u32, HullChunk>,
    records: Option<GpuBuf>,
    record_cap: u32,
    pools: [Pool; LAYERS],
    has_pose: bool,
}

#[cfg(feature = "vk")]
pub struct HullStats { pub bodies: u32, pub chunks_drawn: u32, pub chunks_total: u32, pub quads_drawn: u64, pub vertex_bytes: u64 }

#[cfg(feature = "vk")]
#[derive(Default)]
struct HullState {
    bodies: HashMap<i64, HullBody>,
    index: Option<GpuBuf>,
    frame: u64,
    chunks_drawn: u32,
    chunks_total: u32,
    quads_drawn: u64,
    last_stats: (u32, u32, u64),
}

#[cfg(feature = "vk")]
static HULLS: Mutex<Option<HullState>> = Mutex::new(None);

#[cfg(feature = "vk")]
unsafe fn with_body<R>(id: i64, f: impl FnOnce(&mut HullBody, u64) -> R) -> Option<R> {
    let mut guard = HULLS.lock().unwrap();
    let state = guard.get_or_insert_with(HullState::default);
    let frame = state.frame;
    let body = state.bodies.entry(id).or_insert_with(|| HullBody {
        parent: [1.,0.,0.,0., 0.,1.,0.,0., 0.,0.,1.,0., 0.,0.,0.,1.],
        rot: [0., 0., 0., 1.],
        centre: [0.; 3],
        radius: 0.,
        chunks: HashMap::new(),
        records: None,
        record_cap: 0,
        pools: [Pool::new(), Pool::new(), Pool::new()],
        has_pose: false,
    });
    Some(f(body, frame))
}

/// Ranges of one chunk's bake. `vertices` is 4 per quad of 20 byte vertices.
#[cfg(feature = "vk")]
pub unsafe fn set_chunk_mesh(ctx: &KenderVkCtx, id: i64, slot: u32, lod: u32, layer: u32, atlas: i64,
                             vertices: &[u8]) -> i32 {
    use ash::vk::Handle;
    if lod as usize >= LOD_LEVELS || layer as usize >= LAYERS || vertices.len() % HULL_VERTEX_BYTES != 0
        || vertices.len() % (HULL_VERTEX_BYTES * 4) != 0 { return -2; }
    let count = (vertices.len() / HULL_VERTEX_BYTES) as u32;
    if count / 4 > MAX_QUADS {
        crate::kerr(&format!("[Kender] hull chunk of body {id} has {} quads, more than the {MAX_QUADS} a draw can index; it stays missing", count / 4));
        return -3;
    }
    with_body(id, |body, frame| {
        let pool = &mut body.pools[layer as usize];
        pool.reclaim(frame);
        if atlas != 0 { pool.atlas = vk::ImageView::from_raw(atlas as u64); }
        let mut start = 0u32;
        if count > 0 {
            let mut retire_buf = |old: GpuBuf| super::geo::retire_hull_buffer(old);
            start = match pool.alloc(ctx, &mut retire_buf, count) { Some(s) => s, None => return -4 };
            let dst = pool.buf.as_ref().unwrap().mapped_ptr().add(start as usize * HULL_VERTEX_BYTES);
            std::ptr::copy_nonoverlapping(vertices.as_ptr(), dst, vertices.len());
        }
        let Some(chunk) = body.chunks.get_mut(&slot) else { return -5 };
        let range = &mut chunk.ranges[layer as usize][lod as usize];
        if range.quads > 0 {
            pool.pending.push((frame + FREE_AFTER_FRAMES, range.first_vertex, range.quads * 4));
        }
        *range = Range { first_vertex: start, quads: count / 4 };
        0
    }).unwrap_or(-1)
}

/// Declares (or moves) a chunk slot. Its bake arrives through set_chunk_mesh.
#[cfg(feature = "vk")]
pub unsafe fn set_chunk(ctx: &KenderVkCtx, id: i64, slot: u32, origin: [f32; 3], centre: [f32; 3], radius: f32) -> i32 {
    // a world whose first kender geometry is a giant still needs the pipelines built
    if super::geo::ensure_ready(ctx).is_err() { return -6; }
    with_body(id, |body, _| {
        let need = slot + 1;
        if body.records.is_none() || need > body.record_cap {
            let cap = need.next_power_of_two().max(64);
            let bytes = cap as u64 * CHUNK_RECORD_BYTES as u64;
            let fresh = match GpuBuf::new(&ctx.device, &ctx.mem_props, bytes, vk::BufferUsageFlags::VERTEX_BUFFER) {
                Ok(buf) => buf,
                Err(e) => { crate::kerr(&format!("[Kender] hull chunk table refused ({e:?}), this body is not drawn")); return -4; }
            };
            std::ptr::write_bytes(fresh.mapped_ptr(), 0, bytes as usize);
            if let Some(old) = body.records.take() {
                std::ptr::copy_nonoverlapping(old.mapped_ptr(), fresh.mapped_ptr(), body.record_cap as usize * CHUNK_RECORD_BYTES);
                super::geo::retire_hull_buffer(old);
            }
            body.records = Some(fresh);
            body.record_cap = cap;
        }
        let record = body.records.as_ref().unwrap().mapped_ptr().add(slot as usize * CHUNK_RECORD_BYTES) as *mut f32;
        std::ptr::copy_nonoverlapping(origin.as_ptr(), record, 3);
        body.chunks.entry(slot).or_insert(HullChunk {
            centre, radius, lod: 0, ranges: [[Range::default(); LOD_LEVELS]; LAYERS],
        });
        if let Some(chunk) = body.chunks.get_mut(&slot) { chunk.centre = centre; chunk.radius = radius; }
        0
    }).unwrap_or(-1)
}

/// Host light (level / 15) per chunk, written in place. A frame of tearing on one chunk's light
/// is not visible, and it spares a staging dance for numbers that change a few times a second.
#[cfg(feature = "vk")]
pub unsafe fn set_chunk_light(id: i64, slot: u32, block: f32, sky: f32) {
    let uniform = |level: f32| (level.clamp(0.0, 1.0) * 15.0).round() as u32 * 0x1111_1111;
    set_chunk_light_probes(id, slot, block, sky, uniform(block), uniform(sky));
}

#[cfg(feature = "vk")]
pub unsafe fn set_chunk_light_probes(id: i64, slot: u32, block: f32, sky: f32, block_corners: u32, sky_corners: u32) {
    with_body(id, |body, _| {
        if slot >= body.record_cap { return; }
        let Some(records) = body.records.as_ref() else { return };
        let record = records.mapped_ptr().add(slot as usize * CHUNK_RECORD_BYTES) as *mut f32;
        *record.add(3) = block;
        *record.add(4) = sky;
        let packed = record.cast::<u32>();
        *packed.add(5) = block_corners;
        *packed.add(6) = sky_corners;
    });
}

#[cfg(feature = "vk")]
pub unsafe fn set_chunk_lod(id: i64, slot: u32, lod: u32) {
    with_body(id, |body, _| {
        // anything past the last level means past the draw distance: not drawn, its ranges stay
        if let Some(chunk) = body.chunks.get_mut(&slot) { chunk.lod = (lod as usize).min(LOD_LEVELS) as u8; }
    });
}

#[cfg(feature = "vk")]
pub unsafe fn remove_chunk(id: i64, slot: u32) {
    with_body(id, |body, frame| {
        let Some(chunk) = body.chunks.remove(&slot) else { return };
        for (layer, ranges) in chunk.ranges.iter().enumerate() {
            for range in ranges {
                if range.quads > 0 {
                    body.pools[layer].pending.push((frame + FREE_AFTER_FRAMES, range.first_vertex, range.quads * 4));
                }
            }
        }
    });
}

/// One call per body per frame: the only thing that moves when a titan flies.
#[cfg(feature = "vk")]
pub unsafe fn set_pose(id: i64, parent: &[f32], rot: [f32; 4], centre: [f32; 3], radius: f32) {
    with_body(id, |body, _| {
        body.parent.copy_from_slice(&parent[..16]);
        body.rot = rot;
        body.centre = centre;
        body.radius = radius;
        body.has_pose = true;
    });
}

#[cfg(feature = "vk")]
pub unsafe fn remove_body(id: i64) {
    let mut guard = HULLS.lock().unwrap();
    let Some(state) = guard.as_mut() else { return };
    let Some(body) = state.bodies.remove(&id) else { return };
    if let Some(records) = body.records { super::geo::retire_hull_buffer(records); }
    for pool in body.pools { if let Some(buf) = pool.buf { super::geo::retire_hull_buffer(buf); } }
}

#[cfg(feature = "vk")]
pub unsafe fn remove_all() {
    let ids: Vec<i64> = HULLS.lock().unwrap().as_ref().map(|s| s.bodies.keys().copied().collect()).unwrap_or_default();
    for id in ids { remove_body(id); }
}

// the index pattern of a quad is the same everywhere, so every chunk shares one buffer
#[cfg(feature = "vk")]
unsafe fn ensure_index(ctx: &KenderVkCtx, state: &mut HullState) -> bool {
    if state.index.is_some() { return true; }
    let mut data: Vec<u32> = Vec::with_capacity(MAX_QUADS as usize * 6);
    for q in 0..MAX_QUADS {
        let v = q * 4;
        data.extend_from_slice(&[v, v + 1, v + 2, v + 2, v + 3, v]);
    }
    let bytes = (data.len() * 4) as u64;
    let Ok(buf) = GpuBuf::new(&ctx.device, &ctx.mem_props, bytes, vk::BufferUsageFlags::INDEX_BUFFER) else {
        crate::kerr("[Kender] hull index buffer refused, giant bodies are not drawn");
        return false;
    };
    std::ptr::copy_nonoverlapping(data.as_ptr() as *const u8, buf.mapped_ptr(), bytes as usize);
    state.index = Some(buf);
    true
}

#[cfg(feature = "vk")]
fn transform(m: &[f32; 16], p: [f32; 3]) -> [f32; 3] {
    [m[0]*p[0] + m[4]*p[1] + m[8]*p[2] + m[12],
     m[1]*p[0] + m[5]*p[1] + m[9]*p[2] + m[13],
     m[2]*p[0] + m[6]*p[1] + m[10]*p[2] + m[14]]
}

#[cfg(feature = "vk")]
#[inline]
fn sphere_visible(planes: &[[f32; 4]; 6], c: [f32; 3], r: f32) -> bool {
    planes.iter().all(|p| p[0]*c[0] + p[1]*c[1] + p[2]*c[2] + p[3] > -r)
}

/// What the owning draw hands over: pipelines per layer, and how to bind a texture.
#[cfg(feature = "vk")]
pub struct HullPipes { pub layout: vk::PipelineLayout, pub by_layer: [vk::Pipeline; LAYERS], pub has_lm: f32, pub sky: f32, pub time: f32 }

/// Records every visible chunk. No state changes per chunk beyond the draw itself: pipeline and atlas
/// go per layer, the pose per body. `planes` are normalised, in origin-relative world space.
#[cfg(feature = "vk")]
pub unsafe fn draw(ctx: &KenderVkCtx, cmd: vk::CommandBuffer, vp: &[f32; 16], planes: &[[f32; 4]; 6], pipes: &HullPipes,
                   bind_texture: &mut dyn FnMut(vk::ImageView)) {
    let mut guard = HULLS.lock().unwrap();
    let Some(state) = guard.as_mut() else { return };
    state.frame += 1;
    state.last_stats = (state.chunks_drawn, state.chunks_total, state.quads_drawn);
    state.chunks_drawn = 0;
    state.chunks_total = 0;
    state.quads_drawn = 0;
    if state.bodies.is_empty() || !ensure_index(ctx, state) { return; }
    let index = state.index.as_ref().unwrap().buf;
    ctx.device.cmd_bind_index_buffer(cmd, index, 0, vk::IndexType::UINT32);

    let (mut drawn, mut total, mut quads) = (0u32, 0u32, 0u64);
    for layer in DRAW_ORDER {
        let pipe = pipes.by_layer[layer];
        if pipe == vk::Pipeline::null() { continue; }
        let mut pipe_bound = false;
        let mut bound_atlas = vk::ImageView::null();
        for body in state.bodies.values() {
            if !body.has_pose { continue; }
            let pool = &body.pools[layer];
            let (Some(pool_buf), Some(records)) = (pool.buf.as_ref(), body.records.as_ref()) else { continue };
            if pool.atlas == vk::ImageView::null() { continue; }
            total += body.chunks.len() as u32;
            if !sphere_visible(planes, body.centre, body.radius) { continue; }
            let mut bound_body = false;
            for (slot, chunk) in &body.chunks {
                if chunk.lod as usize >= LOD_LEVELS { continue; }
                let range = chunk.ranges[layer][chunk.lod as usize];
                if range.quads == 0 { continue; }
                if !sphere_visible(planes, transform(&body.parent, chunk.centre), chunk.radius) { continue; }
                if !bound_body {
                    if !pipe_bound {
                        ctx.device.cmd_bind_pipeline(cmd, vk::PipelineBindPoint::GRAPHICS, pipe);
                        pipe_bound = true;
                    }
                    if bound_atlas != pool.atlas {
                        bind_texture(pool.atlas);
                        bound_atlas = pool.atlas;
                    }
                    let push = HullPush {
                        vp: super::geo::mat4_mul_pub(vp, &body.parent),
                        sky: pipes.sky, material: layer as f32, has_lm: pipes.has_lm, time: pipes.time, rot: body.rot,
                    };
                    ctx.device.cmd_push_constants(cmd, pipes.layout,
                        vk::ShaderStageFlags::VERTEX | vk::ShaderStageFlags::FRAGMENT, 0,
                        std::slice::from_raw_parts(&push as *const HullPush as *const u8, std::mem::size_of::<HullPush>()));
                    ctx.device.cmd_bind_vertex_buffers(cmd, 0, &[pool_buf.buf, records.buf], &[0, 0]);
                    bound_body = true;
                }
                ctx.device.cmd_draw_indexed(cmd, range.quads * 6, 1, 0, range.first_vertex as i32, *slot);
                drawn += 1;
                quads += range.quads as u64;
            }
        }
    }
    state.chunks_drawn = drawn;
    state.chunks_total = total;
    state.quads_drawn = quads;
}

#[cfg(feature = "vk")]
pub fn any_body() -> bool {
    HULLS.lock().unwrap().as_ref().is_some_and(|s| !s.bodies.is_empty())
}

/// [bodies, chunks drawn, chunks considered, quads drawn, vertex megabytes] of the last finished frame.
#[cfg(feature = "vk")]
pub fn stats(out: &mut [i64; 5]) {
    let guard = HULLS.lock().unwrap();
    let Some(state) = guard.as_ref() else { return };
    out[0] = state.bodies.len() as i64;
    out[1] = state.chunks_drawn as i64;
    out[2] = state.chunks_total as i64;
    out[3] = state.quads_drawn as i64;
    let mut bytes = 0u64;
    for body in state.bodies.values() {
        for pool in &body.pools { bytes += pool.cap_vertices as u64 * HULL_VERTEX_BYTES as u64; }
    }
    out[4] = (bytes >> 20) as i64;
}

#[cfg(all(test, feature = "vk"))]
mod tests {
    use super::*;

    #[test]
    fn hull_vertex_shader_compiles() {
        crate::vk::pipeline::compile_wgsl(&crate::vk::geo::with_fog(HULL_VERT)).expect("HULL_VERT");
    }

    #[test]
    fn a_sphere_behind_a_plane_is_culled() {
        let planes = [[1.0, 0.0, 0.0, 0.0]; 6];
        assert!(sphere_visible(&planes, [5.0, 0.0, 0.0], 1.0));
        assert!(sphere_visible(&planes, [-0.5, 0.0, 0.0], 1.0));
        assert!(!sphere_visible(&planes, [-5.0, 0.0, 0.0], 1.0));
    }
}

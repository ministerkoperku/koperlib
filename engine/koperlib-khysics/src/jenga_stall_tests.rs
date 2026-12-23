// KL-133: planks that report a fall speed while their pose barely moves. same tower and same pulls as the
// jenga trailer scene, no game around it. a stalled step: the engine says over 10 b/s and the pose covered less
// than a quarter of that.
use super::*;

const LAYERS: usize = 18;

fn tower(ccd: bool) -> (KhysWorld, Vec<(i64, RigidBodyHandle)>) {
    let mut w = KhysWorld::new();
    let (sy, ly) = (sections::sec_coord(-1), sections::sec_local(-1));
    for sx in -4..=4 { for sz in -4..=4 {
        let mut bits = Box::new([0u64; 64]);
        for lz in 0..16 { for lx in 0..16 {
            let idx = ((ly * 16 + lz) * 16 + lx) as usize;
            bits[idx >> 6] |= 1u64 << (idx & 63);
        }}
        w.sections.upload([sx, sy, sz], bits, 0);
        for up in 1..=4 { w.sections.upload([sx, sy + up, sz], Box::new([0u64; 64]), 0); }
    }}
    let mut bodies = Vec::new();
    for layer in 0..LAYERS {
        for slot in -1i32..=1 {
            let along = layer % 2 == 0;
            let (hx, hz) = if along { (3, 9) } else { (9, 3) };
            let mut offsets = Vec::new();
            for x in 0..hx { for y in 0..2 { for z in 0..hz {
                offsets.push([x as f32 - (hx / 2) as f32, y as f32 - 0.5, z as f32 - (hz / 2) as f32]);
            }}}
            let id = (layer * 3) as i64 + (slot + 2) as i64;
            let shift = (slot * 3) as f32;
            let at = if along { [shift + 0.5, 1.0 + 2.0 * layer as f32, 0.5] } else { [0.5, 1.0 + 2.0 * layer as f32, shift + 0.5] };
            w.spawn_kontraktion_from_offsets(id, offsets.clone(), &vec![1.0; offsets.len()], 0, at);
            let handle = w.kontras[&id].body;
            w.bodies.get_mut(handle).unwrap().enable_ccd(ccd);
            bodies.push((id, handle));
        }
    }
    (w, bodies)
}

struct Run { stalled_steps: usize, bodies_stalled: usize, peak: f32, longest: usize, floating: usize }

fn run(ccd: bool) -> Run {
    let (mut w, bodies) = tower(ccd);
    for _ in 0..240 { w.step(1.0 / 60.0); }
    let mut seen = std::collections::HashSet::new();
    let (mut stalled_steps, mut peak, mut longest) = (0usize, 0f32, 0usize);
    let mut streak = vec![0usize; bodies.len()];
    let mut last: Vec<Vec3> = bodies.iter().map(|(_, h)| w.bodies[*h].translation()).collect();
    let pulls: [(usize, i32); 6] = [(12, 1), (8, 1), (4, 1), (8, 0), (4, 2), (4, 0)];
    let total = pulls.len() * 90 * 3 + 2400;
    for step in 0..total {
        // the scene moves one plank 0.2 blocks per server tick, one tick is three steps
        let phase = step / 3;
        if step % 3 == 0 && phase / 90 < pulls.len() && phase % 90 < 55 {
            let (layer, slot) = pulls[phase / 90];
            let id = (layer * 3) as i64 + (slot + 1) as i64;
            let handle = w.kontras[&id].body;
            let (t, r) = (w.bodies[handle].translation(), *w.bodies[handle].rotation());
            w.set_transform(id, [t.x, t.y, t.z - 0.2], [r.x, r.y, r.z, r.w]);
        }
        w.step(1.0 / 60.0);
        for (i, (id, h)) in bodies.iter().enumerate() {
            let b = &w.bodies[*h];
            let (t, speed) = (b.translation(), b.linvel().length());
            let moved = (t - last[i]).length() * 60.0;
            last[i] = t;
            peak = peak.max(speed);
            if speed > 10.0 && moved < 0.25 * speed {
                stalled_steps += 1;
                streak[i] += 1;
                longest = longest.max(streak[i]);
                seen.insert(*id);
            } else {
                streak[i] = 0;
            }
        }
    }
    let floating = bodies.iter().filter(|(_, h)| {
        let b = &w.bodies[*h];
        b.linvel().length() > 5.0 && b.translation().y > 1.5
    }).count();
    Run { stalled_steps, bodies_stalled: seen.len(), peak, longest, floating }
}

fn report(tag: &str, r: &Run) {
    println!("{tag}: stalled body-steps {}, bodies {}, longest {} steps, peak speed {:.1} b/s, still 'falling' at the end {}",
        r.stalled_steps, r.bodies_stalled, r.longest, r.peak, r.floating);
}

#[test]
fn jenga_stall_ccd_on_against_off() {
    let (on, off) = (run(true), run(false));
    report("ccd on ", &on);
    report("ccd off", &off);
    // a real hit may hold a plank for a few steps. a tenth of a second is plenty, longer is hanging in the air
    assert!(on.longest <= 6, "planks stall in the air with ccd on: {} steps", on.longest);
}

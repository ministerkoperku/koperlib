// khysics bench. not a test, a stopwatch: every scenario prints step timings plus the numbers that
// say whether the physics is still sane (joint slip, worst speed). seeded, so a bad run replays.
//
//   cargo test -p koperlib-khysics --release bench_ -- --ignored --nocapture --test-threads=1
//
// KHYS_BENCH_SCALE=2 doubles the body/block counts. KHYS_BENCH_SEED picks the stress seed.
// the bench_dropped_* repros take EXP=<knob,...> (solver params), BODY=<toggle,...>, EXTRA=<n>,
// TALL=1 and MASS=<m> to poke at a landing without recompiling
use super::*;

fn scale() -> usize {
    std::env::var("KHYS_BENCH_SCALE").ok().and_then(|s| s.parse().ok()).unwrap_or(1).max(1)
}

fn seed() -> u64 {
    std::env::var("KHYS_BENCH_SEED").ok().and_then(|s| s.parse().ok()).unwrap_or(0x6b6f706572)
}

// xorshift64*, good enough to throw blocks around and fully reproducible
struct Rng(u64);
impl Rng {
    fn next(&mut self) -> u64 {
        self.0 ^= self.0 >> 12; self.0 ^= self.0 << 25; self.0 ^= self.0 >> 27;
        self.0.wrapping_mul(0x2545F4914F6CDD1D)
    }
    fn range(&mut self, lo: i32, hi: i32) -> i32 { lo + (self.next() % (hi - lo + 1) as u64) as i32 }
}

struct Timing { samples: Vec<f64>, worst: (usize, [f32; 6]) }
impl Timing {
    fn new() -> Self { Self { samples: Vec::new(), worst: (0, [0.0; 6]) } }
    fn step(&mut self, world: &mut KhysWorld) {
        let t = std::time::Instant::now();
        world.step(1.0 / 60.0);
        self.samples.push(t.elapsed().as_secs_f64() * 1000.0);
        if world.profile_last[0] > self.worst.1[0] { self.worst = (self.samples.len() - 1, world.profile_last); }
    }
    fn report(&self, name: &str, extra: &str) {
        let mut s = self.samples.clone();
        s.sort_by(|a, b| a.partial_cmp(b).unwrap());
        let n = s.len().max(1);
        let avg = s.iter().sum::<f64>() / n as f64;
        let p99 = s[(n * 99 / 100).min(n - 1)];
        let max = s.last().copied().unwrap_or(0.0);
        println!("[bench] {name:<28} steps={n:<5} avg={avg:7.3}ms p99={p99:7.3}ms max={max:7.3}ms {extra}");
        // a spike worth a dropped frame gets its own line: which step, and which phase ate it
        let (at, w) = self.worst;
        if w[0] > 4.0 {
            println!("[bench]   worst step #{at}: sections={:.2} fluid+aero+push={:.2} rapier={:.2} project={:.2} post={:.2}", w[1], w[2], w[3], w[4], w[5]);
        }
    }
}

// last 60-step average of khysics' own stopwatch: where the step time goes, rapier or around it
fn stages(world: &KhysWorld) -> String {
    let p = world.profile_out;
    format!("| sections={:.3} fluid+aero+push={:.3} rapier={:.3} project={:.3} post={:.3}", p[1], p[2], p[3], p[4], p[5])
}

fn flat_ground(world: &mut KhysWorld, wy: i32, half_sections: i32) {
    let sy = sections::sec_coord(wy);
    let ly = sections::sec_local(wy);
    for sx in -half_sections..=half_sections { for sz in -half_sections..=half_sections {
        let mut bits = Box::new([0u64; 64]);
        for lz in 0..16 { for lx in 0..16 {
            let idx = ((ly * 16 + lz) * 16 + lx) as usize;
            bits[idx >> 6] |= 1u64 << (idx & 63);
        }}
        world.sections.upload([sx, sy, sz], bits, 0);
    }}
}

fn speed_of(world: &KhysWorld, id: i64) -> f32 {
    let b = world.bodies.get(world.kontras[&id].body).unwrap();
    let v = b.linvel();
    Vec3::new(v.x, v.y, v.z).length()
}

fn finite(world: &KhysWorld) -> bool {
    world.kontras.values().all(|k| {
        let b = world.bodies.get(k.body).unwrap();
        let (t, v) = (b.translation(), b.linvel());
        t.x.is_finite() && t.y.is_finite() && t.z.is_finite() && v.x.is_finite()
    })
}

// world-space anchor of a body-local point
fn anchor(world: &KhysWorld, id: i64, local: Vec3) -> Vec3 {
    let b = world.bodies.get(world.kontras[&id].body).unwrap();
    let (t, q) = (b.translation(), b.rotation());
    Vec3::new(t.x, t.y, t.z) + Quat::from_xyzw(q.x, q.y, q.z, q.w) * local
}

fn small_body_layout(n: usize, piled: bool) -> (i32, impl Iterator<Item = [f32; 3]>) {
    let layers = if piled { 4 } else { 1 };
    let side = (n.div_ceil(layers) as f32).sqrt().ceil() as usize;
    let spacing = if piled { 4.0 } else { 2.5 };
    let half_width = (side - 1) as f32 * spacing * 0.5;
    let half_sections = ((half_width + 4.0) / 16.0).ceil() as i32;
    let positions = (0..n).map(move |i| {
        let layer = i / (side * side);
        let x = (i % side) as f32 * spacing - half_width + layer as f32 * 0.125;
        let z = (i / side % side) as f32 * spacing - half_width;
        let y = if piled { 102.0 + layer as f32 * 4.0 } else { 102.0 + (i % 3) as f32 * 2.0 };
        [x, y, z]
    });
    (half_sections, positions)
}

const SMALL_BODY_OFFSETS: [[f32; 3]; 3] = [[0.0, 0.0, 0.0], [1.0, 0.0, 0.0], [0.0, 1.0, 0.0]];

// small separate builds raining onto the ground. broadphase + contact solver load
#[test]
#[ignore]
fn bench_many_bodies() {
    let n = 256 * scale();
    let mut world = KhysWorld::new();
    let piled = std::env::var_os("KHYS_BENCH_PILES").is_some();
    let (half_sections, positions) = small_body_layout(n, piled);
    flat_ground(&mut world, 99, half_sections);
    for (i, position) in positions.enumerate() {
        world.spawn_kontraktion_from_offsets(
            i as i64 + 1, SMALL_BODY_OFFSETS.to_vec(), &[1.0, 1.0, 1.0], 0, position);
    }
    let mut penetration = Vec::new();
    let mut falling = Timing::new();
    for _ in 0..120 {
        falling.step(&mut world);
        if piled { penetration.push(max_body_penetration(&world)); }
    }
    falling.report(&format!("many_bodies x{n} drop"), &format!(
        "{}{}", stages(&world), penetration_report(&mut penetration),
    ));
    penetration.clear();
    let mut settling = Timing::new();
    for _ in 0..240 {
        settling.step(&mut world);
        if piled { penetration.push(max_body_penetration(&world)); }
    }
    let worst = (1..=n as i64).map(|id| speed_of(&world, id)).fold(0.0f32, f32::max);
    let [_, awake, _, contacts] = world.load_counts();
    settling.report(&format!("many_bodies x{n} settling"), &format!(
        "awake={awake:.0} contacts={contacts:.0} worst_speed={worst:.3} finite={} {}{}",
        finite(&world), stages(&world), penetration_report(&mut penetration),
    ));
    assert!(finite(&world));
    assert!(world.kontras.values().all(|k| world.bodies[k.body].translation().y > 99.0));
}

fn penetration_report(samples: &mut [f32]) -> String {
    if samples.is_empty() { return String::new(); }
    samples.sort_unstable_by(f32::total_cmp);
    let p99 = samples[(samples.len() * 99 / 100).min(samples.len() - 1)];
    let max = samples[samples.len() - 1];
    format!(" | body/body penetration p99={p99:.4} max={max:.4} blocks")
}

// Re-query known collision pairs at their end-of-step poses, outside the timed step.
fn max_body_penetration(world: &KhysWorld) -> f32 {
    let mut max_depth: f32 = 0.0;
    for pair in world.narrow_phase.contact_pairs() {
        let first = &world.colliders[pair.collider1];
        let second = &world.colliders[pair.collider2];
        let (Some(a), Some(b)) = (first.parent(), second.parent()) else { continue };
        if a == b || !world.bodies[a].is_dynamic() || !world.bodies[b].is_dynamic() { continue; }
        if let Ok(Some(contact)) = rapier3d::parry::query::contact(
            first.position(), first.shape(), second.position(), second.shape(), 0.0,
        ) {
            max_depth = max_depth.max(-contact.dist);
        }
    }
    max_depth
}

#[test]
#[ignore]
fn bench_many_bodies_worker() {
    use std::time::{Duration, Instant};

    let n = 256 * scale();
    let (half_sections, positions) = small_body_layout(n, true);
    let world = crate::koper_khysics_create_world();
    let snapshot = crate::get_snapshot(world).unwrap();
    let mut bits = [0; 64];
    let layer = sections::sec_local(99) as usize * 4;
    bits[layer..layer + 4].fill(u64::MAX);
    for x in -half_sections..=half_sections {
        for z in -half_sections..=half_sections {
            crate::koper_khysics_upload_section(world, x, sections::sec_coord(99), z, bits.as_ptr());
        }
    }
    let queued = Instant::now();
    for [x, y, z] in positions {
        crate::koper_khysics_spawn_kontraktion_offsets(
            world, SMALL_BODY_OFFSETS.as_flattened().as_ptr(), [1.0; 3].as_ptr(), 3, 0, x, y, z,
        );
    }

    let mut first_snapshot = None;
    let mut last_snapshot = None;
    let mut gaps = Vec::new();
    let mut heartbeat = queued;
    while let Some(time_left) = Duration::from_secs(8).checked_sub(queued.elapsed()) {
        let now = Instant::now();
        if now >= heartbeat {
            crate::koper_khysics_heartbeat(world);
            heartbeat = now + Duration::from_millis(50);
        }
        if let Ok(snap) = snapshot.try_read() {
            if snap.kontras.len() == n {
                let observed = (snap.step, Instant::now());
                first_snapshot.get_or_insert(observed);
                if let Some((previous_step, previous_time)) = last_snapshot {
                    if snap.step > previous_step {
                        gaps.push(observed.1.duration_since(previous_time));
                    }
                }
                if last_snapshot.is_none_or(|(previous_step, _)| snap.step > previous_step) {
                    last_snapshot = Some(observed);
                }
            }
        }
        std::thread::sleep(time_left.min(Duration::from_millis(1)));
    }
    let mut lag = [0.0; crate::LAG_LEN];
    crate::koper_khysics_lag(world, lag.as_mut_ptr(), lag.len() as i32);
    crate::koper_khysics_destroy_world(world);

    let (first_step, first_time) = first_snapshot.expect("no snapshot with all bodies");
    let (last_step, last_time) = last_snapshot.unwrap();
    assert!(last_step > first_step && !gaps.is_empty());
    gaps.sort_unstable();
    let p99 = gaps[(gaps.len() * 99 / 100).min(gaps.len() - 1)];
    let hz = (last_step - first_step) as f64 / (last_time - first_time).as_secs_f64();
    println!("[bench] worker x{n} spawn_to_snapshot={:.1}ms rate={hz:.2}Hz snapshot_gap_p99={:.2}ms max={:.2}ms slow_reports={:.0} last_slow_rate={:.0}%",
        (first_time - queued).as_secs_f64() * 1000.0, p99.as_secs_f64() * 1000.0,
        gaps.last().unwrap().as_secs_f64() * 1000.0, lag[0], lag[1]);
}

// one big flat build. one body, thousands of block colliders that all touch each other
#[test]
#[ignore]
fn bench_big_build() {
    let edge = 24 * scale().min(3);
    let mut offsets = Vec::new();
    for x in 0..edge { for z in 0..edge { for y in 0..2 {
        offsets.push([x as f32 - edge as f32 / 2.0, y as f32, z as f32 - edge as f32 / 2.0]);
    }}}
    let blocks = offsets.len();
    let masses = vec![1.0; blocks];
    let mut world = KhysWorld::new();
    flat_ground(&mut world, 99, 3);
    world.spawn_kontraktion_from_offsets(1, offsets, &masses, 0, [0.0, 101.5, 0.0]);
    let mut falling = Timing::new();
    for _ in 0..90 { falling.step(&mut world); }
    let mut sliding = Timing::new();
    // shove it so it stays awake and keeps grinding against the terrain
    for _ in 0..240 {
        if let Some(b) = world.bodies.get_mut(world.kontras[&1].body) {
            b.set_linvel(Vec3::new(3.0, b.linvel().y, 0.0), true);
        }
        sliding.step(&mut world);
    }
    falling.report(&format!("big_build {blocks} blocks drop"), &stages(&world));
    sliding.report(&format!("big_build {blocks} blocks slide"), &(format!("finite={}", finite(&world)) + " " + &stages(&world)));
}

// koper's block-bearing-block rigs, standing in a touching grid with spinning motors. measures the
// step time AND how far each bearing's anchors drift apart (the rozjazd)
#[test]
#[ignore]
fn bench_joint_rigs() {
    let n = 64 * scale();
    let mut world = KhysWorld::new();
    flat_ground(&mut world, 99, 3);
    let side = (n as f32).sqrt().ceil() as usize;
    for i in 0..n {
        let (base, head) = (i as i64 * 2 + 1, i as i64 * 2 + 2);
        let (x, z) = ((i % side) as f32 - side as f32 / 2.0, (i / side) as f32 - side as f32 / 2.0);
        world.spawn_kontraktion_from_offsets(
            base, vec![[0.0, 0.0, 0.0], [0.0, 1.0, 0.0]], &[4.0, 4.0], 0, [x, 100.5, z]);
        world.spawn_kontraktion_from_offsets(
            head, vec![[0.0, 0.0, 0.0]], &[4.0], 0, [x, 102.5625, z]);
        world.process_cmd(PhysicsCmd::CreateRevoluteJoint {
            joint_id: 600 + i as i64, a: base, b: head,
            anchor_a: [0.0, 1.5625, 0.0], anchor_b: [0.0, -0.5, 0.0], axis: [0.0, 1.0, 0.0],
        });
        world.process_cmd(PhysicsCmd::JointSetMotor {
            joint_id: 600 + i as i64, target_vel: if i % 2 == 0 { 4.0 } else { -4.0 }, max_force: 200.0,
        });
    }
    let mut t = Timing::new();
    let (mut slip, mut speed) = (0.0f32, 0.0f32);
    for step in 0..360 {
        t.step(&mut world);
        if step % 10 == 0 {
            for i in 0..n as i64 {
                let a = anchor(&world, i * 2 + 1, Vec3::new(0.0, 1.5625, 0.0));
                let b = anchor(&world, i * 2 + 2, Vec3::new(0.0, -0.5, 0.0));
                slip = slip.max((a - b).length());
                speed = speed.max(speed_of(&world, i * 2 + 1));
            }
        }
    }
    t.report(&format!("joint_rigs x{n} motors"),
        &(format!("max_slip={slip:.4} worst_base_speed={speed:.3} finite={}", finite(&world)) + " " + &stages(&world)));
}

// a hanging chain of bearings, gravity pulling it straight. the anchor drift is the number to watch
#[test]
#[ignore]
fn bench_joint_chain() {
    let parts = 24i64;
    let mut world = KhysWorld::new();
    world.spawn_kontraktion_from_offsets(1, vec![[0.0, 0.0, 0.0]], &[400.0], 0, [0.0, 100.0, 0.0]);
    if let Some(b) = world.bodies.get_mut(world.kontras[&1].body) { b.set_body_type(RigidBodyType::Fixed, true); }
    for i in 1..parts {
        world.spawn_kontraktion_from_offsets(i + 1, vec![[0.0, 0.0, 0.0]], &[8.0], 0, [i as f32, 100.0, 0.0]);
    }
    for i in 0..parts - 1 {
        world.process_cmd(PhysicsCmd::CreateRevoluteJoint {
            joint_id: 70 + i, a: i + 1, b: i + 2,
            anchor_a: [0.5, 0.0, 0.0], anchor_b: [-0.5, 0.0, 0.0], axis: [0.0, 0.0, 1.0],
        });
    }
    let mut t = Timing::new();
    let mut slip = 0.0f32;
    for _ in 0..480 {
        t.step(&mut world);
        for i in 0..parts - 1 {
            let a = anchor(&world, i + 1, Vec3::new(0.5, 0.0, 0.0));
            let b = anchor(&world, i + 2, Vec3::new(-0.5, 0.0, 0.0));
            slip = slip.max((a - b).length());
        }
    }
    t.report(&format!("joint_chain {parts} links swing"), &(format!("max_slip={slip:.4} finite={}", finite(&world)) + " " + &stages(&world)));
}

// one body on the ground, random blocks bolted on every few steps until a step blows the budget,
// the body flies off or something goes NaN. prints the block count it died at and the seed
#[test]
#[ignore]
fn bench_stress_random_blocks() {
    let seed = seed();
    let mut rng = Rng(seed);
    let mut world = KhysWorld::new();
    flat_ground(&mut world, 99, 3);
    world.spawn_kontraktion_from_offsets(1, vec![[0.0, 0.0, 0.0]], &[1.0], 0, [0.0, 100.5, 0.0]);
    let mut placed: HashSet<[i32; 3]> = HashSet::new();
    placed.insert([0, 0, 0]);
    let mut t = Timing::new();
    let budget_ms = 50.0;
    let limit = 4000 * scale();
    let mut verdict = format!("survived {limit} blocks");
    let mut slow_steps = 0;
    while placed.len() < limit {
        // grow from a random existing block so the build stays one connected lump
        let from = *placed.iter().nth(rng.next() as usize % placed.len()).unwrap();
        let dir = [[1, 0, 0], [-1, 0, 0], [0, 1, 0], [0, 0, 1], [0, 0, -1]][rng.range(0, 4) as usize];
        let cell = [from[0] + dir[0], (from[1] + dir[1]).min(12), from[2] + dir[2]];
        if !placed.insert(cell) { continue; }
        world.process_cmd(PhysicsCmd::AddBlock {
            id: 1, offset: [cell[0] as f32, cell[1] as f32, cell[2] as f32], mass: rng.range(1, 8) as f32,
        });
        if placed.len() % 4 == 0 {
            t.step(&mut world);
            let last = *t.samples.last().unwrap();
            slow_steps = if last > budget_ms { slow_steps + 1 } else { 0 };
            if slow_steps >= 3 { verdict = format!("3 steps over {budget_ms}ms at {} blocks", placed.len()); break; }
            if !finite(&world) { verdict = format!("NaN at {} blocks", placed.len()); break; }
            if speed_of(&world, 1) > 30.0 {
                verdict = format!("flung at {:.1} b/s at {} blocks", speed_of(&world, 1), placed.len()); break;
            }
        }
    }
    t.report("stress_random_blocks", &(format!("seed={seed} {verdict}") + " " + &stages(&world)));
}

// gametest wand_assembly_moves_anormal_bearing_head_onto_the_chassis in rust: a bearing and its head
// spawned 96 blocks over the floor, the head twisted, then dropped. the head must keep its place on
// the chassis through the landing
#[test]
#[ignore]
fn bench_dropped_bearing_keeps_its_head() {
    let mut world = KhysWorld::new();
    flat_ground(&mut world, 4, 2);
    world.spawn_kontraktion_from_offsets(1, vec![[0.0, 0.0, 0.0]], &[4.0], 0, [0.5, 100.5, 0.5]);
    world.spawn_kontraktion_from_offsets(2, vec![[0.0, 0.0, 0.0]], &[4.0], 0, [0.5, 101.5, 0.5]);
    if let Some(b) = world.bodies.get_mut(world.kontras[&2].body) {
        b.set_rotation(Quat::from_rotation_y(0.7), true);
    }
    world.process_cmd(PhysicsCmd::CreateRevoluteJoint {
        joint_id: 1, a: 1, b: 2, anchor_a: [0.0, 0.5, 0.0], anchor_b: [0.0, -0.5, 0.0], axis: [0.0, 1.0, 0.0],
    });
    let pos = |w: &KhysWorld, id: i64| { let t = w.bodies[w.kontras[&id].body].translation(); Vec3::new(t.x, t.y, t.z) };
    let mut settled = Vec3::ZERO;
    for tick in 0..=120 {
        for _ in 0..3 { world.step(1.0 / 60.0); }
        let off = pos(&world, 2) - pos(&world, 1);
        if tick == 40 { settled = off; }
        if tick % 10 == 0 || (50..60).contains(&tick) {
            println!("[drop] tick={tick:3} chassis_y={:7.2} v={:6.1} offset={off:?} drift={:.4}",
                pos(&world, 1).y, speed_of(&world, 1), if tick >= 40 { (off - settled).length() } else { 0.0 });
        }
    }
}

#[test]
#[ignore]
fn bench_dropped_single_block() {
    let mut world = KhysWorld::new();
    flat_ground(&mut world, 4, 2);
    if std::env::var("TALL").is_ok() {
        world.spawn_kontraktion_from_offsets(1, vec![[0.0, 0.0, 0.0], [0.0, 1.0, 0.0]], &[4.0, 4.0], 0, [0.5, 100.5, 0.5]);
    } else {
        let m: f32 = std::env::var("MASS").ok().and_then(|v| v.parse().ok()).unwrap_or(4.0);
        world.spawn_kontraktion_from_offsets(1, vec![[0.0, 0.0, 0.0]], &[m], 0, [0.5, 100.5, 0.5]);
    }
    for step in 0..400 {
        world.step(1.0 / 60.0);
        let b = &world.bodies[world.kontras[&1].body];
        let (y, vy) = (b.translation().y, b.linvel().y);
        if (158..175).contains(&step) { println!("[single] step={step} y={y:.3} vy={vy:.2}"); }
    }
}

#[test]
#[ignore]
fn bench_dropped_pair_trace() {
    let mut world = KhysWorld::new();
    if let Ok(e) = std::env::var("EXP") { for t in e.split(',') { match t {
        "warm" => world.params.warmstart_joints = true,
        "soft" => world.params.static_contact_softness = world.params.contact_softness,
        "fric" => world.params.friction_in_bias_pass = true,
        "clus" => world.params.contact_clustering = false,
        "rec" => world.params.contact_recycling = false,
        "pred" => world.params.normalized_prediction_distance = 0.002,
        "err" => world.params.normalized_allowed_linear_error = 0.001,
        "it8" => world.params.num_solver_iterations = 8,
        "ccd0" => world.params.max_ccd_substeps = 0,
        "s305" => { let c = SpringCoefficients { natural_frequency: 30.0, damping_ratio: 5.0 };
                    world.params.contact_softness = c; world.params.static_contact_softness = c; }
        "stab0" => world.params.num_internal_stabilization_iterations = 0,
        "pgs2" => world.params.num_internal_pgs_iterations = 2,
        "wsc0" => world.params.warmstart_coefficient = 0.0,
        "it1" => world.params.num_solver_iterations = 1,
        "it2" => world.params.num_solver_iterations = 2,
        "mcv1" => world.params.normalized_max_corrective_velocity = 1.0,
        "mcv40" => world.params.normalized_max_corrective_velocity = 40.0,
        "stab2" => world.params.num_internal_stabilization_iterations = 2,
        "stab4" => world.params.num_internal_stabilization_iterations = 4,
        "wsc5" => world.params.warmstart_coefficient = 0.5,
        "stab3" => world.params.num_internal_stabilization_iterations = 3,
        _ => {} } } }
    flat_ground(&mut world, 4, 2);
    world.spawn_kontraktion_from_offsets(1, vec![[0.0, 0.0, 0.0]], &[4.0], 0, [0.5, 100.5, 0.5]);
    world.spawn_kontraktion_from_offsets(2, vec![[0.0, 0.0, 0.0]], &[4.0], 0, [0.5, 101.5, 0.5]);
    world.process_cmd(PhysicsCmd::CreateRevoluteJoint {
        joint_id: 1, a: 1, b: 2, anchor_a: [0.0, 0.5, 0.0], anchor_b: [0.0, -0.5, 0.0], axis: [0.0, 1.0, 0.0],
    });
    if let Ok(e) = std::env::var("BODY") { for id in [1, 2] { let h = world.kontras[&id].body; let b = world.bodies.get_mut(h).unwrap(); for t in e.split(',') { match t {
        "nofast" => b.set_allow_fast_rotation(false),
        "noccd" => b.enable_ccd(false),
        "nodamp" => { b.set_linear_damping(0.0); b.set_angular_damping(0.0); }
        "lockrot" => b.lock_rotations(true, true),
        _ => {} } } } }
    if let Ok(n) = std::env::var("EXTRA").map(|v| v.parse::<usize>().unwrap()) {
        for id in [1, 2] { let h = world.kontras[&id].body; world.bodies.get_mut(h).unwrap().set_additional_solver_iterations(n); }
    }
    for step in 0..200 {
        world.step(1.0 / 60.0);
        let a = &world.bodies[world.kontras[&1].body];
        let b = &world.bodies[world.kontras[&2].body];
        if (160..172).contains(&step) {
            println!("[pair] step={step} a.y={:.3} a.vy={:.2} b.y={:.3} b.vy={:.2} gap={:.3}",
                a.translation().y, a.linvel().y, b.translation().y, b.linvel().y, b.translation().y - a.translation().y);
        }
    }
}

// a hollow airliner-sized hull: shell walls, floors every 4 blocks. returns ~`target` blocks, centred
fn titan_hull(target: usize) -> Vec<[f32; 3]> {
    let (mut lx, mut ly, mut lz) = (64i32, 24i32, 24i32);
    let build = |lx: i32, ly: i32, lz: i32| {
        let mut out = Vec::new();
        for x in 0..lx { for y in 0..ly { for z in 0..lz {
            let shell = x == 0 || x == lx - 1 || y == 0 || y == ly - 1 || z == 0 || z == lz - 1;
            if shell || y % 4 == 0 || x % 8 == 0 {
                out.push([x as f32 - lx as f32 / 2.0, y as f32 - ly as f32 / 2.0, z as f32 - lz as f32 / 2.0]);
            }
        }}}
        out
    };
    loop {
        let hull = build(lx, ly, lz);
        if hull.len() >= target { return hull; }
        lx = lx * 5 / 4 + 1; ly = ly * 5 / 4 + 1; lz = lz * 5 / 4 + 1;
    }
}

// THE target: ten titans. TITAN_BLOCKS / TITAN_COUNT override, so a run can start small
#[test]
#[ignore]
fn bench_titans() {
    let blocks: usize = std::env::var("TITAN_BLOCKS").ok().and_then(|s| s.parse().ok()).unwrap_or(200_000);
    let count: usize = std::env::var("TITAN_COUNT").ok().and_then(|s| s.parse().ok()).unwrap_or(10);
    let hull = titan_hull(blocks);
    let mut extent = Vec3::ZERO;
    for o in &hull { extent = extent.max(Vec3::from(*o).abs()); }
    println!("[bench] titan hull: {} blocks, half extent {:?}", hull.len(), extent);
    let masses = vec![1.0; hull.len()];
    let mut world = KhysWorld::new();
    let half = ((count as f32).sqrt().ceil() as i32 * (extent.x as i32 * 2 + 8) / 16 + 4).min(48);
    flat_ground(&mut world, 99, half);
    let side = (count as f32).sqrt().ceil() as usize;
    let t = std::time::Instant::now();
    for i in 0..count {
        let spot = |n: usize| (n as f32 - side as f32 / 2.0) * (extent.x * 2.0 + 8.0);
        world.spawn_kontraktion_from_offsets(i as i64 + 1, hull.clone(), &masses, 0,
            [spot(i % side), 100.5 + extent.y + 2.0, spot(i / side)]);
    }
    println!("[bench] spawn of {count} titans: {:.0} ms", t.elapsed().as_secs_f64() * 1000.0);
    let mut falling = Timing::new();
    for _ in 0..60 { falling.step(&mut world); }
    falling.report(&format!("titans x{count} falling"), &stages(&world));
    let mut driving = Timing::new();
    for _ in 0..240 {
        for i in 0..count {
            if let Some(b) = world.bodies.get_mut(world.kontras[&(i as i64 + 1)].body) {
                b.set_linvel(Vec3::new(3.0, b.linvel().y, 0.0), true);
            }
        }
        driving.step(&mut world);
    }
    driving.report(&format!("titans x{count} driving"), &(format!("finite={} y={:.2}", finite(&world),
        world.bodies.get(world.kontras[&1].body).unwrap().translation().y) + " " + &stages(&world)));
}

// the owner's minimum: a double decker on a dozen powered axles. what a mass ratio of ten thousand does
// to joints is invisible in step times, so this reports how far the wheels strayed from their anchors.
// BUS_BLOCKS sets the hull size, BUS_WHEELS the wheels per side, BUS_COUNT the fleet
#[test]
#[ignore]
fn bench_titan_bus() {
    let env = |name: &str, default: usize| std::env::var(name).ok().and_then(|s| s.parse().ok()).unwrap_or(default);
    let target = env("BUS_BLOCKS", 200_000);
    let per_side = env("BUS_WHEELS", 12);
    let count = env("BUS_COUNT", 3);
    let hull = titan_hull(target);
    let mut half = Vec3::ZERO;
    for o in &hull { half = half.max(Vec3::from(*o).abs()); }
    let radius = 2.0f32;
    let wheel_mass = 40.0f32;
    let mut world = KhysWorld::new();
    flat_ground(&mut world, 99, 48);
    let masses = vec![1.0f32; hull.len()];
    let mut joints: Vec<(i64, i64, Vec3)> = Vec::new();
    let mut next_id = 1i64;
    let mut buses = Vec::new();
    for bus in 0..count {
        let id = next_id; next_id += 1;
        let z = (bus as f32 - count as f32 / 2.0) * (half.z * 2.0 + 20.0);
        let (x0, y0) = (-half.x * 2.0, 100.0 + radius + half.y + 0.6);
        world.spawn_kontraktion_from_offsets(id, hull.clone(), &masses, 0, [x0, y0, z]);
        buses.push(id);
        for side in [-1.0f32, 1.0] { for w in 0..per_side {
            let wheel = next_id; next_id += 1;
            let wx = -half.x + 4.0 + (half.x * 2.0 - 8.0) * w as f32 / (per_side - 1).max(1) as f32;
            let anchor_local = Vec3::new(wx, -half.y, side * (half.z + 1.0));
            world.spawn_kontraktion_from_offsets(wheel, vec![[0.0, 0.0, 0.0]], &[wheel_mass], 0,
                [x0 + anchor_local.x, y0 + anchor_local.y, z + anchor_local.z]);
            world.set_block_materials(wheel, &[[1.5, 0.0, radius, 0.0, 0.0, 1.0,
                0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0]]);
            let joint_id = wheel + 100_000;
            world.process_cmd(PhysicsCmd::CreateRevoluteJoint { joint_id, a: id, b: wheel,
                anchor_a: anchor_local.to_array(), anchor_b: [0.0, 0.0, 0.0], axis: [0.0, 0.0, 1.0] });
            joints.push((joint_id, wheel, anchor_local));
        }}
    }
    let mut settling = Timing::new();
    for _ in 0..180 { settling.step(&mut world); }
    let drive = hull.len() as f32 * 30.0 / (per_side * 2) as f32;
    for (joint_id, _, _) in &joints {
        world.process_cmd(PhysicsCmd::JointSetMotor { joint_id: *joint_id, target_vel: -8.0, max_force: drive });
    }
    let mut driving = Timing::new();
    let mut worst_gap = 0.0f32;
    let start = world.bodies.get(world.kontras[&buses[0]].body).unwrap().translation().x;
    for _ in 0..360 {
        driving.step(&mut world);
        for (_, wheel, local) in &joints {
            let bus = buses.iter().rev().find(|id| *id < wheel).unwrap();
            let there = anchor(&world, *bus, *local);
            let hub = world.bodies.get(world.kontras[wheel].body).unwrap().translation();
            worst_gap = worst_gap.max((there - Vec3::new(hub.x, hub.y, hub.z)).length());
        }
    }
    let b = world.bodies.get(world.kontras[&buses[0]].body).unwrap();
    let (t, v, w) = (b.translation(), b.linvel(), b.angvel());
    settling.report(&format!("bus x{count} {} blocks settle", hull.len()), &stages(&world));
    driving.report(&format!("bus x{count} {} wheels drive", joints.len()), &format!(
        "gap={worst_gap:.3} travelled={:.1} speed={:.2} y={:.2} spin={:.3} finite={} {}", t.x - start, v.x, t.y, Vec3::new(w.x, w.y, w.z).length(), finite(&world), stages(&world)));
}

// a tube with wings, belly flopping from height. it may bounce, roll and tip over. what it must not do is
// come out of the crash with more energy than it fell with
#[test]
#[ignore]
fn bench_titan_crash() {
    let mut hull: Vec<[f32; 3]> = Vec::new();
    let (length, radius) = (120i32, 10i32);
    for x in 0..length { for y in -radius..=radius { for z in -radius..=radius {
        let d = y * y + z * z;
        if d <= radius * radius && (d as f32 > (radius as f32 - 1.5).powi(2) || y % 4 == 0) {
            hull.push([x as f32 - length as f32 / 2.0, y as f32, z as f32]);
        }
    }}}
    for side in [-1.0f32, 1.0] { for s in 0..60 { for c in 0..24 {
        hull.push([c as f32 - 12.0, -2.0, side * (s as f32 + radius as f32)]);
    }}}
    let masses = vec![1.0f32; hull.len()];
    let mut world = KhysWorld::new();
    flat_ground(&mut world, 99, 16);
    let drop = std::env::var("CRASH_HEIGHT").ok().and_then(|s| s.parse().ok()).unwrap_or(90.0f32);
    world.spawn_kontraktion_from_offsets(1, hull.clone(), &masses, 0, [0.0, 100.0 + radius as f32 + drop, 0.0]);
    let h = world.kontras[&1].body;
    world.bodies.get_mut(h).unwrap().set_angvel(Vec3::new(0.25, 0.1, 0.05), true);
    let energy = |world: &KhysWorld| {
        let b = world.bodies.get(h).unwrap();
        let v = b.linvel();
        let w = b.angvel();
        let spin = Vec3::new(w.x, w.y, w.z);
        let mp = &b.mass_properties().local_mprops;
        let r = b.rotation();
        let local = Quat::from_xyzw(r.x, r.y, r.z, r.w).inverse() * spin;
        let inertia = mp.reconstruct_inertia_matrix();
        let turning = glam::Mat3::from_cols(inertia.x_axis, inertia.y_axis, inertia.z_axis) * local;
        let kinetic = 0.5 * b.mass() * Vec3::new(v.x, v.y, v.z).length_squared() + 0.5 * local.dot(turning);
        let t = b.center_of_mass();
        kinetic + b.mass() * 28.0 * (t.y - 100.0)
    };
    let start = energy(&world);
    let mut timing = Timing::new();
    let (mut peak, mut after_hit, mut hit, mut low, mut high_after) = (start, f32::MIN, false, f32::MAX, f32::MIN);
    for _ in 0..1200 {
        timing.step(&mut world);
        let e = energy(&world);
        peak = peak.max(e);
        let y = world.bodies.get(h).unwrap().translation().y;
        low = low.min(y);
        if y < 100.0 + radius as f32 + 1.0 { hit = true; }
        if hit { after_hit = after_hit.max(e); high_after = high_after.max(y); }
    }
    let b = world.bodies.get(h).unwrap();
    timing.report(&format!("crash {} blocks from {drop}", hull.len()), &format!(
        "energy start={:.0} peak={:.0} after_hit_peak={:.0} lowest_y={low:.1} highest_after={high_after:.1} final_y={:.1} final_speed={:.2}",
        start, peak, after_hit, b.translation().y, b.linvel().length()));
    assert!(peak <= start * 1.02, "crash gained energy: {start} -> {peak}");
    assert!(low > 100.0 - 1.0, "went through the floor to {low}");
}

// real aero at titan size: an airliner with a tagged wing and an airship whose envelope is all balloon
// blocks. reports the panel build (it merges at quarter block resolution), the step, and whether lift
// and buoyancy actually carry the thing
#[test]
#[ignore]
fn bench_titan_aero() {
    let count = std::env::var("AERO_COUNT").ok().and_then(|s| s.parse().ok()).unwrap_or(5usize);
    let hull = titan_hull(200_000);
    let mut half = Vec3::ZERO;
    for o in &hull { half = half.max(Vec3::from(*o).abs()); }
    let total_mass = hull.len() as f32;
    let mut world = KhysWorld::new();
    let surface = |off: Vec3, cl: f32, buoy: f32| AeroSurface {
        off, normal: Vec3::Y, area: 1.0, cd: 0.05, cl, propeller: 0.0, buoy, chunky: false,
    };
    // wing: as much plate as it takes to carry the hull at cruise
    let (span, chord) = (300i32, 100i32);
    let t = std::time::Instant::now();
    let mut wing = Vec::new();
    for s in -span..span { for c in -chord / 2..chord / 2 {
        wing.push(aero_geometry::AeroPiece { surface: surface(Vec3::new(c as f32, 0.0, s as f32), 1.0, 0.0), size: Vec3::new(1.0, 0.25, 1.0) });
    }}
    let wing_blocks = wing.len();
    let wing = aero_geometry::panels(wing);
    println!("[bench] wing {wing_blocks} blocks -> {} panels in {:.0} ms", wing.len(), t.elapsed().as_secs_f64() * 1000.0);
    // envelope: the airship's top half is balloon, lifting its own weight at this height
    let lift_each = total_mass * 28.0 / (hull.iter().filter(|o| o[1] > 0.0).count() as f32);
    let t = std::time::Instant::now();
    let balloon: Vec<_> = hull.iter().filter(|o| o[1] > 0.0).map(|o| aero_geometry::AeroPiece {
        surface: surface(Vec3::from(*o), 0.0, lift_each), size: Vec3::ONE }).collect();
    let balloon_blocks = balloon.len();
    let balloon = aero_geometry::panels(balloon);
    println!("[bench] envelope {balloon_blocks} blocks -> {} surfaces in {:.0} ms", balloon.len(), t.elapsed().as_secs_f64() * 1000.0);
    let masses = vec![1.0f32; hull.len()];
    for i in 0..count {
        let id = i as i64 + 1;
        world.spawn_kontraktion_from_offsets(id, hull.clone(), &masses, 0, [i as f32 * 900.0, 250.0, 0.0]);
        let k = world.kontras.get_mut(&id).unwrap();
        k.aero = wing.clone();
        k.aero_mode = AeroMode::Correct;
        k.aero_state = vec![AeroPanelState::default(); wing.len()];
        let h = k.body;
        world.bodies.get_mut(h).unwrap().set_linvel(Vec3::new(80.0, 0.0, 0.0), true);
    }
    for i in 0..count {
        let id = 1000 + i as i64;
        world.spawn_kontraktion_from_offsets(id, hull.clone(), &masses, 0, [i as f32 * 900.0, 400.0, 900.0]);
        let k = world.kontras.get_mut(&id).unwrap();
        k.aero = balloon.clone();
        k.aero_state = vec![AeroPanelState::default(); balloon.len()];
    }
    let mut timing = Timing::new();
    let (plane_y0, ship_y0) = (250.0f32, 400.0f32);
    let mut plane_speed = 0.0;
    for _ in 0..600 {
        // thrust through the centre, the job of engines the bench does not model
        for i in 0..count {
            let h = world.kontras[&(i as i64 + 1)].body;
            let b = world.bodies.get_mut(h).unwrap();
            let lack = 80.0 - b.linvel().x;
            b.apply_impulse(Vec3::new(lack.max(0.0) * b.mass() * 0.1, 0.0, 0.0), true);
        }
        timing.step(&mut world);
        plane_speed = world.bodies.get(world.kontras[&1].body).unwrap().linvel().length();
    }
    let plane = world.bodies.get(world.kontras[&1].body).unwrap();
    let ship = world.bodies.get(world.kontras[&1000].body).unwrap();
    timing.report(&format!("aero {count} planes + {count} airships"), &format!(
        "plane dy={:.1} speed={plane_speed:.1} spin={:.3} | airship dy={:.1} vy={:.2} spin={:.3} finite={} {}",
        plane.translation().y - plane_y0, Vec3::new(plane.angvel().x, plane.angvel().y, plane.angvel().z).length(),
        ship.translation().y - ship_y0, ship.linvel().y, Vec3::new(ship.angvel().x, ship.angvel().y, ship.angvel().z).length(),
        finite(&world), stages(&world)));
}

// koper's "pierdolnik": block, bearing, block, bearing... stacked. bearings alone stack forever, a
// block between each pair goes mad. BLOCKS=<blocks per part> PARTS=<n> AXIS=x|y MOTOR=<rad/s> LIFT=1
// (first part fixed in the air instead of standing on the floor). prints the worst anchor gap,
// speed and sideways lean of the far end, second by second
fn bearing_stack(parts: i64, blocks: usize, along_x: bool, motor: f32, lifted: bool, seconds: usize) -> (f32, f32, f32) {
    let mut world = KhysWorld::new();
    flat_ground(&mut world, 99, 3);
    let dir = if along_x { Vec3::X } else { Vec3::Y };
    let pitch = blocks as f32;
    let base = Vec3::new(0.5, if lifted { 110.5 } else { 100.5 }, 0.5);
    for i in 0..parts {
        let offsets: Vec<[f32; 3]> = (0..blocks).map(|b| (dir * b as f32).to_array()).collect();
        world.spawn_kontraktion_from_offsets(i + 1, offsets, &vec![4.0; blocks], 0, (base + dir * (pitch * i as f32)).to_array());
    }
    if lifted {
        if let Some(b) = world.bodies.get_mut(world.kontras[&1].body) { b.set_body_type(RigidBodyType::Fixed, true); }
    }
    let (top, bottom) = (dir * (pitch - 0.5), dir * -0.5);
    for i in 1..parts {
        world.process_cmd(PhysicsCmd::CreateRevoluteJoint {
            joint_id: 900 + i, a: i, b: i + 1, anchor_a: top.to_array(), anchor_b: bottom.to_array(), axis: dir.to_array(),
        });
        if motor != 0.0 {
            world.process_cmd(PhysicsCmd::JointSetMotor { joint_id: 900 + i, target_vel: motor, max_force: 200.0 });
        }
    }
    let (mut slip, mut speed, mut lean) = (0.0f32, 0.0f32, 0.0f32);
    for step in 0..seconds * 60 {
        world.step(1.0 / 60.0);
        for i in 1..parts {
            slip = slip.max((anchor(&world, i, top) - anchor(&world, i + 1, bottom)).length());
            // spin about the stack's own axis is what a motor is for, everything else is the madness
            let b = world.bodies.get(world.kontras[&(i + 1)].body).unwrap();
            let v = b.linvel();
            speed = speed.max(Vec3::new(v.x, v.y, v.z).length());
        }
        let first = anchor(&world, 1, Vec3::ZERO);
        let last = anchor(&world, parts, Vec3::ZERO) - first;
        lean = lean.max((last - dir * last.dot(dir)).length());
        if step % 60 == 59 && std::env::var_os("TRACE").is_some() {
            println!("[stack] t={:2}s gap={slip:.4} speed={speed:.3} lean={lean:.3} finite={}", step / 60 + 1, finite(&world));
        }
    }
    (slip, speed, lean)
}

#[test]
#[ignore]
fn bench_bearing_stack() {
    let env = |k: &str, d: f32| std::env::var(k).ok().and_then(|v| v.parse().ok()).unwrap_or(d);
    let parts = env("PARTS", 10.0) as i64;
    for (name, blocks, along_x, motor, lifted) in [
        ("bearings only, tower", 1, false, 0.0, false),
        ("block+bearing, tower", 2, false, 0.0, false),
        ("block+bearing, tower, motors", 2, false, 4.0, false),
        ("block+bearing, line on floor", 2, true, 0.0, false),
        ("block+bearing, line, motors", 2, true, 4.0, false),
        ("block+bearing, hanging line", 2, true, 0.0, true),
        ("block+bearing, hung tower, motors", 2, false, 4.0, true),
    ] {
        let t = std::time::Instant::now();
        let (slip, speed, lean) = bearing_stack(parts, blocks, along_x, motor, lifted, 10);
        println!("[bench] stack x{parts} {name:<34} gap={slip:.4} speed={speed:7.3} lean={lean:7.3} ({:.2} ms/step)",
            t.elapsed().as_secs_f64() * 1000.0 / 600.0);
    }
}

// what koper actually plays: ONE big advanced ship. a hull floating in a sea, propellers on motored
// bearings at the stern, turrets on bearings on deck, then it rams a cliff. SHIP_BLOCKS picks one size
#[test]
#[ignore]
fn bench_ship() {
    let sizes: Vec<usize> = match std::env::var("SHIP_BLOCKS").ok().and_then(|s| s.parse().ok()) {
        Some(n) => vec![n],
        None => vec![400, 5_000, 60_000],
    };
    for target in sizes {
        // small ones are a solid-ish barge so they stay under the hull threshold on purpose
        let hull: Vec<[f32; 3]> = if target < 2_000 {
            let (lx, lz) = ((target as f32 / 2.0).sqrt() as i32 * 2, (target as f32 / 2.0).sqrt() as i32 / 2);
            let mut out = Vec::new();
            for x in 0..lx { for z in 0..lz { for y in 0..2 {
                out.push([x as f32 - lx as f32 / 2.0, y as f32, z as f32 - lz as f32 / 2.0]);
            }}}
            out
        } else { titan_hull(target) };
        let (mut lo, mut hi) = (Vec3::splat(f32::MAX), Vec3::splat(f32::MIN));
        for o in &hull { lo = lo.min(Vec3::from(*o)); hi = hi.max(Vec3::from(*o)); }
        let mut world = KhysWorld::new();
        let half = ((hi.x - lo.x) as i32 / 16 + 6).min(40);
        flat_ground(&mut world, 63, half);
        // the sea: y 64..95, and dry air sections above it for the cliff
        for sx in -half..=half { for sz in -half..=half { for sy in 4..=7 {
            let mut solid = Box::new([0u64; 64]);
            // the cliff: a wall across the bow, 40 blocks ahead, from the sea floor up
            if sx == ((hi.x as i32 + 40) >> 4) { for w in solid.iter_mut() { *w = u64::MAX; } }
            world.sections.upload([sx, sy, sz], solid, 0);
            if sy <= 5 { world.sections.upload_fluids([sx, sy, sz], Box::new([u64::MAX; 64])); }
        }}}
        let masses = vec![0.4f32; hull.len()];
        let y0 = 96.0 - lo.y - (hi.y - lo.y + 1.0) * 0.4 + 0.5;
        world.spawn_kontraktion_from_offsets(1, hull.clone(), &masses, 0, [0.0, y0, 0.0]);
        let mut next = 2i64;
        let mut joints = Vec::new();
        // four propellers on the stern
        for i in 0..4 {
            let at = Vec3::new(lo.x - 1.0, lo.y + 1.0 + (i / 2) as f32 * 2.0, if i % 2 == 0 { lo.z + 1.0 } else { hi.z - 1.0 });
            world.spawn_kontraktion_from_offsets(next, vec![[0.0, 0.0, 0.0], [0.0, 1.0, 0.0], [0.0, -1.0, 0.0]], &[2.0; 3], 0,
                [at.x, y0 + at.y, at.z]);
            world.process_cmd(PhysicsCmd::CreateRevoluteJoint { joint_id: 500 + next, a: 1, b: next,
                anchor_a: at.to_array(), anchor_b: [0.0, 0.0, 0.0], axis: [1.0, 0.0, 0.0] });
            world.process_cmd(PhysicsCmd::JointSetMotor { joint_id: 500 + next, target_vel: 12.0, max_force: 400.0 });
            joints.push((next, at)); next += 1;
        }
        // two turrets on deck
        for i in 0..2 {
            let at = Vec3::new(lo.x + (hi.x - lo.x) * (0.3 + 0.4 * i as f32), hi.y + 1.0, 0.0);
            let mut turret = Vec::new();
            for x in -1..=1 { for z in -1..=1 { for y in 0..2 { turret.push([x as f32, y as f32, z as f32]); }}}
            let n = turret.len();
            world.spawn_kontraktion_from_offsets(next, turret, &vec![1.0; n], 0, [at.x, y0 + at.y, at.z]);
            world.process_cmd(PhysicsCmd::CreateRevoluteJoint { joint_id: 500 + next, a: 1, b: next,
                anchor_a: [at.x, at.y - 0.5, at.z], anchor_b: [0.0, -0.5, 0.0], axis: [0.0, 1.0, 0.0] });
            world.process_cmd(PhysicsCmd::JointSetMotor { joint_id: 500 + next, target_vel: 1.0, max_force: 400.0 });
            joints.push((next, Vec3::new(at.x, at.y - 0.5, at.z))); next += 1;
        }
        let ship = |w: &KhysWorld| { let b = w.bodies.get(w.kontras[&1].body).unwrap(); (b.translation(), b.linvel()) };
        let mut float = Timing::new();
        for _ in 0..300 { float.step(&mut world); }
        let (t, v) = ship(&world);
        float.report(&format!("ship {} floating", hull.len()),
            &(format!("y={:.2} vy={:.3} wet={:.2} finite={}", t.y, v.y, world.kontras[&1].submerged, finite(&world)) + " " + &stages(&world)));
        let mut sail = Timing::new();
        let mut gap = 0.0f32;
        for step in 0..420 {
            // thrust until the bow is into the cliff, then let it grind
            if step < 300 {
                if let Some(b) = world.bodies.get_mut(world.kontras[&1].body) {
                    let v = b.linvel(); b.set_linvel(Vec3::new(8.0, v.y, v.z), true);
                }
            }
            sail.step(&mut world);
            for (id, at) in &joints {
                let anchor_b = if *id < 6 { Vec3::ZERO } else { Vec3::new(0.0, -0.5, 0.0) };
                gap = gap.max((anchor(&world, 1, *at) - anchor(&world, *id, anchor_b)).length());
            }
        }
        let (t, v) = ship(&world);
        sail.report(&format!("ship {} sail + ram", hull.len()),
            &(format!("x={:.1} y={:.2} speed={:.2} gap={gap:.4} finite={}", t.x, t.y, Vec3::new(v.x, v.y, v.z).length(), finite(&world)) + " " + &stages(&world)));
    }
}

// a build that misbehaves on its own, replayed without the game. SNAKE=<file> takes either an omni
// scene (mechanics dream OmniSchematicScene / OmniScene.dump: real masses, shapes and terrain) or a lift
// schematic turned to json (plain cubes of MASS each, stood on a flat floor). SECONDS=<n>, TRACE=1
#[test]
#[ignore]
fn bench_schematic() {
    let Ok(path) = std::env::var("SNAKE") else { println!("[bench] schematic: set SNAKE=<json>"); return };
    let scene: serde_json::Value = serde_json::from_str(&std::fs::read_to_string(path).unwrap()).unwrap();
    let f = |v: &serde_json::Value| v.as_f64().unwrap_or(f64::NAN) as f32;
    let v3 = |v: &serde_json::Value| [f(&v[0]), f(&v[1]), f(&v[2])];
    let mass: f32 = std::env::var("MASS").ok().and_then(|v| v.parse().ok()).unwrap_or(4.0);
    let mut world = KhysWorld::new();
    let bodies = scene["bodies"].as_array().unwrap();
    let joints = scene["joints"].as_array().unwrap();
    let mut pairs = Vec::new();
    let mut ids = Vec::new();
    if let Some(cells) = scene["terrain"].as_array() {
        let mut sections: HashMap<[i32; 3], Box<[u64; 64]>> = HashMap::new();
        for c in cells {
            let (x, y, z) = (c[0].as_i64().unwrap() as i32, c[1].as_i64().unwrap() as i32, c[2].as_i64().unwrap() as i32);
            let bits = sections.entry([x.div_euclid(16), y.div_euclid(16), z.div_euclid(16)]).or_insert_with(|| Box::new([0u64; 64]));
            let idx = ((y.rem_euclid(16) * 16 + z.rem_euclid(16)) * 16 + x.rem_euclid(16)) as usize;
            bits[idx >> 6] |= 1u64 << (idx & 63);
        }
        // empty air around and above, or the build waits for sections that never come
        // and the floor carried on past the patch the scene saved, so a build that falls over lands
        for sx in -8..=8 { for sz in -8..=8 { for sy in -2..=6 {
            let mut bits = sections.remove(&[sx, sy, sz]).unwrap_or_else(|| Box::new([0u64; 64]));
            if sy == -1 { for lz in 0..16 { for lx in 0..16 { let idx = (15 * 16 + lz) * 16 + lx; bits[idx >> 6] |= 1u64 << (idx & 63); } } }
            world.sections.upload([sx, sy, sz], bits, 0);
        }}}
        for b in bodies {
            let id = b["id"].as_i64().unwrap();
            let offsets: Vec<[f32; 3]> = b["offsets"].as_array().unwrap().iter().map(|o| v3(o)).collect();
            let mut masses: Vec<f32> = b["masses"].as_array().unwrap().iter().map(|m| f(m)).collect();
            // UNIFORM=1: every block of a body weighs the same, the body's total kept
            if std::env::var_os("UNIFORM").is_some() { let each = masses.iter().sum::<f32>() / masses.len() as f32; masses.fill(each); }
            world.spawn_kontraktion_from_offsets(id, offsets, &masses, 0, v3(&b["pos"]));
            let raw: Vec<f32> = b["materials"].as_array().unwrap().iter().map(|m| f(m)).collect();
            let materials: Vec<[f32; 15]> = raw.chunks_exact(15).map(|c| c.try_into().unwrap()).collect();
            world.set_block_materials(id, &materials);
            let raw: Vec<f32> = b["shapes"].as_array().unwrap().iter().map(|m| f(m)).collect();
            let shapes: Vec<[f32; 11]> = raw.chunks_exact(11).map(|c| c.try_into().unwrap()).collect();
            // CUBES=1: plain cubes in place of the real shapes
            if !shapes.is_empty() && std::env::var_os("CUBES").is_none() { world.set_block_shapes(id, &shapes); }
            ids.push(id);
        }
        for j in joints {
            let (joint_id, a, b) = (j["id"].as_i64().unwrap(), j["a"].as_i64().unwrap(), j["b"].as_i64().unwrap());
            let (anchor_a, anchor_b, axis) = (v3(&j["anchor_a"]), v3(&j["anchor_b"]), v3(&j["axis"]));
            world.process_cmd(PhysicsCmd::CreateRevoluteJoint { joint_id, a, b, anchor_a, anchor_b, axis });
            world.process_cmd(PhysicsCmd::JointSetMotor { joint_id, target_vel: f(&j["motor_vel"]), max_force: f(&j["motor_force"]) });
            pairs.push((a, b, Vec3::from(anchor_a), Vec3::from(anchor_b)));
        }
    } else {
        flat_ground(&mut world, 99, 3);
        // lowest block of the whole thing rests on the floor (top face at y = 100)
        let mut lowest = f32::MAX;
        for b in bodies {
            let pos = v3(&b["pos"]);
            for o in b["offsets"].as_array().unwrap().chunks(3) { lowest = lowest.min(pos[1] + f(&o[1])); }
        }
        let lift = 100.5 - lowest;
        for (i, b) in bodies.iter().enumerate() {
            let offsets: Vec<[f32; 3]> = b["offsets"].as_array().unwrap().chunks(3).map(|o| [f(&o[0]), f(&o[1]), f(&o[2])]).collect();
            let pos = v3(&b["pos"]);
            let n = offsets.len();
            world.spawn_kontraktion_from_offsets(i as i64 + 1, offsets, &vec![mass; n], 0, [pos[0] + 0.5, pos[1] + lift, pos[2] + 0.5]);
            ids.push(i as i64 + 1);
        }
        for (i, j) in joints.iter().enumerate() {
            let (a, b) = (j["a"].as_i64().unwrap() + 1, j["b"].as_i64().unwrap() + 1);
            let (anchor_a, anchor_b, axis) = (v3(&j["anchor_a"]), v3(&j["anchor_b"]), v3(&j["axis"]));
            world.process_cmd(PhysicsCmd::CreateRevoluteJoint { joint_id: 900 + i as i64, a, b, anchor_a, anchor_b, axis });
            pairs.push((a, b, Vec3::from(anchor_a), Vec3::from(anchor_b)));
        }
    }
    // the body farthest up is the tip that whips
    let top = *ids.iter().max_by(|a, b| anchor(&world, **a, Vec3::ZERO).y.total_cmp(&anchor(&world, **b, Vec3::ZERO).y)).unwrap();
    let bottom = *ids.iter().min_by(|a, b| anchor(&world, **a, Vec3::ZERO).y.total_cmp(&anchor(&world, **b, Vec3::ZERO).y)).unwrap();
    let start = anchor(&world, top, Vec3::ZERO);
    let foot0 = anchor(&world, bottom, Vec3::ZERO);
    let (mut slip, mut speed, mut lean, mut lowest) = (0.0f32, 0.0f32, 0.0f32, f32::MAX);
    let (mut bend, mut fell_at) = (0.0f32, None::<f32>);
    let mut t = Timing::new();
    let seconds: usize = std::env::var("SECONDS").ok().and_then(|v| v.parse().ok()).unwrap_or(20);
    for step in 0..seconds * 60 {
        t.step(&mut world);
        for (a, b, la, lb) in &pairs {
            slip = slip.max((anchor(&world, *a, *la) - anchor(&world, *b, *lb)).length());
            speed = speed.max(speed_of(&world, *b));
        }
        let tip = anchor(&world, top, Vec3::ZERO);
        // a pole that falls over stays straight, a rope does not: how far the parts stray from the
        // line between the two ends, and when the tip first got a quarter of the way over
        let foot = anchor(&world, bottom, Vec3::ZERO);
        let along = (tip - foot).normalize_or_zero();
        for id in &ids {
            let at = anchor(&world, *id, Vec3::ZERO) - foot;
            bend = bend.max((at - along * at.dot(along)).length());
        }
        if fell_at.is_none() && (tip - start).length() > start.y * 0.0 + (start - foot0).length() * 0.25 { fell_at = Some(step as f32 / 60.0); }
        let now = tip - start;
        lean = lean.max(Vec3::new(now.x, 0.0, now.z).length());
        lowest = lowest.min(tip.y);
        if step % 300 == 299 && std::env::var_os("TRACE").is_some() {
            println!("[snake] t={:2}s gap={slip:.4} speed={speed:.3} lean={lean:.3} tip={tip:?} finite={}", step / 60 + 1, finite(&world));
        }
    }
    t.report(&format!("schematic {} bodies {} joints", bodies.len(), joints.len()),
        &format!("gap={slip:.4} speed={speed:.3} lean={lean:.3} bend={bend:.2} fell_at={} tip_y={:.1}..{:.1} finite={}",
            fell_at.map_or("never".to_string(), |t| format!("{t:.1}s")), lowest, start.y, finite(&world)));
}

// koper's `giants jenga` from the game log of 2026-11-10: 45 planks of 432 blocks. each plank is under
// the hull threshold, so every block is its own collider and a plank lying on a plank is hundreds of
// pairs. the game measured 48 766 pairs in contact and 210 ms a step. HULL=<blocks> moves the threshold
#[test]
#[ignore]
fn bench_jenga_planks() {
    let mut world = KhysWorld::new();
    if let Some(n) = std::env::var("HULL").ok().and_then(|v| v.parse().ok()) { world.hull_min_blocks = n; }
    if let Some(n) = std::env::var("ITER").ok().and_then(|v| v.parse().ok()) { world.params.num_solver_iterations = n; }
    if let Some(d) = std::env::var("DAMP").ok().and_then(|v| v.parse().ok()) {
        // scales the spawn damping of every body below; jenga has no aero, so this only damps
        world.atmosphere_scale = d;
    }
    flat_ground(&mut world, 99, 4);
    let owner_scene = std::env::var_os("KHYS_BENCH_OWNER_JENGA").is_some();
    let (wide, tall, long, layers, gap) = if owner_scene { (3, 2, 9, 400, 0) } else { (6, 3, 24, 15, 2) };
    let steps = std::env::var("KHYS_BENCH_STEPS").ok().and_then(|v| v.parse().ok());
    let mut id = 0i64;
    for layer in 0..layers {
        let along = layer % 2 == 0;
        for slot in -1i32..=1 {
            let (hx, hz) = if along { (wide, long) } else { (long, wide) };
            let mut offsets = Vec::new();
            for x in 0..hx { for y in 0..tall { for z in 0..hz {
                let oy = if owner_scene { y as f32 - 0.5 } else { y as f32 };
                offsets.push([x as f32 - (hx - 1) as f32 / 2.0, oy, z as f32 - (hz - 1) as f32 / 2.0]);
            }}}
            id += 1;
            let shift = (slot * (wide + gap)) as f32;
            let y = if owner_scene { 101.0 } else { 100.5 } + (layer * tall) as f32;
            let at = if along { [shift, y, 0.0] } else { [0.0, y, shift] };
            let n = offsets.len();
            world.spawn_kontraktion_from_offsets(id, offsets, &vec![1.0; n], 0, at);
            if owner_scene {
                let shapes: Vec<_> = (0..n).map(|index| {
                    [index as f32, 0.0, 0.0, 0.0, 0.5, 0.5, 0.5, 0.0, 0.0, 0.0, 1.0]
                }).collect();
                world.set_block_shapes(id, &shapes);
            }
        }
    }
    let mut standing = Timing::new();
    let trace = std::env::var_os("TRACE").is_some();
    let mut prev_pose: Vec<( glam::Vec3, glam::Quat )> = Vec::new();
    let mut max_drift = 0.0f32;
    for s in 0..steps.unwrap_or(120) {
        standing.step(&mut world);
        if trace {
            let me = |w: &KhysWorld, i: i64| {
                let b = w.bodies.get(w.kontras[&i].body).unwrap();
                (b.translation(), *b.rotation())
            };
            if prev_pose.len() != id as usize {
                prev_pose = (1..=id).map(|i| me(&world, i)).collect();
            }
            for (i, (pos, rot)) in (1..=id).map(|i| me(&world, i)).enumerate() {
                let (pp, pr) = &mut prev_pose[i];
                let trans = (pos - *pp).length();
                let delta = rot * pr.inverse();
                let chord = 2.0 * Vec3::new(delta.x, delta.y, delta.z).length() * 12.5;
                *pp = pos; *pr = rot;
                max_drift = max_drift.max(trans + chord);
            }
        }
        if trace && s % 60 == 59 {
            println!("[jenga] t={}s max_drift_per_step={:.5} gate=0.00067", (s + 1) / 60, max_drift);
            max_drift = 0.0;
            let top = world.bodies.get(world.kontras[&id].body).unwrap();
            let t = top.translation();
            let v = top.linvel();
            let worst_id = (1..=id).max_by(|a, b| {
                let sa = speed_of(&world, *a); let sb = speed_of(&world, *b);
                sa.total_cmp(&sb)
            }).unwrap();
            let wb = world.bodies.get(world.kontras[&worst_id].body).unwrap();
            let wv = wb.linvel();
            println!("[jenga] t={}s top_y={:.4} vy={:+.5} worst_speed={:.4} worst_body={} v=({:+.3},{:+.3},{:+.3})",
                (s + 1) / 60, t.y, v.y, speed_of(&world, worst_id), worst_id, wv.x, wv.y, wv.z);
            if s + 1 == steps.unwrap_or(120) {
                let mut not_ready = 0;
                for i in 1..=id {
                    let b = world.bodies.get(world.kontras[&i].body).unwrap();
                    if !b.activation().is_eligible_for_sleep() {
                        not_ready += 1;
                        if not_ready <= 6 {
                            println!("[jenga]   body {} NOT eligible: timer={:.3} v=({:+.3},{:+.3},{:+.3})",
                                i, b.activation().time_since_can_sleep,
                                b.linvel().x, b.linvel().y, b.linvel().z);
                        }
                    }
                }
                println!("[jenga]   {} of {} bodies not eligible", not_ready, id);
            }
        }
    }
    let [_, awake_standing, _, pairs] = world.load_counts();
    let worst_speed = (1..=id).map(|i| speed_of(&world, i)).fold(0.0f32, f32::max);
    standing.report(&format!("jenga {id} planks standing"), &(format!("pairs={pairs} awake={awake_standing} worst_speed={worst_speed:.4} finite={}", finite(&world)) + " " + &stages(&world)));
    // knock: shove the bottom middle plank out sideways and let it come down
    if owner_scene {
        let first = i64::from(layers / 4) * 3 + 1;
        world.destroy_contraption(first);
        world.destroy_contraption(first + 1);
    } else {
        let h = world.kontras[&2].body;
        world.bodies.get_mut(h).unwrap().set_linvel(Vec3::new(30.0, 0.0, 0.0), true);
    }
    let mut falling = Timing::new();
    let mut pairs = 0.0f32;
    for step in 0..steps.unwrap_or(360) {
        falling.step(&mut world);
        if step % 30 == 0 { pairs = pairs.max(world.load_counts()[3]); }
    }
    let top = world.bodies.get(world.kontras[&id].body).unwrap().translation().y;
    falling.report(&format!("jenga {id} planks knocked"), &(format!("peak_pairs={pairs} top_y={top:.1} awake={} finite={}", world.load_counts()[1], finite(&world)) + " " + &stages(&world)));
}

// the buzz gate must not swallow slow travellers: a body held at a steady crawl by a
// constant pull (a propeller at low throttle) never reverses, so it must never sleep.
// KHYS_BUZZ_K=0 is the strict-gate control
#[test]
#[ignore]
fn bench_crawler_stays_awake() {
    let mut world = KhysWorld::new();
    // water, not ground: ground friction stops an honest crawl and the gate would be right
    // to sleep it. a floater with a little speed keeps it, drag only bleeds it off
    sea(&mut world, 40, 62, 3);
    world.spawn_kontraktion_from_offsets(1, vec![[0.0, 0.0, 0.0]], &[0.5], 0, [0.5, 61.0, 0.5]);
    let h = world.kontras[&1].body;
    world.bodies.get_mut(h).unwrap().set_linvel(Vec3::new(1.8, 0.0, 0.0), true);
    let mut asleep_at = None;
    for step in 0..300 {
        // a propeller at low throttle: constant pull, the drag bleeds speed, the pull
        // replaces it — the floater cruises and must never fall asleep
        if let Some(b) = world.bodies.get_mut(h) { b.add_force(Vec3::new(0.99, 0.0, 0.0), false); }
        world.step(1.0 / 60.0);
        if asleep_at.is_none() && world.bodies.get(h).unwrap().is_sleeping() { asleep_at = Some(step); }
        if step % 60 == 0 {
            let b = world.bodies.get(h).unwrap();
            let v = b.linvel();
            println!("[crawl] t={:.1}s v=({:+.3},{:+.3},{:+.3}) sleeping={}", (step + 1) as f32 / 60.0, v.x, v.y, v.z, b.is_sleeping());
        }
    }
    let v = world.bodies.get(h).unwrap().linvel();
    println!("[bench] crawler x1 floater 1.8 b/s: asleep_at={} final_speed={:.3}",
        asleep_at.map_or("never".to_string(), |s| format!("{:.2}s", s as f32 / 60.0)),
        Vec3::new(v.x, v.y, v.z).length());
    assert!(asleep_at.is_none(), "a body crawling at a steady speed fell asleep");
}

// parked builds that have fallen asleep. what the step still costs when nothing moves: the server
// holds dozens of parked planes nobody is flying, and each one should be close to free
#[test]
#[ignore]
fn bench_parked_fleet() {
    let n = 50 * scale();
    let mut world = KhysWorld::new();
    let side = (n as f32).sqrt().ceil() as usize;
    let half_sections = ((side as f32 * 26.0 * 0.5 + 16.0) / 16.0).ceil() as i32;
    flat_ground(&mut world, 99, half_sections);
    let mut frame = Vec::new();
    for x in -10..10 { for z in -6..7 { for y in 0..3 { frame.push([x as f32, y as f32, z as f32]); } } }
    let masses = vec![1.0; frame.len()];
    for i in 0..n {
        let x = (i % side) as f32 * 26.0 - side as f32 * 13.0;
        let z = (i / side) as f32 * 26.0 - side as f32 * 13.0;
        world.spawn_kontraktion_from_offsets(i as i64 + 1, frame.clone(), &masses, 0, [x, 101.0, z]);
    }
    let mut settle = Timing::new();
    for _ in 0..600 { settle.step(&mut world); }
    let [_, awake, _, contacts] = world.load_counts();
    settle.report(&format!("parked_fleet x{n} settle"), &format!("awake={awake:.0} contacts={contacts:.0}"));
    let mut parked = Timing::new();
    for _ in 0..600 { parked.step(&mut world); }
    let [_, awake, _, contacts] = world.load_counts();
    parked.report(&format!("parked_fleet x{n} asleep"), &format!(
        "awake={awake:.0} contacts={contacts:.0} finite={} {}", finite(&world), stages(&world)));
    assert!(finite(&world));
}

// parked planes nobody is near: the server sends no terrain for them, so each one is held in place.
// a held build should cost what a sleeping one costs
#[test]
#[ignore]
fn bench_parked_without_terrain() {
    let n = 12 * scale();
    let mut world = KhysWorld::new();
    world.terrain_y_bounds = Some((-4, 19));
    let mut frame = Vec::new();
    for x in -10..10 { for z in -6..7 { for y in 0..2 { frame.push([x as f32, y as f32, z as f32]); } } }
    let masses = vec![1.0; frame.len()];
    for i in 0..n {
        let pos = [i as f32 * 40.0, 70.0, 0.0];
        world.spawn_kontraktion_from_offsets(i as i64 + 1, frame.clone(), &masses, 0, pos);
    }
    let mut held = Timing::new();
    for _ in 0..600 { held.step(&mut world); }
    let [_, awake, _, _] = world.load_counts();
    let drift = (1..=n as i64).map(|id| (Vec3::from(world.bodies[world.kontras[&id].body].translation()).y - 70.0).abs())
        .fold(0.0f32, f32::max);
    held.report(&format!("parked_without_terrain x{n}"), &format!(
        "awake={awake:.0} drift={drift:.3} {}", stages(&world)));
}

fn sea(world: &mut KhysWorld, floor: i32, surface: i32, half_sections: i32) {
    for sx in -half_sections..=half_sections { for sz in -half_sections..=half_sections {
        for sy in sections::sec_coord(floor)..=sections::sec_coord(surface) {
            let (mut solid, mut wet) = (Box::new([0u64; 64]), Box::new([0u64; 64]));
            for ly in 0..16 {
                let wy = sy * 16 + ly;
                for lz in 0..16 { for lx in 0..16 {
                    let idx = ((ly * 16 + lz) * 16 + lx) as usize;
                    if wy == floor { solid[idx >> 6] |= 1u64 << (idx & 63); }
                    else if wy > floor && wy <= surface { wet[idx >> 6] |= 1u64 << (idx & 63); }
                }}
            }
            world.sections.upload([sx, sy, sz], solid, 0);
            world.sections.upload_fluids([sx, sy, sz], wet);
        }
    }}
}

// planes parked on the sea with their engines off: a wooden frame and four props on bearings. OPEN: they never
// sleep, the free props swing on their bearings for good (MechanikaCraft 2026-12-15, two such planes, 6-9 ms a
// step with nobody near). KHYS_NO_PROPS=1 drops the props, KHYS_DRY=1 parks them on land: both sleep
#[test]
#[ignore]
fn bench_parked_on_water() {
    let n = 2 * scale();
    let mut world = KhysWorld::new();
    if std::env::var_os("KHYS_DRY").is_some() { flat_ground(&mut world, 62, 3); } else { sea(&mut world, 40, 62, 3); }
    let mut frame = Vec::new();
    for x in -8..8 { for z in -5..6 { frame.push([x as f32, 0.0, z as f32]); } }
    for z in -5..6 { frame.push([0.0, 1.0, z as f32]); }
    let masses = vec![0.5; frame.len()];
    let mut joint = 1000i64;
    let props = std::env::var_os("KHYS_NO_PROPS").is_none();
    for i in 0..n {
        let id = i as i64 * 10 + 1;
        let pos = Vec3::new(i as f32 * 24.0 - 12.0, 64.0, 0.0);
        world.spawn_kontraktion_from_offsets(id, frame.clone(), &masses, 0, [pos.x, pos.y, pos.z]);
        for (j, at) in [Vec3::new(-6.0, 1.0, 5.5), Vec3::new(6.0, 1.0, 5.5), Vec3::new(-3.0, 1.0, 5.5), Vec3::new(3.0, 1.0, 5.5)]
            .into_iter().enumerate().filter(|_| props) {
            let pid = id + 1 + j as i64;
            let centre = pos + at + Vec3::Z;
            let arms = [Vec3::X, -Vec3::X, Vec3::Y, -Vec3::Y];
            world.spawn_kontraktion_from_offsets(pid, arms.iter().map(|a| [a.x, a.y, a.z]).collect(),
                &[0.2; 4], 0, [centre.x, centre.y, centre.z]);
            world.process_cmd(PhysicsCmd::CreateRevoluteJoint { joint_id: joint, a: id, b: pid,
                anchor_a: [at.x, at.y, at.z + 0.5], anchor_b: [0.0, 0.0, -0.5], axis: [0.0, 0.0, 1.0] });
            world.process_cmd(PhysicsCmd::JointSetMotor { joint_id: joint, target_vel: 0.0, max_force: 0.0 });
            joint += 1;
        }
    }
    let mut settle = Timing::new();
    for _ in 0..1200 { settle.step(&mut world); }
    let [bodies, awake, joints, contacts] = world.load_counts();
    settle.report(&format!("parked_on_water x{n} settle"), &format!(
        "bodies={bodies:.0} awake={awake:.0} joints={joints:.0} contacts={contacts:.0} {}", stages(&world)));
    let mut parked = Timing::new();
    let mut ys = Vec::new();
    for s in 0..1200 {
        parked.step(&mut world);
        if s % 120 == 0 { ys.push((Vec3::from(world.bodies[world.kontras[&1].body].translation()).y * 1000.0).round() / 1000.0); }
    }
    let [bodies, awake, joints, contacts] = world.load_counts();
    parked.report(&format!("parked_on_water x{n}"), &format!(
        "bodies={bodies:.0} awake={awake:.0} joints={joints:.0} contacts={contacts:.0} y={ys:?} {}", stages(&world)));
}

fn rss_kib() -> u64 {
    std::fs::read_to_string("/proc/self/status").ok()
        .and_then(|s| s.lines().find(|l| l.starts_with("VmRSS:"))
            .and_then(|l| l.split_whitespace().nth(1)?.parse().ok()))
        .unwrap_or(0)
}

// native memory per body size. one config per process, the allocator never hands pages back so two
// configs in one run would just measure each other. MEM_COUNT bodies of MEM_BLOCKS solid-ish blocks
#[test]
#[ignore]
fn bench_memory() {
    let count: usize = std::env::var("MEM_COUNT").ok().and_then(|s| s.parse().ok()).unwrap_or(1);
    let blocks: usize = std::env::var("MEM_BLOCKS").ok().and_then(|s| s.parse().ok()).unwrap_or(65_536);
    let side = (blocks as f32).cbrt().ceil() as i32;
    let mut shape = Vec::with_capacity(blocks);
    'fill: for y in 0..side { for z in 0..side { for x in 0..side {
        if shape.len() == blocks { break 'fill; }
        shape.push([x as f32, y as f32, z as f32]);
    }}}
    let masses = vec![1.0; blocks];
    let grid = (count as f32).sqrt().ceil() as usize;
    let spacing = side as f32 + 3.0;
    let mut world = KhysWorld::new();
    let half = ((grid as f32 * spacing) / 32.0).ceil() as i32 + 1;
    flat_ground(&mut world, 99, half);
    let base = rss_kib();
    for i in 0..count {
        let at = |n: usize| (n as f32 - grid as f32 / 2.0) * spacing;
        world.spawn_kontraktion_from_offsets(i as i64 + 1, shape.clone(), &masses, 0,
            [at(i % grid), 101.5 + side as f32 * 0.5, at(i / grid)]);
    }
    let spawned = rss_kib();
    for _ in 0..120 { world.step(1.0 / 60.0); }
    let stepped = rss_kib();
    let total = (count * blocks) as f64;
    let colliders = world.colliders.len();
    let [_, awake, _, contacts] = world.load_counts();
    println!("[mem] {count} x {blocks} blocks | spawn {:.1} MiB ({:.0} B/block) | after 120 steps {:.1} MiB ({:.0} B/block) | colliders={colliders} awake={awake:.0} contacts={contacts:.0}",
        (spawned - base) as f64 / 1024.0, (spawned - base) as f64 * 1024.0 / total,
        (stepped - base) as f64 / 1024.0, (stepped - base) as f64 * 1024.0 / total);
}

// the owner's 2026-12-19 target in the engine alone: Sable-sized 3 x 1 x 1 jenga pieces, `jenga small`
// towers in a grid (36 x 93 layers = 10 044 pieces), standing, then two pieces out of layer 23 of every
// tower and the fall. JENGA="layers towers" resizes, HULL=<blocks> moves the merge threshold
#[test]
#[ignore]
fn bench_small_jenga_swarm() {
    let mut world = KhysWorld::new();
    if let Some(n) = std::env::var("HULL").ok().and_then(|v| v.parse().ok()) { world.hull_min_blocks = n; }
    let size: Vec<i32> = std::env::var("JENGA").unwrap_or("93 36".into()).split(' ').filter_map(|v| v.parse().ok()).collect();
    let (layers, towers) = (size[0], size[1]);
    let across = (towers as f32).sqrt().ceil() as i32;
    let spacing = 6;
    flat_ground(&mut world, 99, (across * spacing / 32) + 2);
    let mut id = 0i64;
    let mut knock = Vec::new();
    for tower in 0..towers {
        let (ax, az) = ((tower % across - across / 2) * spacing, (tower / across - across / 2) * spacing);
        for layer in 0..layers {
            let along = layer % 2 == 0;
            for slot in -1i32..=1 {
                let (sx, sz) = if along { (1, 3) } else { (3, 1) };
                let mut offsets = Vec::new();
                for x in 0..sx { for z in 0..sz {
                    offsets.push([x as f32 - (sx - 1) as f32 / 2.0, 0.0, z as f32 - (sz - 1) as f32 / 2.0]);
                }}
                id += 1;
                let at = [ax as f32 + 0.5 + if along { slot as f32 } else { 0.0 }, 100.5 + layer as f32,
                          az as f32 + 0.5 + if along { 0.0 } else { slot as f32 }];
                world.spawn_kontraktion_from_offsets(id, offsets, &[1.0; 3], 0, at);
                if layer == layers / 4 && slot < 1 { knock.push(id); }
            }
        }
    }
    let steps = std::env::var("KHYS_BENCH_STEPS").ok().and_then(|v| v.parse().ok()).unwrap_or(300);
    let mut standing = Timing::new();
    for _ in 0..steps { standing.step(&mut world); }
    let [_, awake, _, pairs] = world.load_counts();
    standing.report(&format!("small jenga x{id} standing"), &(format!("pairs={pairs} awake={awake} finite={}", finite(&world)) + " " + &stages(&world)));
    for k in &knock { world.destroy_contraption(*k); }
    let mut falling = Timing::new();
    let mut peak = 0.0f32;
    for step in 0..steps * 2 {
        falling.step(&mut world);
        if step % 30 == 0 { peak = peak.max(world.load_counts()[3]); }
    }
    let [_, awake, _, pairs] = world.load_counts();
    falling.report(&format!("small jenga x{id} knocked"), &(format!("peak_pairs={peak} pairs={pairs} awake={awake} finite={}", finite(&world)) + " " + &stages(&world)));
}

// one jenga tower of Sable-sized 3x1x1 pieces left alone on flat ground, or dropped from LIFT blocks. a tower
// nobody touches must stay put; a tower dropped whole must land whole. prints the worst piece drift per second
#[test]
#[ignore]
fn bench_jenga_tower_rest() {
    let mut world = KhysWorld::new();
    if let Some(n) = std::env::var("HULL").ok().and_then(|v| v.parse().ok()) { world.hull_min_blocks = n; }
    let layers: i32 = std::env::var("LAYERS").ok().and_then(|v| v.parse().ok()).unwrap_or(23);
    let lift: f32 = std::env::var("LIFT").ok().and_then(|v| v.parse().ok()).unwrap_or(0.0);
    let mut gap = 0.0f32;
    let secs: usize = std::env::var("SECS").ok().and_then(|v| v.parse().ok()).unwrap_or(30);
    let env = |k: &str| std::env::var(k).ok().and_then(|v| v.parse::<f32>().ok());
    if let Some(v) = env("ITERS") { world.params.num_solver_iterations = v as usize; }
    if let Some(v) = env("RECYCLE") { world.params.contact_recycling = v != 0.0; }
    if let Some(v) = env("CLUSTER") { world.params.contact_clustering = v != 0.0; }
    if let Some(v) = env("CORRECTIVE") { world.params.normalized_max_corrective_velocity = v; }
    if let Some(v) = env("FREQ") { world.params.contact_softness.natural_frequency = v; }
    if let Some(v) = env("GAP") { gap = v; }
    if let Some(v) = env("GRAV") { world.gravity = Vec3::new(0.0, -v, 0.0); }
    if let Some(v) = env("DAMP") { world.params.contact_softness.damping_ratio = v; }
    flat_ground(&mut world, 99, 2);
    for _ in 0..10 { world.step(1.0 / 60.0); }
    let mut start = Vec::new();
    let mut id = 0i64;
    for layer in 0..layers {
        let along = layer % 2 == 0;
        for slot in -1i32..=1 {
            let (sx, sz) = if along { (1, 3) } else { (3, 1) };
            let mut offsets = Vec::new();
            for x in 0..sx { for z in 0..sz {
                offsets.push([x as f32 - (sx - 1) as f32 / 2.0, 0.0, z as f32 - (sz - 1) as f32 / 2.0]);
            }}
            id += 1;
            let at = [0.5 + if along { slot as f32 * (1.0 + gap) } else { 0.0 }, 100.5 + layer as f32 * (1.0 + gap) + lift,
                      0.5 + if along { 0.0 } else { slot as f32 * (1.0 + gap) }];
            world.spawn_kontraktion_from_offsets(id, offsets, &[1.0; 3], 0, at);
            start.push((id, Vec3::new(at[0], at[1] - lift, at[2])));
        }
    }
    let drift = |world: &KhysWorld, start: &Vec<(i64, Vec3)>| start.iter().map(|(id, p)| {
        let t = world.bodies.get(world.kontras[id].body).unwrap().translation();
        let d = Vec3::new(t.x, t.y, t.z) - *p;
        (Vec3::new(d.x, 0.0, d.z).length(), d.y)
    }).fold((0.0f32, 0.0f32), |a, b| (a.0.max(b.0), a.1.min(b.1)));
    let mut asleep_at = None;
    if env("SLEEP").is_some() {
        world.step(1.0 / 60.0);
        for k in world.kontras.values() { world.bodies.get_mut(k.body).unwrap().sleep(); }
    }
    if let Some(at) = env("KNOCK") {
        // a few quiet seconds, then two pieces of layer layers/4 are pulled out
        for _ in 0..(at * 60.0) as usize { world.step(1.0 / 60.0); }
        let layer = (layers / 4) as i64;
        for id in [layer * 3 + 1, layer * 3 + 2] { world.destroy_contraption(id); }
        start.retain(|(id, _)| world.kontras.contains_key(id));
        let mut vpeak = 0.0f32;
        for _ in 0..60 {
            world.step(1.0 / 60.0);
            for k in world.kontras.values() { vpeak = vpeak.max(world.bodies.get(k.body).unwrap().linvel().length()); }
        }
        println!("knocked: peak speed in the next second {vpeak:.2} b/s (free fall over a second is 28)");
    }
    if let Some(ramp) = env("RAMP") {
        let g = world.gravity;
        let steps = (ramp * 60.0) as usize;
        for i in 0..steps { world.gravity = g * ((i + 1) as f32 / steps as f32); world.step(1.0 / 60.0); }
        world.gravity = g;
    }
    if let Some(n) = std::env::var("TRACE").ok().and_then(|v| v.parse::<usize>().ok()) {
        for step in 0..n {
            world.step(1.0 / 60.0);
            let (mut vmax, mut at) = (0.0f32, 0i64);
            for (id, _) in &start {
                let v = world.bodies.get(world.kontras[id].body).unwrap().linvel().length();
                if v > vmax { vmax = v; at = *id; }
            }
            let b = world.bodies.get(world.kontras[&at].body).unwrap();
            println!("step {:>3} vmax={:.3} layer={} vel={:?} awake={}", step + 1, vmax, (at - 1) / 3, b.linvel(), world.load_counts()[1]);
        }
    }
    for s in 0..secs {
        let mut vmax = 0.0f32;
        for _ in 0..60 {
            world.step(1.0 / 60.0);
            for k in world.kontras.values() {
                let b = world.bodies.get(k.body).unwrap();
                vmax = vmax.max(b.linvel().length());
            }
        }
        let [_, awake, _, pairs] = world.load_counts();
        if awake == 0.0 && asleep_at.is_none() { asleep_at = Some(s + 1); }
        let (side, drop) = drift(&world, &start);
        println!("t={:>3}s awake={:>4} pairs={:>5} worst_side_drift={:.3} worst_drop={:.3} vmax={:.3}", s + 1, awake, pairs, side, drop, vmax);
    }
    let (side, drop) = drift(&world, &start);
    println!("jenga tower {layers} layers lift {lift}: asleep at {asleep_at:?} s, worst side drift {side:.3}, worst drop {drop:.3}");
}

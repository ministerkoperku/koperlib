// a hull body has to behave like the same blocks did one collider at a time. every test runs the same
// build both ways and compares what a player would see.
use super::*;

fn ground(world: &mut KhysWorld, wy: i32, half: i32) {
    let (sy, ly) = (sections::sec_coord(wy), sections::sec_local(wy));
    for sx in -half..=half { for sz in -half..=half {
        let mut bits = Box::new([0u64; 64]);
        for lz in 0..16 { for lx in 0..16 {
            let idx = ((ly * 16 + lz) * 16 + lx) as usize;
            bits[idx >> 6] |= 1u64 << (idx & 63);
        }}
        world.sections.upload([sx, sy, sz], bits, 0);
    }}
}

fn water(world: &mut KhysWorld, wy0: i32, wy1: i32, half: i32) {
    for sx in -half..=half { for sz in -half..=half {
        for sy in sections::sec_coord(wy0)..=sections::sec_coord(wy1) {
            if !world.sections.has(&[sx, sy, sz]) { world.sections.upload([sx, sy, sz], Box::new([0u64; 64]), 0); }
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

fn block_of(sx: i32, sy: i32, sz: i32) -> Vec<[f32; 3]> {
    let mut out = Vec::new();
    for x in 0..sx { for y in 0..sy { for z in 0..sz {
        out.push([x as f32 - (sx / 2) as f32, y as f32 - (sy / 2) as f32, z as f32 - (sz / 2) as f32]);
    }}}
    out
}

// the same build twice: index 0 per cube, index 1 on a hull book
fn both(offsets: &[[f32; 3]], mass: f32, at: [f32; 3], prepare: impl Fn(&mut KhysWorld)) -> [KhysWorld; 2] {
    let spawn = |hull_min: usize| {
        let mut world = KhysWorld::new();
        world.hull_min_blocks = hull_min;
        prepare(&mut world);
        world.spawn_kontraktion_from_offsets(1, offsets.to_vec(), &vec![mass; offsets.len()], 0, at);
        world
    };
    let per_cube = spawn(usize::MAX);
    let hull = spawn(1);
    assert!(per_cube.kontras[&1].hull.is_none());
    assert!(hull.kontras[&1].hull.is_some());
    assert!(hull.kontras[&1].colliders.len() * 4 < offsets.len(), "hull kept {} colliders for {} blocks",
        hull.kontras[&1].colliders.len(), offsets.len());
    [per_cube, hull]
}

fn pos(world: &KhysWorld) -> Vec3 {
    let t = world.bodies.get(world.kontras[&1].body).unwrap().translation();
    Vec3::new(t.x, t.y, t.z)
}

#[test]
fn weighs_and_turns_like_the_same_blocks() {
    let mut offsets = block_of(9, 3, 25);
    offsets.retain(|o| o[0] + o[2] * 0.3 < 3.0);
    let mut worlds = both(&offsets, 1.5, [0.0, 200.0, 0.0], |_| {});
    for world in &mut worlds { world.step(1.0 / 60.0); }
    let props: Vec<_> = worlds.iter().map(|w| w.bodies.get(w.kontras[&1].body).unwrap().mass_properties().clone()).collect();
    let (a, b) = (&props[0].local_mprops, &props[1].local_mprops);
    assert!((a.mass() - b.mass()).abs() < 0.05, "mass {} vs {}", a.mass(), b.mass());
    assert!((a.local_com - b.local_com).length() < 1.0e-2, "com {:?} vs {:?}", a.local_com, b.local_com);
    let (ia, ib) = (a.reconstruct_inertia_matrix(), b.reconstruct_inertia_matrix());
    for (x, y) in [(ia.x_axis, ib.x_axis), (ia.y_axis, ib.y_axis), (ia.z_axis, ib.z_axis)] {
        assert!((x - y).length() < ia.x_axis.length() * 0.01, "inertia {x:?} vs {y:?}");
    }
}

#[test]
fn lands_at_the_same_height_and_does_not_sink_or_hop() {
    let offsets = block_of(20, 3, 20);
    let mut worlds = both(&offsets, 1.0, [0.5, 110.0, 0.5], |w| ground(w, 99, 3));
    let mut settled = [0.0f32; 2];
    for (index, world) in worlds.iter_mut().enumerate() {
        for _ in 0..300 { world.step(1.0 / 60.0); }
        settled[index] = pos(world).y;
        let v = world.bodies.get(world.kontras[&1].body).unwrap().linvel();
        assert!(v.length() < 0.05, "still moving at {v:?} (index {index})");
    }
    assert!((settled[0] - settled[1]).abs() < 0.02, "settled {settled:?}");
}

#[test]
fn slides_and_stops_the_same_way() {
    let offsets = block_of(20, 2, 20);
    let mut worlds = both(&offsets, 1.0, [0.5, 103.0, 0.5], |w| ground(w, 99, 5));
    let mut travelled = [0.0f32; 2];
    for (index, world) in worlds.iter_mut().enumerate() {
        // slippery blocks: rapier's own friction decides how far this goes, and both must agree
        let wire: Vec<[f32; 15]> = world.kontras[&1].block_offsets.iter().map(|o| {
            let mut m = [0f32; 15];
            m[0] = 0.02;
            m[9] = o[0]; m[10] = o[1]; m[11] = o[2];
            m[12] = o[0]; m[13] = o[1]; m[14] = o[2];
            m
        }).collect();
        world.set_block_materials(1, &wire);
        for _ in 0..60 { world.step(1.0 / 60.0); }
        let start = pos(world).x;
        let h = world.kontras[&1].body;
        world.bodies.get_mut(h).unwrap().set_linvel(Vec3::new(6.0, 0.0, 0.0), true);
        for _ in 0..240 { world.step(1.0 / 60.0); }
        travelled[index] = pos(world).x - start;
    }
    // ice on ground: the slippery side wins (mix_surfaces), mu 0.02 at 28 b/s^2 barely slows 6 b/s
    // in 4 s. before, rapier's average made it mu 0.36 and the slab stopped after 1.8 blocks
    eprintln!("slid per cube {}, hull {}", travelled[0], travelled[1]);
    assert!(travelled[1] > 15.0, "hull slid {}", travelled[1]);
    assert!((travelled[0] - travelled[1]).abs() < 2.0, "per cube slid {}, hull {}", travelled[0], travelled[1]);
}

#[test]
fn floats_at_the_same_waterline() {
    let offsets = block_of(16, 8, 16);
    let mut worlds = both(&offsets, 0.5, [0.5, 110.0, 0.5], |w| { ground(w, 80, 3); water(w, 81, 110, 3); });
    for world in &mut worlds { world.water_density = 1.0; }
    let mut settled = [0.0f32; 2];
    for (index, world) in worlds.iter_mut().enumerate() {
        for _ in 0..1200 { world.step(1.0 / 60.0); }
        settled[index] = pos(world).y;
    }
    assert!((settled[0] - settled[1]).abs() < 0.3, "floats at {settled:?}");
}

#[test]
fn extreme_drag_pulls_about_the_same() {
    let offsets = block_of(30, 2, 12);
    let mut worlds = both(&offsets, 1.0, [0.0, 300.0, 0.0], |_| {});
    let mut speed = [0.0f32; 2];
    for (index, world) in worlds.iter_mut().enumerate() {
        world.kontras.get_mut(&1).unwrap().aero_mode = AeroMode::Extreme;
        let h = world.kontras[&1].body;
        world.bodies.get_mut(h).unwrap().set_gravity_scale(0.0, true);
        world.bodies.get_mut(h).unwrap().set_linvel(Vec3::new(40.0, 0.0, 0.0), true);
        for _ in 0..120 { world.step(1.0 / 60.0); }
        speed[index] = world.bodies.get(h).unwrap().linvel().length();
    }
    assert!((speed[0] - speed[1]).abs() < 0.5 && speed[1] < 40.0, "speeds {speed:?}");
}

#[test]
fn mined_block_leaves_the_mass_and_the_collision_of_its_chunk() {
    let offsets = block_of(20, 2, 20);
    let mut worlds = both(&offsets, 2.0, [0.5, 200.0, 0.5], |_| {});
    let world = &mut worlds[1];
    world.step(1.0 / 60.0);
    let before = world.bodies.get(world.kontras[&1].body).unwrap().mass();
    assert!(world.remove_block_at_local_offset(1, [0, 0, 0]));
    assert!(world.kontras[&1].hull.as_ref().unwrap().find_cell(&world.kontras[&1].block_offsets, [0, 0, 0]).is_none());
    world.step(1.0 / 60.0);
    let after = world.bodies.get(world.kontras[&1].body).unwrap().mass();
    assert!((before - after - 2.0).abs() < 0.01, "mass {before} -> {after}");
    assert!(world.pending_splits.is_empty(), "a hole in a plate is not a split");
}

#[test]
fn cutting_a_bridge_still_splits_a_hull() {
    // two plates joined by one long beam, far enough apart to count as separate pieces
    let mut offsets = Vec::new();
    for x in 0..12 { for z in 0..12 { offsets.push([x as f32, 0.0, z as f32]); offsets.push([x as f32 + 40.0, 0.0, z as f32]); } }
    for x in 12..40 { offsets.push([x as f32, 0.0, 5.0]); }
    let mut world = KhysWorld::new();
    world.hull_min_blocks = 1;
    world.spawn_kontraktion_from_offsets(1, offsets.clone(), &vec![1.0; offsets.len()], 0, [0.0, 200.0, 0.0]);
    for x in 18..34 { assert!(world.remove_block_at_local_offset(1, [x, 0, 5])); }
    assert!(!world.pending_splits.is_empty(), "the far plate never broke off");
}

#[test]
fn materials_arrive_in_wire_order_and_land_on_their_blocks() {
    let offsets = block_of(8, 8, 16);
    let mut world = KhysWorld::new();
    world.hull_min_blocks = 1;
    world.spawn_kontraktion_from_offsets(1, offsets.clone(), &vec![1.0; offsets.len()], 0, [0.0, 200.0, 0.0]);
    // the wire comes reversed, and only the x = 0 column gets its own friction
    let mut wire: Vec<[f32; 15]> = offsets.iter().rev().map(|o| {
        let mut m = [0f32; 15];
        m[0] = if o[0] == 0.0 { 0.2 } else { 0.9 };
        m[9] = o[0]; m[10] = o[1]; m[11] = o[2];
        m[12] = o[0]; m[13] = o[1]; m[14] = o[2];
        m
    }).collect();
    world.set_block_materials(1, &wire);
    let k = &world.kontras[&1];
    assert_eq!(k.block_offsets.len(), wire.len());
    for (index, material) in wire.iter().enumerate() {
        assert_eq!(k.block_offsets[index], [material[12], material[13], material[14]]);
        assert_eq!(k.hull.as_ref().unwrap().cells[index].friction, material[0]);
    }
    world.step(1.0 / 60.0);
    let frictions: HashSet<u32> = world.kontras[&1].colliders.iter()
        .map(|h| world.colliders[*h].friction().to_bits()).collect();
    assert_eq!(frictions.len(), 2, "each material gets its own collider");
    // a liquid slot leaves the collision and the mass, keeps its index
    wire[0][6] = -1.0;
    world.set_block_materials(1, &wire);
    world.step(1.0 / 60.0);
    let total = world.bodies.get(world.kontras[&1].body).unwrap().mass();
    assert!((total - (offsets.len() as f32 - 1.0)).abs() < 0.05, "mass {total}");
}

#[test]
fn growing_past_the_line_adopts_a_hull_and_keeps_the_mass() {
    let offsets = block_of(5, 5, 5);
    let mut world = KhysWorld::new();
    world.hull_min_blocks = 126;
    world.spawn_kontraktion_from_offsets(1, offsets.clone(), &vec![3.0; offsets.len()], 0, [0.0, 200.0, 0.0]);
    world.step(1.0 / 60.0);
    assert!(world.kontras[&1].hull.is_none());
    world.add_block_at_local_offset(1, [10.0, 0.0, 0.0], 7.0);
    assert!(world.kontras[&1].hull.is_some());
    world.step(1.0 / 60.0);
    let mass = world.bodies.get(world.kontras[&1].body).unwrap().mass();
    assert!((mass - (125.0 * 3.0 + 7.0)).abs() < 0.05, "mass {mass}");
}

#[test]
fn a_hull_hits_another_hull_instead_of_passing_through() {
    let offsets = block_of(10, 10, 10);
    let mut world = KhysWorld::new();
    world.hull_min_blocks = 1;
    world.spawn_kontraktion_from_offsets(1, offsets.clone(), &vec![1.0; 1000], 0, [-8.0, 200.0, 0.0]);
    world.spawn_kontraktion_from_offsets(2, offsets.clone(), &vec![1.0; 1000], 0, [8.0, 200.0, 0.0]);
    for id in [1, 2] {
        let h = world.kontras[&id].body;
        let dir = if id == 1 { 12.0 } else { -12.0 };
        world.bodies.get_mut(h).unwrap().set_linvel(Vec3::new(dir, 0.0, 0.0), true);
        world.bodies.get_mut(h).unwrap().set_gravity_scale(0.0, true);
    }
    for _ in 0..120 { world.step(1.0 / 60.0); }
    let a = world.bodies.get(world.kontras[&1].body).unwrap().translation().x;
    let b = world.bodies.get(world.kontras[&2].body).unwrap().translation().x;
    assert!(b - a > 9.5, "bodies overlap: {a} {b}");
}

// a floor is flat, however many sections it is cut into. this stopped dead from any speed
#[test]
fn a_body_across_a_section_seam_slides_like_one_inside_a_section() {
    for (label, at) in [("seam", 0.5f32), ("inside", 8.0)] {
        let offsets = block_of(4, 1, 4);
        let mut world = KhysWorld::new();
        ground(&mut world, 99, 5);
        world.spawn_kontraktion_from_offsets(1, offsets.clone(), &vec![1.0; offsets.len()], 0, [at, 103.0, at]);
        for _ in 0..60 { world.step(1.0 / 60.0); }
        let start = pos(&world).x;
        let h = world.kontras[&1].body;
        world.bodies.get_mut(h).unwrap().set_linvel(Vec3::new(6.0, 0.0, 0.0), true);
        for _ in 0..120 { world.step(1.0 / 60.0); }
        let slid = pos(&world).x - start;
        // 6 b/s against mu 0.75 at 28 b/s^2 stops after 0.86 blocks
        assert!((slid - 0.86).abs() < 0.25, "{label}: slid {slid}");
        assert!((pos(&world).y - 100.5).abs() < 0.02, "{label}: sank or hopped to {}", pos(&world).y);
    }
}

// the seam fix must not open real walls: a step in the ground still stops a body
#[test]
fn a_real_step_in_the_ground_still_stops_a_body() {
    let mut world = KhysWorld::new();
    ground(&mut world, 99, 5);
    // a wall one block high across the seam at x = 16, spanning a whole section
    let (sy, ly) = (sections::sec_coord(100), sections::sec_local(100));
    for sz in -1..=1 {
        let mut bits = Box::new([0u64; 64]);
        for lz in 0..16 {
            let idx = ((ly * 16 + lz) * 16) as usize;
            bits[idx >> 6] |= 1u64 << (idx & 63);
        }
        world.sections.upload([1, sy, sz], bits, 0);
    }
    let offsets = block_of(4, 1, 4);
    world.spawn_kontraktion_from_offsets(1, offsets.clone(), &vec![1.0; offsets.len()], 0, [10.0, 101.0, 0.5]);
    for _ in 0..30 { world.step(1.0 / 60.0); }
    let h = world.kontras[&1].body;
    for _ in 0..120 {
        let vy = world.bodies.get(h).unwrap().linvel().y;
        world.bodies.get_mut(h).unwrap().set_linvel(Vec3::new(10.0, vy, 0.0), true);
        world.step(1.0 / 60.0);
    }
    assert!(pos(&world).x < 15.5, "drove through the wall to {}", pos(&world).x);
}

// flying into chunks nobody loaded: it waits in the air instead of falling out of the world, then goes
// on with the motion it had
#[test]
fn a_giant_waits_for_its_terrain_with_its_motion_kept() {
    let offsets = block_of(10, 10, 10);
    let mut world = KhysWorld::new();
    world.hull_min_blocks = 1;
    world.terrain_y_bounds = Some((-4, 19));
    world.spawn_kontraktion_from_offsets(1, offsets.clone(), &vec![1.0; 1000], 0, [0.0, 200.0, 0.0]);
    let h = world.kontras[&1].body;
    world.bodies.get_mut(h).unwrap().set_linvel(Vec3::new(5.0, 0.0, 0.0), true);
    for _ in 0..60 { world.step(1.0 / 60.0); }
    assert!((pos(&world).y - 200.0).abs() < 1.0e-3, "fell to {}", pos(&world).y);
    assert!(pos(&world).x.abs() < 1.0e-3);
    // it waits as Fixed, out of the solver; the motion it goes on with is kept aside
    assert!(world.bodies.get(h).unwrap().is_fixed(), "waits awake instead of parked");
    assert_eq!(world.waiting_giants.get(&h).map(|m| m.0.x), Some(5.0), "lost its motion waiting");
    for sx in -8..=8 { for sz in -8..=8 { for sy in -4..=19 {
        world.sections.upload([sx, sy, sz], Box::new([0u64; 64]), 0);
    }}}
    for _ in 0..30 { world.step(1.0 / 60.0); }
    assert!(pos(&world).x > 1.0, "never moved on, x {}", pos(&world).x);
    assert!(pos(&world).y < 199.0, "never fell, y {}", pos(&world).y);
}

// the wire's one-block update ends up where the full send would have put it
#[test]
fn one_cell_material_lands_on_its_block_only() {
    let offsets = block_of(8, 8, 16);
    let mut world = KhysWorld::new();
    world.hull_min_blocks = 1;
    world.spawn_kontraktion_from_offsets(1, offsets.clone(), &vec![1.0; offsets.len()], 0, [0.0, 200.0, 0.0]);
    let target = offsets[100];
    let mut material = [0f32; 15];
    material[0] = 0.125;
    material[9] = target[0]; material[10] = target[1]; material[11] = target[2];
    material[12] = target[0]; material[13] = target[1]; material[14] = target[2];
    let slab: [f32; 11] = [0.0, 0.0, -0.25, 0.0, 0.5, 0.25, 0.5, 0.0, 0.0, 0.0, 1.0];
    world.set_cell_material(1, &material, &[slab]);
    world.step(1.0 / 60.0);
    let book = world.kontras[&1].hull.as_ref().unwrap();
    let index = book.find_exact(&world.kontras[&1].block_offsets, target).unwrap();
    assert_eq!(book.cells[index].friction, 0.125);
    assert_eq!(book.custom(index).unwrap().len(), 1, "its shape box got lost");
    assert_eq!(book.cells.iter().filter(|c| c.friction == 0.125).count(), 1);
    let frictions: HashSet<u32> = world.kontras[&1].colliders.iter()
        .map(|h| world.colliders[*h].friction().to_bits()).collect();
    assert_eq!(frictions.len(), 2);
}

// the nose of a very long body over chunks nobody loaded must not freeze the whole thing
#[test]
fn a_giant_with_only_its_edge_over_unknown_terrain_keeps_moving() {
    let offsets = block_of(40, 4, 4);
    let mut world = KhysWorld::new();
    world.hull_min_blocks = 1;
    world.terrain_y_bounds = Some((-4, 19));
    for sx in -1..=1 { for sz in -2..=2 { for sy in -4..=19 {
        world.sections.upload([sx, sy, sz], Box::new([0u64; 64]), 0);
    }}}
    world.spawn_kontraktion_from_offsets(1, offsets.clone(), &vec![1.0; offsets.len()], 0, [8.0, 200.0, 8.0]);
    let h = world.kontras[&1].body;
    world.bodies.get_mut(h).unwrap().set_gravity_scale(0.0, true);
    world.bodies.get_mut(h).unwrap().set_linvel(Vec3::new(5.0, 0.0, 0.0), true);
    for _ in 0..30 { world.step(1.0 / 60.0); }
    assert!(pos(&world).x > 9.0, "frozen at x {}", pos(&world).x);
}

// flying into something that does not move: it stops against it, and does not come back faster than a
// gentle push out of the overlap
#[test]
fn a_fast_hull_stops_on_a_held_hull_without_a_big_rebound() {
    let offsets = block_of(40, 12, 12);
    let mut world = KhysWorld::new();
    world.hull_min_blocks = 1;
    let masses = vec![1.0; offsets.len()];
    world.spawn_kontraktion_from_offsets(1, offsets.clone(), &masses, 0, [0.0, 300.0, 0.0]);
    world.spawn_kontraktion_from_offsets(2, offsets.clone(), &masses, 0, [60.0, 300.0, 0.0]);
    world.set_frozen(2, true);
    let h = world.kontras[&1].body;
    world.bodies.get_mut(h).unwrap().set_gravity_scale(0.0, true);
    world.bodies.get_mut(h).unwrap().set_linvel(Vec3::new(40.0, 0.0, 0.0), true);
    let mut furthest = f32::MIN;
    for _ in 0..240 {
        world.step(1.0 / 60.0);
        furthest = furthest.max(pos(&world).x);
    }
    let last = pos(&world).x;
    println!("furthest {furthest} last {last} speed {:?}", world.bodies.get(h).unwrap().linvel());
    assert!(furthest < 21.0, "went through the held hull to {furthest}");
    assert!(furthest > 15.0, "stopped short at {furthest}");
    assert!(world.bodies.get(h).unwrap().linvel().length() < 12.0, "rebounded at {:?}", world.bodies.get(h).unwrap().linvel());
}

fn up_tilt(world: &KhysWorld, id: i64) -> f32 {
    let r = world.bodies.get(world.kontras[&id].body).unwrap().rotation();
    let up = Quat::from_xyzw(r.x, r.y, r.z, r.w) * Vec3::Y;
    up.y.clamp(-1.0, 1.0).acos().to_degrees()
}

// the trailer's domino: each slab has to tip the next one, awake or asleep, on chunk colliders or per cube
#[test]
fn a_row_of_big_slabs_falls_like_dominoes() {
    for hull_min in [usize::MAX, 1] {
        let mut world = KhysWorld::new();
        world.hull_min_blocks = hull_min;
        ground(&mut world, 99, 10);
        let offsets = block_of(3, 24, 12);
        for i in 0..6 {
            world.spawn_kontraktion_from_offsets(i + 1, offsets.clone(), &vec![1.0; offsets.len()], 0, [10.0 + i as f32 * 12.0, 112.0, 8.0]);
        }
        for _ in 0..600 { world.step(1.0 / 60.0); }
        let h = world.kontras[&1].body;
        let b = world.bodies.get_mut(h).unwrap();
        let (m, t) = (b.mass(), b.translation());
        b.apply_impulse_at_point(Vec3::new(m * 5.0, 0.0, 0.0), Vec3::new(t.x, t.y + 11.0, t.z), true);
        for _ in 0..600 { world.step(1.0 / 60.0); }
        for id in 1..=6 {
            assert!(up_tilt(&world, id) > 60.0, "slab {id} tilted only {} (hull_min {hull_min})", up_tilt(&world, id));
        }
    }
}

// owner 2026-11-06: 3526 micro blocks stretched across a body. a micro cell's collider is already a
// compound, the body crossed the hull line, the cell went into the chunk's compound as it was, and parry
// aborts the whole game on a compound inside a compound
#[test]
fn micro_cell_survives_the_body_crossing_the_hull_line() {
    let mut world = KhysWorld::new();
    world.hull_min_blocks = 5;
    world.spawn_kontraktion_from_offsets(1, vec![[0.0, 0.0, 0.0], [1.0, 0.0, 0.0]], &[1.0, 1.0], 0, [0.0, 100.0, 0.0]);
    let parts = vec![
        (Pose::from_translation(Vec3::new(-0.25, 0.0, 0.0)), SharedShape::cuboid(0.25, 0.25, 0.25)),
        (Pose::from_translation(Vec3::new(0.25, 0.0, 0.0)), SharedShape::cuboid(0.25, 0.25, 0.25)),
    ];
    let handle = world.kontras[&1].colliders[1];
    world.colliders.get_mut(handle).unwrap().set_shape(SharedShape::compound(parts));
    for x in 2..8 { world.add_block_at_local_offset(1, [x as f32, 0.0, 0.0], 1.0); }
    let k = &world.kontras[&1];
    assert!(k.hull.is_some(), "the body should have crossed the hull line");
    let mut pieces = 0;
    for handle in &k.colliders {
        let compound = world.colliders.get(*handle).unwrap().shape().as_compound().expect("a hull chunk is a compound");
        for (_, child) in compound.shapes() {
            assert!(child.as_compound().is_none(), "a compound inside a compound");
            pieces += 1;
        }
    }
    assert!(pieces >= 2, "the micro cell's own boxes are gone");
    // and it stays where it was: its boxes on the second block, one on each side of x = 1
    let book = k.hull.as_ref().unwrap();
    let custom = book.custom(1).expect("the micro cell lost its custom shape");
    assert_eq!(custom.len(), 2);
    assert!((custom[0].0.translation.x.abs() - 0.25).abs() < 1.0e-4, "pose relative to its cell: {:?}", custom[0].0);
}

// owner 2026-11-21: flying a micro-block airship grew the game to 40-50 GB. every material push
// cleared each cell's custom boxes and appended a fresh list, the old ones stayed in the book
#[test]
fn material_pushes_reuse_custom_shape_slots() {
    let offsets = block_of(3, 3, 3);
    let cells = offsets.iter().map(|_| HullCell::plain(1.0)).collect();
    let mut book = HullBook::new(&offsets, cells);
    // a quarter-grid micro cell with a few pieces: resolution 4, cell bits in [7] and [8]
    let mut material = [0f32; 15];
    material[0] = 0.8;
    material[6] = 4.0;
    material[7] = f32::from_bits(0b1011_0110);
    for _ in 0..200 {
        for (index, off) in offsets.iter().enumerate() {
            apply_hull_material(&mut book, index, *off, &material);
        }
    }
    assert_eq!(book.custom_slots(), offsets.len(), "material pushes piled up custom shape lists");
    assert!(offsets.iter().enumerate().all(|(i, _)| book.custom(i).is_some_and(|p| p.len() == 5)));
    // removing a block hands its slot back
    let mut offsets = offsets;
    book.swap_remove(&offsets, 4);
    offsets.swap_remove(4);
    let off = offsets[4];
    apply_hull_material(&mut book, 4, off, &material);
    assert_eq!(book.custom_slots(), 27);
}

#[test]
fn explicit_full_cube_shapes_merge_after_spawn_and_edits() {
    let mut world = KhysWorld::new();
    world.hull_min_blocks = 32;
    let offsets: Vec<_> = (0..9).flat_map(|x| {
        (0..2).flat_map(move |y| (0..3).map(move |z| [x as f32, y as f32, z as f32]))
    }).collect();
    world.spawn_kontraktion_from_offsets(1, offsets, &[1.0; 54], 0, [0.0, 100.0, 0.0]);
    let cube = [0.0, 0.0, 0.0, 0.0, 0.5, 0.5, 0.5, 0.0, 0.0, 0.0, 1.0];
    let shapes: Vec<_> = (0..54).map(|index| {
        let mut shape = cube;
        shape[0] = index as f32;
        shape
    }).collect();
    world.set_block_shapes(1, &shapes);
    world.flush_hull(1);

    let parts = |world: &KhysWorld| {
        let collider = &world.colliders[world.kontras[&1].colliders[0]];
        collider.shape().as_compound().unwrap().shapes().len()
    };
    assert_eq!(parts(&world), 1, "an explicit full cube should merge with its neighbours");

    let mut material = [0.0; 15];
    material[0] = 0.8;
    let mut shifted = cube;
    shifted[1] = 0.125;
    world.set_cell_material(1, &material, &[shifted]);
    world.flush_hull(1);
    assert!(parts(&world) > 1, "a shifted cube needs its own collider geometry");
    world.set_cell_material(1, &material, &[cube]);
    world.flush_hull(1);
    assert_eq!(parts(&world), 1, "restoring a full cube should merge the edited cell again");
}

// a body frozen far from every player and then parked (a lift takes it): the thaw used to hand it its old
// motion back, and it left the lift
#[test]
fn a_frozen_body_that_gets_parked_stays_parked_after_the_thaw() {
    let mut world = KhysWorld::new();
    world.spawn_kontraktion_from_offsets(1, vec![[0.0, 0.0, 0.0]], &[1.0], 0, [0.0, 50.0, 0.0]);
    let h = world.kontras[&1].body;
    world.bodies.get_mut(h).unwrap().set_linvel(Vec3::new(5.0, 0.0, 0.0), true);
    world.set_frozen(1, true);
    world.set_parked(1, true);
    world.set_frozen(1, false);
    for _ in 0..30 { world.step(1.0 / 60.0); }
    assert!(world.bodies.get(h).unwrap().is_fixed(), "the thaw unparked it");
    assert!((pos(&world) - Vec3::new(0.0, 50.0, 0.0)).length() < 1.0e-3, "moved to {:?}", pos(&world));
}

// the buzz gate (rapier fork): a standing tower must fall asleep, a thing swinging or crawling must not
use super::*;

fn ground(w: &mut KhysWorld) {
    let (sy, ly) = (sections::sec_coord(-1), sections::sec_local(-1));
    for sx in -2..=2 { for sz in -2..=2 {
        let mut bits = Box::new([0u64; 64]);
        for lz in 0..16 { for lx in 0..16 {
            let idx = ((ly * 16 + lz) * 16 + lx) as usize;
            bits[idx >> 6] |= 1u64 << (idx & 63);
        }}
        w.sections.upload([sx, sy, sz], bits, 0);
        for up in 1..=3 { w.sections.upload([sx, sy + up, sz], Box::new([0u64; 64]), 0); }
    }}
}

// first step a body is asleep, or None
fn asleep_after(w: &mut KhysWorld, h: RigidBodyHandle, steps: usize) -> Option<usize> {
    for step in 0..steps {
        w.step(1.0 / 60.0);
        if w.bodies[h].is_sleeping() { return Some(step); }
    }
    None
}

// a 3 block pendulum swinging at 1 b/s. the reversal-counting gate froze it mid-swing after 4.2 s
#[test]
fn swinging_pendulum_stays_awake() {
    let mut w = KhysWorld::new();
    w.spawn_kontraktion_from_offsets(1, vec![[0.0, 0.0, 0.0]], &[4.0], 0, [0.5, 100.5, 0.5]);
    w.spawn_kontraktion_from_offsets(2, vec![[0.0, 0.0, 0.0]], &[4.0], 0, [0.5, 97.5, 0.5]);
    w.bodies.get_mut(w.kontras[&1].body).unwrap().set_body_type(RigidBodyType::Fixed, true);
    w.process_cmd(PhysicsCmd::CreateRevoluteJoint {
        joint_id: 1, a: 1, b: 2, anchor_a: [0.0, 0.0, 0.0], anchor_b: [0.0, 3.0, 0.0], axis: [0.0, 0.0, 1.0],
    });
    let h = w.kontras[&2].body;
    w.bodies.get_mut(h).unwrap().set_linvel(Vec3::new(1.0, 0.0, 0.0), true);
    let slept = asleep_after(&mut w, h, 900);
    assert!(slept.is_none(), "a swinging pendulum fell asleep at {:.2} s", slept.unwrap_or(0) as f32 / 60.0);
}

// koper's in-game jenga plank, 9 x 3 x 2, twelve layers. it must stop costing the full step
#[test]
fn standing_jenga_tower_falls_asleep() {
    let mut w = KhysWorld::new();
    ground(&mut w);
    let mut id = 0;
    for layer in 0..12 {
        for slot in -1i32..=1 {
            let along = layer % 2 == 0;
            let (hx, hz) = if along { (3, 9) } else { (9, 3) };
            let mut offsets = Vec::new();
            for x in 0..hx { for y in 0..2 { for z in 0..hz {
                offsets.push([x as f32 - (hx / 2) as f32, y as f32 - 0.5, z as f32 - (hz / 2) as f32]);
            }}}
            id += 1;
            let shift = (slot * 3) as f32;
            let at = if along { [shift + 0.5, 1.0 + 2.0 * layer as f32, 0.5] } else { [0.5, 1.0 + 2.0 * layer as f32, shift + 0.5] };
            w.spawn_kontraktion_from_offsets(id, offsets.clone(), &vec![1.0; offsets.len()], 0, at);
        }
    }
    let top = w.kontras[&id].body;
    let start = w.bodies[top].translation();
    let slept = asleep_after(&mut w, top, 600);
    let end = w.bodies[top].translation();
    assert!(slept.is_some(), "a standing 12 layer tower was still awake after 10 s");
    assert!((end - start).length() < 0.5, "the tower moved {} blocks while settling", (end - start).length());
}

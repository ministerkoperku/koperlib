use super::*;

fn owner_car() -> KhysWorld {
    let scene: serde_json::Value =
        serde_json::from_str(include_str!("fixtures/owner-steering.json")).unwrap();
    let f = |v: &serde_json::Value| v.as_f64().unwrap() as f32;
    let v3 = |v: &serde_json::Value| [f(&v[0]), f(&v[1]), f(&v[2])];
    let pos = |v: &serde_json::Value| [f(&v[0]) + 304.0, f(&v[1]) - 60.0, f(&v[2]) - 432.0];
    let mut world = KhysWorld::new();
    for sx in -4..=4 {
        for sz in -4..=4 {
            let mut floor = Box::new([0u64; 64]);
            for z in 0..16 {
                for x in 0..16 {
                    let index = (3 * 16 + z) * 16 + x;
                    floor[index >> 6] |= 1 << (index & 63);
                }
            }
            world.sections.upload([sx + 19, -4, sz - 27], floor, 0);
        }
    }
    let bodies = scene["bodies"].as_array().unwrap();
    for body in bodies {
        let id = body["id"].as_i64().unwrap();
        let offsets = body["offsets"].as_array().unwrap().iter().map(v3).collect();
        let masses: Vec<_> = body["masses"].as_array().unwrap().iter().map(f).collect();
        world.spawn_kontraktion_from_offsets(id, offsets, &masses, 0, pos(&body["pos"]));
        let raw: Vec<_> = body["materials"]
            .as_array()
            .unwrap()
            .iter()
            .map(f)
            .collect();
        let materials: Vec<[f32; 15]> = raw
            .chunks_exact(15)
            .map(|c| c.try_into().unwrap())
            .collect();
        world.set_block_materials(id, &materials);
        let raw: Vec<_> = body["shapes"].as_array().unwrap().iter().map(f).collect();
        let shapes: Vec<[f32; 11]> = raw
            .chunks_exact(11)
            .map(|c| c.try_into().unwrap())
            .collect();
        world.set_block_shapes(id, &shapes);
    }
    for joint in scene["joints"].as_array().unwrap() {
        let (id, a, b) = (
            joint["id"].as_i64().unwrap(),
            joint["a"].as_i64().unwrap(),
            joint["b"].as_i64().unwrap(),
        );
        world.create_joint(
            id,
            a,
            b,
            v3(&joint["anchor_a"]),
            v3(&joint["anchor_b"]),
            v3(&joint["axis"]),
            joint["prismatic"].as_bool().unwrap(),
        );
        if let Some(limits) = joint["limits"].as_array() {
            world.process_cmd(PhysicsCmd::JointSetLimits {
                joint_id: id,
                min: f(&limits[0]),
                max: f(&limits[1]),
            });
        }
        if joint["prismatic"] == true {
            world.process_cmd(PhysicsCmd::JointSetMotorPosition {
                joint_id: id,
                target_pos: 0.0,
                stiffness: if id == 37 { 2494.1838 } else { 2950.0369 },
                damping: if id == 37 { 502.39395 } else { 548.4243 },
                max_force: 181052.64,
                force_based: true,
            });
        }
    }
    for body in bodies {
        let r = &body["rot"];
        world.set_transform(
            body["id"].as_i64().unwrap(),
            pos(&body["pos"]),
            [f(&r[0]), f(&r[1]), f(&r[2]), f(&r[3])],
        );
    }
    world
}

#[test]
fn steering_holds_the_seat_angle_with_suspensions_and_large_wheels() {
    for run in 0..8 {
        let mut world = owner_car();
        for n in 0..24 {
            world.spawn_kontraktion_from_offsets(
                1000 + n,
                vec![[0.0; 3]],
                &[2.0],
                0,
                [20.0 + n as f32, 8.0, 0.0],
            );
        }
        let mut aim = 0.0f32;
        let mut worst = 0.0f32;
        let mut worst_travel = 0.0f32;
        for (phase, wanted) in [0.0f32, -0.6, 0.0, 0.6, 0.0].into_iter().enumerate() {
            for tick in 0..40 {
                let rate = if wanted == 0.0 { 0.18 } else { 0.12 };
                aim += (wanted - aim).clamp(-rate, rate);
                let target = aim;
                for joint_id in [35, 36] {
                    let actual = world.build_snapshot().joints[&joint_id][0];
                    let mut low = target - 0.005f32;
                    let mut high = target + 0.005f32;
                    if actual < low - 0.12 {
                        low = actual + 0.12;
                    }
                    if actual > high + 0.12 {
                        high = actual - 0.12;
                    }
                    let data = world
                        .impulse_joints
                        .get(world.joints[&joint_id].handle)
                        .unwrap()
                        .data;
                    if data.limits[JointAxis::AngX as usize].min != low.min(high)
                        || data.limits[JointAxis::AngX as usize].max != low.max(high)
                    {
                        world.process_cmd(PhysicsCmd::JointSetLimits {
                            joint_id,
                            min: low.min(high),
                            max: low.max(high),
                        });
                    }
                    if true {
                        world.process_cmd(PhysicsCmd::JointSetMotorPosition {
                            joint_id,
                            target_pos: target,
                            stiffness: 900.0 * 9662.802,
                            damping: 60.0 * 9662.802,
                            max_force: 9662.802,
                            force_based: true,
                        });
                    }
                }
                for joint_id in [32, 33, 34, 38] {
                    let sign = if joint_id == 34 || joint_id == 38 {
                        -1.0
                    } else {
                        1.0
                    };
                    if tick == 0 {
                        world.process_cmd(PhysicsCmd::JointSetMotor {
                            joint_id,
                            target_vel: if phase == 0 {
                                0.0
                            } else {
                                sign * 21.9675 * (1.0 + if std::env::var_os("STEER_DIFF").is_some() { sign * target * 0.35 / 0.6 } else { 0.0 })
                            },
                            max_force: 2990.0,
                        });
                    }
                }
                for _ in 0..3 {
                    world.step(1.0 / 60.0);
                }
                let snapshot = world.build_snapshot();
                if tick >= 10 {
                    for joint_id in [35, 36] {
                        let error = (snapshot.joints[&joint_id][0] - target).abs();
                        worst = worst.max(error);
                    }
                    for joint_id in [29, 30, 31, 37] {
                        let rec = world.joints[&joint_id];
                        let a = &world.bodies[world.kontras[&rec.a].body];
                        let b = &world.bodies[world.kontras[&rec.b].body];
                        let travel = (b.position() * rec.anchor_b - a.position() * rec.anchor_a)
                            .dot(a.rotation() * rec.axis);
                        worst_travel = worst_travel.max((-0.75 - travel).max(travel));
                    }
                }
            }
            eprintln!("STEERING run {run} phase {phase} target {wanted}: worst angle {worst}, travel violation {worst_travel}");
        }
        assert!(worst < 0.03, "the wheel ignored the seat by {worst} rad");
        assert!(
            worst_travel < 0.05,
            "the suspension exceeded its travel by {worst_travel} blocks"
        );
    }
}

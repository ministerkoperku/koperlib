// Bottom-up shock propagation pass for tall resting stacks (3D).
// Groups vertical supporting contacts by upper body, sorted bottom-up by body height.
// For each upper body, treats all lower bodies as infinite mass and solves its supporting
// contacts simultaneously (damped Jacobi across the body's contacts, 2 micro-sweeps).
// Simultaneous per-body solves keep balanced multi-contact planks rock-steady (zero rocking
// amplification across 93+ layers) while preserving real tipping torque on cantilevered planks.

use crate::alloc_prelude::*;
use crate::math::{Real, Vector};
use parry::math::SIMD_WIDTH;
use simba::simd::SimdValue;

use super::{GroupLayout, SharedCtx};

// One vertical contact lane scheduled for shock propagation, sorted by (upper_y, upper_id).
#[derive(Copy, Clone)]
pub(super) struct ShockEntry {
    pub upper_y: f32,
    pub upper_id: u32,
    // Low 4 bits: SIMD lane (0..SIMD_WIDTH). Bit 4: body1 is upper. Upper bits: chunk_id.
    pub packed: u32,
}

impl ShockEntry {
    #[inline]
    fn new(upper_y: f32, upper_id: u32, chunk_id: usize, lane: usize, body1_upper: bool) -> Self {
        let packed = ((chunk_id as u32) << 5) | ((body1_upper as u32) << 4) | (lane as u32);
        Self {
            upper_y,
            upper_id,
            packed,
        }
    }

    #[inline]
    fn chunk_id(self) -> usize {
        (self.packed >> 5) as usize
    }

    #[inline]
    fn body1_upper(self) -> bool {
        ((self.packed >> 4) & 1) != 0
    }

    #[inline]
    fn lane(self) -> usize {
        (self.packed & 0xF) as usize
    }
}

// Minimum |normal.y| for a contact to count as vertical stack support (~31 deg from vertical).
const MIN_VERTICAL_NORMAL: Real = 0.85;
// Micro-iterations per upper body over its own supporting contacts (all in registers/L1).
const BODY_MICRO_ITERS: usize = 2;
// Skip shock propagation on bodies already tipping or sliding fast so collapsing towers fall freely.
const MAX_SHOCK_ANGVEL_SQ: Real = 0.25; // (0.5 rad/s)^2
const MAX_SHOCK_HORIZ_VEL_SQ: Real = 1.0; // (1.0 b/s)^2
// Max horizontal lever arm (blocks) from COM to the mean support point: beyond this the body
// is cantilevered/unstable and must be left to normal PGS so it tips over realistically.
const MAX_SUPPORT_LEVER_SQ: Real = 0.36; // (0.6 blocks)^2
// Micro-creep friction speed ceiling: damps tiny resting jitter without gluing sliding/falling stacks.
const MICRO_FRICTION_SPEED: Real = 0.15;

// Collects vertical supporting contacts in `group` and sorts them bottom-up by (upper_y, upper_id).
// Clears `out` when there is no dynamic-on-dynamic stacking so non-stacking scenes pay nothing.
#[cfg(feature = "dim3")]
pub(super) unsafe fn build_shock_order(
    ctx: &SharedCtx,
    group: &GroupLayout,
    out: &mut Vec<ShockEntry>,
) {
    out.clear();
    if !ctx.use_twist || group.chunks.is_empty() {
        return;
    }

    let solver_bodies = unsafe { &(*ctx.velocity_solver).solver_bodies };
    let poses = &solver_bodies.poses;
    let mut dynamic_stack_contacts = 0usize;

    for chunk_id in group.chunks.clone() {
        let c = unsafe { &*ctx.twist_constraints.add(chunk_id) };
        if c.num_contacts == 0 {
            continue;
        }
        for lane in 0..SIMD_WIDTH {
            if c.manifold_id[lane].is_padding() {
                continue;
            }
            let dir1_y = c.dir1.y.extract(lane);
            if dir1_y.abs() <= MIN_VERTICAL_NORMAL {
                continue;
            }
            let body1_upper = dir1_y > 0.0;
            let (upper_id, lower_id) = if body1_upper {
                (c.solver_vel1[lane], c.solver_vel2[lane])
            } else {
                (c.solver_vel2[lane], c.solver_vel1[lane])
            };
            if upper_id == u32::MAX || (upper_id as usize) >= poses.len() {
                continue;
            }
            if lower_id != u32::MAX && (lower_id as usize) < poses.len() {
                dynamic_stack_contacts += 1;
            }
            let upper_y = poses[upper_id as usize].translation.y as f32;
            out.push(ShockEntry::new(
                upper_y,
                upper_id,
                chunk_id,
                lane,
                body1_upper,
            ));
        }
    }

    if dynamic_stack_contacts == 0 {
        out.clear();
        return;
    }

    out.sort_unstable_by(|a, b| {
        a.upper_y
            .total_cmp(&b.upper_y)
            .then_with(|| a.upper_id.cmp(&b.upper_id))
    });
}

#[cfg(not(feature = "dim3"))]
pub(super) unsafe fn build_shock_order(
    _ctx: &SharedCtx,
    _group: &GroupLayout,
    out: &mut Vec<ShockEntry>,
) {
    out.clear();
}

// Runs one bottom-up shock propagation sweep over `entries`.
// Contacts sharing the same `upper_id` are contiguous and solved together in a Jacobi
// average so balanced multi-support bodies never rock-amplify while single-edge supports
// still produce full tipping torque.
#[cfg(feature = "dim3")]
pub(super) unsafe fn solve_shock_propagation(ctx: &SharedCtx, entries: &[ShockEntry]) {
    if entries.is_empty() {
        return;
    }

    let solver_bodies = unsafe { &mut (*ctx.velocity_solver).solver_bodies };
    let num_bodies = solver_bodies.len();
    // Propagates instability upward: if a body is cantilevered or already tipping/sliding,
    // every body resting on top of it is also skipped so the entire upper column transfers
    // its real weight through PGS and topples naturally.
    let mut unstable = vec![false; num_bodies];
    let len = entries.len();
    let mut start = 0;

    while start < len {
        let upper_id = entries[start].upper_id;
        let mut end = start + 1;
        while end < len && entries[end].upper_id == upper_id {
            end += 1;
        }

        let mut vel_u = solver_bodies.get_vel(upper_id);
        let horiz_sq = vel_u.linear.x * vel_u.linear.x + vel_u.linear.z * vel_u.linear.z;
        let mut is_unstable = vel_u.angular.length_squared() > MAX_SHOCK_ANGVEL_SQ
            || horiz_sq > MAX_SHOCK_HORIZ_VEL_SQ;
        if !is_unstable {
            // Check geometric support balance across ALL supporting contacts of this body
            // (not only those with dvel < 0 this substep) and propagate instability upward.
            let mut sum_geom_lever = Vector::ZERO;
            let mut geom_contacts = 0usize;
            for &entry in &entries[start..end] {
                let c = unsafe { &*ctx.twist_constraints.add(entry.chunk_id()) };
                let lane = entry.lane();
                let body1_upper = entry.body1_upper();
                let lower_id = if body1_upper {
                    c.solver_vel2[lane]
                } else {
                    c.solver_vel1[lane]
                };
                if lower_id != u32::MAX
                    && (lower_id as usize) < num_bodies
                    && unstable[lower_id as usize]
                {
                    is_unstable = true;
                    break;
                }
                let num_contacts = c.num_contacts as usize;
                let mut sum_t = Vector::ZERO;
                let mut pts = 0usize;
                for k in 0..num_contacts {
                    let np = &c.normal_part[k];
                    if np.r.extract(lane) <= 0.0 {
                        continue;
                    }
                    if body1_upper {
                        sum_t += Vector::new(
                            np.torque_dir1.x.extract(lane),
                            np.torque_dir1.y.extract(lane),
                            np.torque_dir1.z.extract(lane),
                        );
                    } else {
                        sum_t += Vector::new(
                            np.torque_dir2.x.extract(lane),
                            np.torque_dir2.y.extract(lane),
                            np.torque_dir2.z.extract(lane),
                        );
                    }
                    pts += 1;
                }
                if pts > 0 {
                    sum_geom_lever += sum_t / pts as Real;
                    geom_contacts += 1;
                }
            }
            if !is_unstable && geom_contacts > 0 {
                let mean_lever = sum_geom_lever / geom_contacts as Real;
                if mean_lever.length_squared() > MAX_SUPPORT_LEVER_SQ {
                    is_unstable = true;
                }
            }
        }
        if is_unstable {
            if (upper_id as usize) < num_bodies {
                unstable[upper_id as usize] = true;
            }
            start = end;
            continue;
        }
        let mut any_changed = false;

        for micro_iter in 0..BODY_MICRO_ITERS {
            let mut sum_dv_lin = Vector::ZERO;
            let mut sum_dv_ang = Vector::ZERO;
            let mut fired = 0usize;

            for &entry in &entries[start..end] {
                let chunk_id = entry.chunk_id();
                let lane = entry.lane();
                let body1_upper = entry.body1_upper();
                let c = unsafe { &*ctx.twist_constraints.add(chunk_id) };

                let lower_id = if body1_upper {
                    c.solver_vel2[lane]
                } else {
                    c.solver_vel1[lane]
                };
                let vel_l = solver_bodies.get_vel(lower_id);
                let (vel1, vel2) = if body1_upper {
                    (vel_u, vel_l)
                } else {
                    (vel_l, vel_u)
                };

                let dir1 = Vector::new(
                    c.dir1.x.extract(lane),
                    c.dir1.y.extract(lane),
                    c.dir1.z.extract(lane),
                );
                let n_up = if body1_upper { dir1 } else { -dir1 };
                let im_u = if body1_upper {
                    Vector::new(
                        c.im1.x.extract(lane),
                        c.im1.y.extract(lane),
                        c.im1.z.extract(lane),
                    )
                } else {
                    Vector::new(
                        c.im2.x.extract(lane),
                        c.im2.y.extract(lane),
                        c.im2.z.extract(lane),
                    )
                };
                let im_n =
                    n_up.x * n_up.x * im_u.x + n_up.y * n_up.y * im_u.y + n_up.z * n_up.z * im_u.z;
                if im_n <= 1e-12 {
                    continue;
                }

                let num_contacts = c.num_contacts as usize;
                let mut sum_dvel: Real = 0.0;
                let mut sum_t_u = Vector::ZERO;
                let mut sum_ii_t_u = Vector::ZERO;
                let mut active_pts: usize = 0;

                for k in 0..num_contacts {
                    let np = &c.normal_part[k];
                    if np.r.extract(lane) <= 0.0 {
                        continue;
                    }
                    let t1 = Vector::new(
                        np.torque_dir1.x.extract(lane),
                        np.torque_dir1.y.extract(lane),
                        np.torque_dir1.z.extract(lane),
                    );
                    let t2 = Vector::new(
                        np.torque_dir2.x.extract(lane),
                        np.torque_dir2.y.extract(lane),
                        np.torque_dir2.z.extract(lane),
                    );
                    let rhs = np.rhs.extract(lane);
                    let pt_dvel = dir1.dot(vel1.linear - vel2.linear)
                        + t1.dot(vel1.angular)
                        + t2.dot(vel2.angular)
                        + rhs;
                    sum_dvel += pt_dvel;
                    if body1_upper {
                        sum_t_u += t1;
                        sum_ii_t_u += Vector::new(
                            np.ii_torque_dir1.x.extract(lane),
                            np.ii_torque_dir1.y.extract(lane),
                            np.ii_torque_dir1.z.extract(lane),
                        );
                    } else {
                        sum_t_u += t2;
                        sum_ii_t_u += Vector::new(
                            np.ii_torque_dir2.x.extract(lane),
                            np.ii_torque_dir2.y.extract(lane),
                            np.ii_torque_dir2.z.extract(lane),
                        );
                    }
                    active_pts += 1;
                }
                if active_pts == 0 {
                    continue;
                }

                let inv_pts = 1.0 / active_pts as Real;
                let dvel = sum_dvel * inv_pts;
                if dvel >= 0.0 {
                    continue;
                }

                let avg_t_u = sum_t_u * inv_pts;
                let avg_ii_t_u = sum_ii_t_u * inv_pts;
                let denom = im_n + avg_t_u.dot(avg_ii_t_u);
                if denom <= 1e-12 {
                    continue;
                }

                let dlambda = -dvel / denom;
                let mut dv_lin =
                    Vector::new(n_up.x * im_u.x, n_up.y * im_u.y, n_up.z * im_u.z) * dlambda;
                let dv_ang = avg_ii_t_u * dlambda;

                // Damp only tiny resting micro-creep; never glue sliding or toppling pieces.
                if micro_iter == 0 {
                    let mu = c.limit.extract(lane);
                    let max_f = mu * dlambda;
                    if max_f > 0.0 {
                        let rel_after = (vel_u.linear + dv_lin) - vel_l.linear;
                        let v_tan = rel_after - n_up * rel_after.dot(n_up);
                        let speed_t = v_tan.length();
                        if speed_t > 1e-9 && speed_t < MICRO_FRICTION_SPEED {
                            let tan = v_tan / speed_t;
                            let im_t = tan.x * tan.x * im_u.x
                                + tan.y * tan.y * im_u.y
                                + tan.z * tan.z * im_u.z;
                            if im_t > 1e-12 {
                                let j_t = (speed_t / im_t).min(max_f);
                                dv_lin -=
                                    Vector::new(tan.x * im_u.x, tan.y * im_u.y, tan.z * im_u.z)
                                        * j_t;
                            }
                        }
                    }
                }

                sum_dv_lin += dv_lin;
                sum_dv_ang += dv_ang;
                fired += 1;
            }

            if fired == 0 {
                break;
            }
            // Slight over-relaxation when multiple contacts share one body (still < 1 net gain).
            let scale = (1.35 / fired as Real).min(1.0);
            vel_u.linear += sum_dv_lin * scale;
            vel_u.angular += sum_dv_ang * scale;
            any_changed = true;
        }

        if any_changed {
            solver_bodies.set_vel(upper_id, vel_u);
        }
        start = end;
    }
}

#[cfg(not(feature = "dim3"))]
pub(super) unsafe fn solve_shock_propagation(_ctx: &SharedCtx, _entries: &[ShockEntry]) {}

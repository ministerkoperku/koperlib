// koperlib fork: the non-panicking twin of `PersistentIslands::assert_consistent`, plus the
// active-set side of the bookkeeping. khysics logs these once when the islands go inconsistent
// instead of aborting the game, and its tests assert the list stays empty.

use super::IslandManager;
use super::persistent::{INVALID_ISLAND, INVALID_LOC};
use crate::alloc_prelude::*;
use crate::dynamics::RigidBodySet;
use alloc::format;
use alloc::string::String;

impl IslandManager {
    /// Every broken island invariant, one line each. Empty means the bookkeeping is consistent.
    pub fn island_state_problems(&self, bodies: &RigidBodySet) -> Vec<String> {
        let mut out = Vec::new();

        // active set: the one awake island plus the sleeping chunks
        for (island_id, island) in self.islands.iter() {
            let awake = self.awake_island == Some(island_id);
            for (slot, handle) in island.bodies.iter().enumerate() {
                let Some(rb) = bodies.get(*handle) else {
                    out.push(format!("active island {island_id} lists removed body {handle:?}"));
                    continue;
                };
                if rb.ids.active_island_id as usize != island_id {
                    out.push(format!("body {handle:?} sits in active island {island_id} but claims {}",
                        rb.ids.active_island_id));
                }
                if rb.ids.active_set_id as usize != slot {
                    out.push(format!("body {handle:?} is at slot {slot} of active island {island_id} but claims {}",
                        rb.ids.active_set_id));
                }
                if !awake && !rb.activation.sleeping {
                    out.push(format!("awake body {handle:?} parked in sleeping chunk {island_id}"));
                }
            }
        }
        for id in self.free_islands.iter() {
            if self.islands.get(*id).is_some() {
                out.push(format!("active island slot {id} is on the free list but still occupied"));
            }
        }

        // persistent islands, same checks as assert_consistent
        let p = &self.persistent;
        let mut seen = 0usize;
        for (id, island) in p.islands.iter() {
            if island.bodies.is_empty() { out.push(format!("empty persistent island {id} kept alive")); }
            for (index, handle) in island.bodies.iter().enumerate() {
                let Some(rb) = bodies.get(*handle) else {
                    out.push(format!("persistent island {id} lists removed body {handle:?}"));
                    continue;
                };
                if rb.ids.island_id as usize != id || rb.ids.island_index as usize != index {
                    out.push(format!("body {handle:?} at {id}/{index} claims {}/{}",
                        rb.ids.island_id, rb.ids.island_index));
                }
                if rb.is_fixed() { out.push(format!("fixed body {handle:?} is a member of island {id}")); }
                if island.sleeping && !rb.activation.sleeping {
                    out.push(format!("awake body {handle:?} inside sleeping island {id}"));
                }
                seen += 1;
            }
            let member = |h| bodies.get(h).is_some_and(|rb| rb.ids.island_id as usize == id);
            for (index, link) in island.contact_links.iter().enumerate() {
                if p.contact_link_locs.get(link.edge_id as usize) != Some(&(id as u32, index as u32)) {
                    out.push(format!("contact link {index} of island {id} has a stale location entry"));
                }
                if !member(link.body1) && !member(link.body2) {
                    out.push(format!("contact link {index} of island {id} has no end inside it"));
                }
            }
            for (index, link) in island.joint_links.iter().enumerate() {
                if p.joint_link_locs.get(&link.key) != Some(&(id as u32, index as u32)) {
                    out.push(format!("joint link {index} of island {id} has a stale location entry"));
                }
                if !member(link.body1) && !member(link.body2) {
                    out.push(format!("joint link {index} of island {id} has no end inside it"));
                }
            }
        }
        let mut expected = 0usize;
        for (handle, rb) in bodies.iter() {
            if !rb.is_fixed() && rb.is_enabled() {
                expected += 1;
                if rb.ids.island_id == INVALID_ISLAND {
                    out.push(format!("body {handle:?} has no persistent island"));
                }
            } else if rb.ids.island_id != INVALID_ISLAND {
                out.push(format!("fixed or disabled body {handle:?} still claims island {}", rb.ids.island_id));
            }
        }
        if seen != expected {
            out.push(format!("persistent islands hold {seen} bodies, {expected} should be in one"));
        }
        for (edge_id, loc) in p.contact_link_locs.iter().enumerate() {
            if *loc == INVALID_LOC { continue; }
            let ok = p.islands.get(loc.0 as usize)
                .and_then(|i| i.contact_links.get(loc.1 as usize))
                .is_some_and(|l| l.edge_id as usize == edge_id);
            if !ok { out.push(format!("contact edge {edge_id} points at a link that is not there")); }
        }
        out
    }
}

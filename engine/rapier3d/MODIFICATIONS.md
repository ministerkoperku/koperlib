# Modifications

This directory is a modified copy of [Rapier](https://github.com/dimforge/rapier) 0.35.3 (`rapier3d`, 3D, `f32`), licensed under the Apache License 2.0 (see `LICENSE` in this directory). Copyright of the original code remains with the Rapier authors (Dimforge).

Changes made for KoperLib, each marked `koperlib fork:` in the source:

* `Cargo.toml` builds only the 3D `f32` variant. Serialization, debug rendering and the profiler are not compiled; their feature flags remain as empty stubs.
* Continuous collision detection (`src/dynamics/ccd/`):
  * a fast body is never clamped by a body of lower dominance, so a vehicle is not stopped by a ragdoll in front of it;
  * fast bodies with CCD enabled also sweep each other. Upstream skips these pairs, and every KoperLib contraption enables CCD;
  * those bodies are additionally tested over their whole motion in the step, because broad-phase leaves hold start poses and two fast bodies moving towards each other would otherwise miss each other;
  * a moving target is swept along its own motion in the step instead of being held at its end pose;
  * a pair of dynamic bodies is not swept when their motion against each other in the step is under half the thinner shape, the contact solver owns that pair. Without this, touching bodies falling together clamped each other every step.
* Contact solver (`src/dynamics/solver/contact_constraint/`): a contact point that is new in a step does not carry its impulse from one substep to the next. Re-applying the impulse that stopped an impact made a jointed build that landed at 60 blocks/s jump back up at 13 blocks/s. Resting contacts keep the upstream warm-start.
* `IslandManager::island_state_problems` (`src/dynamics/island_manager/validation.rs`) reports broken island invariants as text instead of panicking. KoperLib logs the result. The island patches of the 0.32 copy are not carried over: the upstream persistent-island rewrite covers them.

The exact per-file changes are recorded in this repository's git history for `engine/rapier3d/`.

*Claude AI used for documentation.*

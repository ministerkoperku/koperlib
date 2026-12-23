# Khysics diagnostics

The current diagnostics API records bounded observations from addons and runtime probes. The Mechanics Dream pulley probe is its first integration example. It exercises a real Create machine on a dynamic Rapier body and a matching static machine, collecting server ticks, client frames and input actions together.

## Run a captured pulley case

From the sibling `mechanics dream` checkout:

```sh
python3 tools/khysics-probe.py --seed 9703 --output /tmp/pulley-9703
```

Requirements: the project's Java/Gradle environment and cached Minecraft 26.3 assets/dependencies, the supplied Create Fly artifact at `koperlib/libs/create-fly-26.3-6.0.9-3.jar`, Python 3, Xvfb and FFmpeg. The runner builds local KoperLib first. It uses an empty output directory and never opens installed player worlds. A nonempty output directory is refused.

The client uses SDL/X11 on its own virtual display, a maximum 4 GiB Java heap, and a dynamic body with zero gravity and calm air. It requests Vulkan; `summary.json` and `manifest.json` record the backend actually selected, drivers, device and fallback status. A fallback run does not establish Vulkan coverage. These conditions isolate moving-frame compatibility; they do not test a ground vehicle, joint suspension or realistic load reaction. The seed chooses motor speed and turn direction. Every commanded phase is also recorded.

The scene lowers and raises the load while stationary, translating and rotating, lowers it onto the deck and picks it up again, then repeats contact/retraction against a real static-world obstacle. A static twin runs alongside it. It checks directional progress, actual parent translation/rotation, continuing child motion, ownership transitions and canonical load counts. The external-floor case resets rotation, stops commanded parent motion and aligns the pulley center to the block lattice before placing the obstacle. This makes its strict offset comparison with the static twin geometrically equivalent; fractional terrain poses remain a separate test requirement. A display recording provides independent visual evidence alongside the numeric measurements.

Use `--render off` to disable the Create Flywheel backend for comparison. Use `--no-video` only when explicitly collecting numeric evidence. `--timeout` bounds client startup and execution. Repeating the command in `manifest.json` uses a fresh output directory; compare artifact hashes when comparing results.

## Read the result

| Output | Purpose |
|---|---|
| `manifest.json` | Seed, exact client command, repeat command, artifact/native hashes and recording timestamps |
| `summary.json` | Scoped probe result, whole-run result, watchdog failures, per-phase observations, sample gaps, process RSS and video validation |
| `client.mp4` | Continuous display recording; selected phase frames are decoded to reject blank recordings |
| `client/omni/khysics-trace.jsonl` | Versioned trace header, ordered observations and final summary/first-failure window |
| `client/omni/client.txt` | Existing Omni assertions and watchdog output |
| `client.log`, `library-build.log`, `video.log` | Startup, build and capture failures |
| `resources.csv` | Sampled RSS of the Java process running in this fresh client directory |

The runner returns zero only when the scoped probe completed, required evidence is present, the process succeeded, the whole-run watchdog has no failures and captured native diagnostics contain no Khysics errors or recovered tick panics. `native_error_count` and `native_error_examples` preserve those native failures independently of Java watchdog events. A passing pulley probe can coexist with a whole-run failure; both results remain visible, and the command returns nonzero. Missing/truncated traces, evicted history, absent samples or invalid required video are incomplete evidence. Use a persistent capture directory when retaining evidence across restarts; temporary files may be removed by the operating system.

Client metrics include controller state, child presence and positions, interpolated offset and the offset returned by Create's rope renderer. That last value is an input to rendering, not proof of the final submitted GPU geometry. The video check verifies visible image content, not the machine's semantic correctness. Inspect the clip around the trace's action/failure times before claiming visual acceptance.

RSS includes JVM, native engines and in-process graphics-driver allocations. A 4 GiB heap limit is not a 4 GiB process-memory limit. Recording and software graphics can affect measurements; record the actual graphics device from `client.log` before comparing performance.

## Record observations from an addon

The public class is `com.koper.koper_lib.api.khysics.diagnostics.KhysTrace`. It has no Minecraft/client imports. Each instance owns one session and its bounded history; no global recorder must be reset between worlds.

```java
var trace = new KhysTrace("example:thruster-check", 42L, 4096,
    Map.of("addon", "example", "profile", "test-thruster"));

trace.record(KhysTrace.Source.SERVER_TICK, "powered", bodyId, "main-thruster",
    Map.of("target_force", 120.0, "actual_speed", measuredSpeed));

// When an invariant fails, preserve its preceding window before more samples arrive.
trace.fail("Thrust direction disagrees with the configured axis");
trace.write(Path.of("diagnostics", "thruster.jsonl"));
```

`bodyId` remains an exact long, including values above 2^53. Use zero for static-world subjects. A diagnostic identity is an observation label, not permission to mutate a body.

`record` is synchronized, copies its metrics and does no disk I/O. Metric values must be finite; malformed observations throw rather than silently disappearing. Sources are `ACTION`, `SERVER_TICK` and `CLIENT_FRAME`. Each event receives a sequence and elapsed monotonic time. Snapshots expose immutable provenance and observations.

When capacity is reached, the oldest observations are evicted and counted. The first call to `fail` retains one additional bounded window; later failures do not overwrite that first cause. `write` exports a consistent snapshot through a temporary file and propagates I/O errors. Call it outside a render/physics hot path. Native process aborts can prevent final export; full continuous crash recording is future work.

## Deliver live block-entity updates

The Minecraft adapter service `com.koper.koper_lib.api.khysics.blockentity.KhysBlockEntityUpdates` separates live network updates from initial snapshot and world-save loading. The server calls `capture(entity, registries)` on the server thread. It uses the entity's `getUpdateTag`, copies the result and adds type/position metadata for a client missing that instance. It does not merge a world save into the network data. Network writers may consume one-shot flags, so capture once per update and broadcast that captured value.

A missing client instance is constructed through `instantiate(tag, logicalCell, state)`, which checks the transmitted type against the cell state and does no save decoding. The grid installs its level and logical index before delivering live data in grid context. A registered receiver therefore does not need to accept a save-shaped tag before its first network update. Invalid/unknown types return no instance.

Client adapters register with `KenderClientState.blockEntityUpdates()` during client initialization:

```java
var subscription = KenderClientState.blockEntityUpdates()
    .register(MyBlockEntity.class, MyBlockEntity::readClientUpdate);
// Close the subscription when its owning adapter is unloaded.
subscription.close();
```

Register during initialization and retain the subscription for the adapter's lifetime; the immediate close above illustrates cleanup. The nearest registered superclass wins, duplicate ownership is rejected, and closing an old subscription cannot remove a replacement. Receivers run on the client thread outside registry locks. Unregistered types use Minecraft's component loader. Addons must provide client-visible state in `getUpdateTag`; private save-only fields are not implicitly networked. Initial snapshots and persistence continue to use full saved metadata.

Per-cell local data on the client lives in `KontraRenderData.localData`. `localVersion` goes up whenever that map changes, so a renderer that searches it (for example for the few cells that carry welds) can keep its result until the version moves instead of walking every cell each frame.

The optional Create adapter calls `SmartBlockEntity.readClient`, which preserves Create's interpolation and force-movement handling. Loading a running actuator as a world save bypasses those paths. This adapter does not establish correctness for every Create machine or client bootstrap ordering.

During fragmented geometry synchronization, an instance that already received live packets/events is retained without decoding those packets again. Saved placement tags still use save hydration. A buffered update without a retainable instance is replayed through the normal live path. This preserves the instance and avoids repeating one-shot live effects when an older snapshot omits a newly arrived entity.

The isolated Mechanics Dream scenario `block-entity-updates` checks both missing-instance bootstrap and this streamed recreation path, including a network-only test entity whose save decoder rejects network data. It registers that fixture only for the scenario. Run it through `runOmniClient` with `-PomniClientScenario=block-entity-updates` and a fresh `-PomniClientRunDir`; inspect both its assertions and the whole-client watchdog. It is a transport regression, separate from the filmed pulley scene.

## Current limits

This is a reproducible input recipe for a controlled fixture, not a general deterministic replay system for arbitrary worlds or thread races. Full save/config/resource provenance, command application revisions, minimized arbitrary owner fixtures and final GPU submission inspection remain later work. A static-floor collision failure was reproduced and repaired in this fixture; it does not establish complete Create compatibility, close all owner pulley cases, or reproduce KL-97's recurring ghost bearing.

`KhysGridCollisionView` is the Minecraft adapter for collision reads in a body's logical frame. It distinguishes canonical storage from the current physical neighborhood: own cells take priority; unowned cells query real terrain without using the neighbor cache. It validates dimension ownership. Use this explicit view for collision decisions rather than changing generic reserved-region reads into terrain reads. The existing nearest-contact block-state representation still has limitations for complex rotated shapes; this first adapter is not a replacement for all world collision queries.

## Exercise shared Create contracts

The Mechanics Dream client fixtures also cover independent render and interaction
boundaries against the supplied Create Fly 26.3 artifact. Run from that checkout:

```sh
./gradlew runOmniClient -x downloadAssets --offline --no-daemon \
  -Pwith_create=true -PomniClientScenario=create-glue-contracts \
  -PomniClientRunDir=/tmp/create-glue-new-run -PomniGraphicsBackend=vulkan
```

Choose a fresh directory for every run. A normal client needs a working display;
this command does not allocate Xvfb or record video. Inspect the actual graphics
device/backend in `logs/latest.log`. On a machine with the native Vulkan path, adding
`-Domni.requireVulkan=true` through `JAVA_TOOL_OPTIONS` makes the model/settings
fixtures reject fallback. The graphics selection alone is not that assertion.

| Scenario | Contract and evidence under `omni/` |
|---|---|
| `create-pulley-probe-render-contracts` | Fresh extracted state across pulley/bearing/press; stopped rope/magnet retirement; `create-render-contracts.json` |
| `create-model-scene` | Actual MD propeller submissions on world/grid bearing and pulley children, parent translation/rotation, controller removal, owner disposal and fresh child identities after rebuilding at the same positions/RPM; `create-model-scene.json` |
| `create-model-scene-mining` | Same four initial children and disposal through the server grid-mining entry point; no rebuild or survival-input claim; `create-model-scene.json` |
| `create-interaction-contracts` | Two body cells sharing a projected cell, invalid BE refusal, logical/world outline ownership and reused outline slots; `create-interaction-contracts.json` |
| `create-value-contracts` | Configured held-use opens Create's screen on static/parked/moving twins; replacing an initialized BE cancels the old warmup; `create-value-contracts.json` |
| `create-glue-contracts` | Real selection packets, body motion between endpoints, owner changes, server rejection, non-mutating budget previews and survival consumption; `create-glue-contracts.json` |
| `create-glue-life` | Glue applied with real clicks in the world and on a body after 30 s, after the player leaves and returns, after a world restart, then a bearing assembly that must move the glued block; glued world blocks lifted into a body, set down and lifted again; removal by a punch with glue in hand; `create-glue-life.json` |
| `create-tank-corner` | A 2x2x2 fluid tank multiblock placed cell by cell on a parked body; every client cell matches the server two ticks after each placement, with no update for an unknown cell and no resync |
| `roadkill` | The owner's light car from a saved world, driven with W and turned with A into four spiders: no speed gained within 4 ticks beyond 10 blocks/s, no rise beyond 1.5 blocks, still driving at the end, nobody below the floor. `roadkill-control` drives the same turn without spiders |

Server gametests in the same checkout cover fluids and boilers with a world twin as
control (`-Pwith_create=true -PomniPhase=gametest`, filter `mechanics_dream:create_fluid*`
or `mechanics_dream:create_boiler*`). A pump on a body drains a world lake through an open
pipe end as much as the world twin does (`create-pump-world-intake.json`). A steam engine
on a four-high boiler tower on a body turns its shaft at the same speed and direction as
the world twin (`create-steam-engine.json`). A single tank is not a boiler: its size level
is 0 and it powers no engine on a body or in the world. A second boiler test follows the
owner's order: the tank fills first, then the engine goes on, off and on again, then the
tank under the pipe is broken and put back (`create-steam-engine-late.json`, with every
tower cell's controller at assembly, before and after the swap).

`client.txt` preserves scoped assertions and the whole-client watchdog. Gradle's exit
code alone is insufficient: the watchdog can record a failure even when Gradle exits
successfully. A partial assertion before hung teardown also remains incomplete.
These are controlled scenes, not acceptance for every machine, speed, rotation,
resource pack or arbitrary original player construction.

The server fixture `CreateFluidGameTests` compares actual pump transfer between
ordinary-world and body-owned tank endpoints. Run `runOmni` with `-Pwith_create=true`,
`-PomniPhase=gametest`, `-PgametestFilter=mechanics_dream:create_fluid*` and a fresh
`-PomniRunDir`. Its JSON files record transferred amounts, canonical source state,
pressure, endpoint discovery and whether a real chunk exists at the storage
coordinate. Tank-to-tank transfer does not validate environmental intake or boiler
output. The optional Create adapter preserves Create's normal fluid network and
storage logic; canonical server pipe ownership supplies endpoint readiness without
loading real chunks at body coordinates.

Client projected reads resolve one canonical body/local cell for both state and BE.
An owned cell without a compatible live BE returns null; it cannot borrow a nearby
world BE. Create's interaction adapter supplies the matching logical hit and query
scope, while its outlines carry a body/level frame. Held settings also bind state,
BE and behaviour identity, so a changed revision retires the old interaction before
the replacement behaviour is invoked. Collision-environment reads remain a separate
explicit view.

Mixin diagnostics inspect final transformed classes after late MixinExtras weaving.
A referenced handler passes this bounded check; it does not prove semantic correctness
or reachability from every gameplay entry. Missing references still produce an error,
and pending final checks are reported separately.

## Record a bug while playing

Run `/koperlib rec repro` in singleplayer, reproduce the issue, then run the same command again. The game prints the path under `koperlib/rec/`. The `-repro.log` file records clicks, client and server movement, seats and ragdolls, nearby body poses, water and camera state, and updates to body blocks. For visual issues, the folder with the same name stores the last 15 screenshots, taken about two seconds apart during gameplay. The `frame` lines in the log show the capture order and identify reused file names.

`/koperlib rec start [name]` records a log without automatic screenshots. `/koperlib rec note <text>` adds an optional note, and `/koperlib rec stop` ends either kind of recording. Each event is flushed immediately, so a crash preserves the log written before it.

While a recording runs, every client frame slower than 80 ms is written as a `hitch` line with its length, garbage collection in that time, the server's average tick and the number of bodies.

## Find what held the game

A server tick that does not start within 400 ms writes `[ServerStall]` to the log with the server thread's stack. A client frame that does not finish within 250 ms writes `[ClientStall]` with the render thread's stack (`KhysRecHitches`), and adds it to a running recording as `hitch-stack`. Neither needs a recording. A client without a world or with a screen open is not watched.

Addons can emit diagnostic events with `KoperRec.log("name", () -> "text")`. The text supplier runs only during recording. The server can record its own view on a dedicated server. The client and server share the record in singleplayer.

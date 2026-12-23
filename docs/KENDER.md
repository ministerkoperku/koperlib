# Kender

Kender provides native geometry and rendering support for physical grids, model content and KFX. It can use Minecraft's Vulkan device; supported callers fall back to Minecraft render submissions when the native draw path is unavailable.

## Render paths

The model renderer reads `rendering` from `config/koperlib/kender.json`:

* `koperlib`: request the Kender path where the backend and draw support it.
* `vanilla`: use Minecraft render submissions.

`koper` and `vulkan` are accepted aliases for the Kender mode. Other values, including the retired `glway`, resolve to vanilla.

Kender probes Vulkan through SDL. Direct Vulkan drawing requires a usable native library, the host Vulkan backend and valid device handles. A fallback does not guarantee identical shader effects: each shader integration also needs the relevant draw passes and material data.

## Configuration

Settings are split by owner rather than stored in one render configuration. `kender.json` copies its keys from an old `kgecko.json` on first start:

| File under `config/koperlib/` | Key | Default | Purpose |
|---|---|---|---|
| `kender.json` | `rendering` | `"koperlib"` | Model render mode |
| `kender.json` | `kenderBlockCullDistance` | `128` | Model block culling distance |
| `kender.json` | `kenderEntityRender` | `true` | Entity batching |
| `kender.json` | `kenderShaderCompat` | `false` | With a shader pack, hand blocks back to Minecraft's own path |
| `kender.json` | `kenderShadowCast` | `true` | Kender geometry casts into shader pack shadows |
| `kender.json` | `createRender` | `"auto"` | What draws Create's moving parts, see below |
| `khysics.json` | `kenderBlockCullDistance` | `128` | Physical grid block culling distance |
| `khysics.json` | `kenderMaxBlocksPerKontraktion` | `-1` | Per-grid render cap |
| `khysics.json` | `kontraCameraMode` | `"vanilla"` | Riding camera mode |
| `khysics.json` | `kontraFancyLight` | `true` | Local grid lighting |
| `khysics.json` | `kontraLightSpillRange` | `7` | Unused, kept in old files |
| `khysics.json` | `kontraRenderDistance`, `kontraLodStart` | `1024`, `192` | Giant body draw distance and level of detail, see [giant bodies](KHYSICS.md#giant-bodies) |
| `effects.json` | `kenderVulkanParticles` | `true` | Native effect rendering where available |

Nonpositive physical block culling distance disables its distance limit. A cap of `-1` disables the block-count limit. Large uncapped scenes still require enough client memory and rendering capacity.

These rows are on the Kender settings screen: the "Kender..." button on the Options screen or `/kenderconfig`. Use `/koperlib config reload` after editing the file by hand. See [the shared configuration reference](KOPERLIB.md#config).

## Models and physical blocks

Kodel supplies models, bone transforms and geometry for the render paths, including model blocks on moving grids (through `KenderGeoBridge`). Its Java sampler keeps model playback available without the Kodel native library.

Physical grids submit blocks and block entities using their local state and the live body pose. Blocks with per-position geometry can register `KenderLocalBlockRenderer`; the corresponding moving-block model reads data through `KenderMovingBlockContext` on its fallback path. This keeps different local shapes from sharing an inappropriate state-only mesh.

A local renderer returning `false` requests the complete moving-block fallback. It must
queue no partial geometry. For grids of scaled vanilla pieces, call
`KenderRenderAPI.vanillaScaledReady` for every piece before calling
`submitVanillaScaled`; the readiness call prepares meshes without queuing instances.
`submitVanillaTransformed` draws one block model through any affine map of the unit cube
(three unit vector images and the origin), for a stretched and turned piece.

The instanced paths above always show the whole texture on every face, scaled with the piece.
A piece that shows only part of its material's faces uses a source box: `{x, y, z, w, h, d}` in
unit cube coordinates, the part of a full block whose faces the piece wears. `{0, 0, 0, 1, 1, 1}`
is the whole texture; the piece's own position in its cell gives a cut that lines up with its
neighbours. `KenderUvBox.remap` rewrites the uv of one full block quad for a source box; the uv is
fitted from the quad, so rotated textures (a log on its side) keep their orientation, and the
result never leaves the quad's own uv bounds. `BakedPiece` carries an optional `source`
(`withSource`, `transformed(state, transform, source)`), which hull baking applies.
`KoperBlockPreview.submit` takes one too, for a ghost drawn as one tile of something bigger.
The instanced `submitVanillaScaled` and `submitVanillaTransformed` cannot move a texture: a local
renderer with such pieces returns `false` and draws them on the moving-block fallback, where its
model applies `KenderUvBox.remap` to the quads it emits.

`KoperBlockPreview.submitOutline` outlines one block and costs one submit per call. An outline of a
whole build drawn every frame should not call it per block: `KoperBlockPreview.outlineEdges`
appends the same edges for one block to a `FloatArrayList` as segments of six floats, shifted by an
offset, and `KoperBlockPreview.submitLines` draws a collected array in one submit. The caller keeps
the array while the build's blocks stay the same and collects it again only after they change.

Block-entity renderer states belong to one extraction. `KenderBlockEntityFrames.extract`
creates a fresh state before calling the renderer; retain cached model geometry in the
renderer rather than retaining extracted states. Its removable observer receives a
transient entity/state pair on the render thread. Copy diagnostic values inside the
callback instead of keeping those mutable objects.

Assemblies owned by other mods can submit extension models through CORE's client-only
`KenderModelScene`. See [foreign model scenes](KODEL.md#foreign-model-scenes) for the
coordinate, ownership and lifecycle contracts.

Textures for Vulkan meshes are loaded between frames, never inside a render pass, where Vulkan refuses texture uploads. The first frame that needs a texture which is not loaded yet queues it and draws that mesh untextured; the next client tick loads it. A texture that fails to load is logged once as an error naming it and is not asked for again until resources reload. Vanilla builds a full crash report on every failed load, and asking for one per mesh per frame dropped the game to a few frames per second wherever such a model (a mineshaft minecart, for instance) was in view.

## Fluids

`KontraWodaKender` submits nonempty fluid states through Minecraft's `FluidRenderer`, using a grid-local render getter and the body's pose. This includes waterlogged blocks.

That render implementation is separate from bucket placement, liquid collision slots, assembly, spread and pumping. Fluid placement and enclosed-fluid assembly remain open work in Task 22. Full fluid simulation and shader-water parity are not established by the presence of the renderer.

## Lighting

Grid lighting combines sampled host light with local light propagation when `kontraFancyLight` is enabled. Ordinary block lighting, shader shadows and held-item illumination are separate features.

## Shader compatibility

Core contains `SulkanHandshake`; model/render modules contain the associated pass hooks. Shader support remains incomplete. Missing or inaccurate shadows, held-torch illumination and differences between OpenGL/Iris and Vulkan/Sulkan are tracked in Task 22.

A shader pack can shade static terrain correctly while physical blocks or model batches lack one of its passes. Test the same scene with static blocks, moving blocks, block entities and model entities before treating a pack as compatible. Translucent and skinned shadow coverage also needs separate verification.

## Third-party compatibility

### Create

With Create Fly (Create for Minecraft 26.3) installed, Kender registers itself as a Flywheel backend, so Create's shafts, cogs, belts and other moving parts are drawn on Kender's Vulkan path. This needs only KoperLib Core, which contains Kender; Khysics is not required. `createRender` in `kender.json` picks the backend, also from the Kender settings screen or `/cr`:

| Value | What draws Create parts |
|---|---|
| `auto` | Kender when Minecraft runs on Vulkan and Kender shares its device, otherwise Create's own choice |
| `kender` | Kender whenever its device is shared |
| `flywheel` | Create's own Flywheel backends |
| `off` | The vanilla block entity path |

Khysics adds Create on moving bodies on top of this: machines, contraptions and trains on grids.

The conditional Create/Flywheel adapter is experimental on 26.3. Fresh renderer states and the shared model-scene port have focused client checks against the supplied Create Fly build; full integration remains deferred as a release guarantee. See [the current fixture scopes](KHYSICS-DIAGNOSTICS.md#exercise-shared-create-contracts).

## Diagnostics

Developer profilers and detailed debug commands are provided by Koperstuff. `/kender prof`, when installed, records grid render work and reports it on the next invocation. Native load errors appear in the game log.

For an addon, see [Kodel](KODEL.md), [KFX](KFX_PARTICLE_ENGINE.md) and [Java addons](JAVA_ADDONS.md).

*Claude AI used for documentation.*

## Robot material policy

Kodel block bindings can opt into `"surface": "metal_blue_glass"` with an authored
`"roughness"` for their metal body. On the GreenMarine Vulkan path, Kender resolves
blue/cyan source texels to smooth glass (class 5, roughness 0.06) and other texels to
metal (class 2, body roughness clamped to 0.12–0.35). Other surface declarations
retain their existing behavior. Classification uses untinted albedo and is shared
by material capture and the RT overlay, so their reflection classes agree.

The policy remains available for existing packs. Mechanics Dream now declares
`"surface": "metal"` and provides painted material addons instead, so white
screen details and blue glass can have separate properties.

## Painted material addons

With GreenMarine API 1, mods and resource packs can supply
`assets/<namespace>/greenmarine/materials/**/*.json` and palette PNG masks.
Generic definitions work across compatible shaderpacks; a `shaderpacks` list
restricts a definition to selected pack IDs. Shaderpacks may also declare private
`materialAddons` resources. See GreenMarine's `docs/MATERIAL-ADDONS.md` for the
JSON schema and CPU API.

Kender resolves maps through an optional adapter. It uploads them before material
capture and shares their roughness, reflection strength, emission and surface
class between capture and the RT overlay. Closed/reused albedo views invalidate
cached maps; owned GPU resources retire behind render fences. The GPU map budget
is 32 MiB. Missing addons or older GreenMarine versions retain the existing
surface fallback. Newly encountered textures can use that fallback for one frame
until the next preparation pass uploads their map.

Mechanics Dream's six robot masks use metal roughness 0.23 and reflection 0.6.
Blue glass panels use roughness 0.06. Craftbot and bot fabricator screen rectangles,
including their white centres, use glass class 5, roughness 0.12, reflection 0.85
and emission 0.45.
Emission is a visual appearance term; it does not illuminate nearby blocks.
Glass remains an opaque reflective coating on the existing robot geometry.

On the GreenMarine Vulkan overlay, emissive glass (class5 with positive emission)
uses a display finish. Saturated screen substrates receive 12% of their previous
linear base response, while bright neutral artwork retains its brightness. The
transition uses the minimum source RGB channel between0.55 and0.88, before tint.
The coating uses F0=0.16 so reflections remain readable over the displayed image.
Roughness and authored reflection still control blur and reflected strength.
Non-emissive glass retains F0=0.04 and its original base response. This display
finish is generic and contains no Mechanics Dream texture or block IDs.

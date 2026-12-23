# Moving microblock ray geometry

With GreenMarine installed, Khysics submits each moving body as a mesh in the
same local coordinate frame and pose used by Kender. GreenMarine's optional
`BlockRayModels` extension lets that mesh use data-driven pieces instead of a
container block's fallback model.

Each piece retains its own baked material, quarter/half scale, offset, visible
faces, colour tint, emission and sunlight transmission. Body neighbour masks
affect a piece face only when it lies on the parent block boundary; an inset
piece keeps its exposed faces. Ray vertices stay relative to the body's origin,
so a large logical grid position does not round away small pieces.

Moving geometry reads the server-provided local block key and its synchronized
local attachment data. It does not derive the attachment key by rounding visual
offsets. Attachment edits, block changes, mask changes and local-coordinate
rebases invalidate the cached ray mesh under the bridge's existing rebuild
budget.

The extension is optional and loaded reflectively. Older GreenMarine versions
continue to use ordinary baked models. A provider's `null` result requests that
ordinary path; an empty result deliberately emits no container geometry.

This changes ray geometry, not Minecraft's block-light propagation, physics,
collision, or the body's saved data. Compilation and isolated geometry tests do
not establish complete shader or lighting acceptance in a moving world scene.

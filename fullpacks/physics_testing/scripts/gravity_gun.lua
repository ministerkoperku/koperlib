-- a gravity gun out of the grab key's hold (koper.grab). the hold itself, the pull and the throw
-- are Khysics'; this decides what a click and the wheel mean, and draws the beam

-- the beam from the hand to the point that is held; it rides the body (a KFX "body" anchor)
local BEAM = koper.kfx.graph("physics_testing:gravity_beam")
  :node("beam", "koper_lib:render/beam", {
    style = "helix", thickness = 0.07, color = "#ffa040", core_color = "#fff2d0",
    glow = 1.4, speed = 2.5, taper = 0.4, caps = "end" })
  :output("beam")
  :budget(32, 72000)

local beams = {}      -- uuid -> {handle, player}
local last_click = {} -- uuid -> game time: one click can arrive as two uses (on a body's block and in the air)

local function stop_beam(uuid)
  local b = beams[uuid]
  if b then b.handle:stop(); beams[uuid] = nil end
end

local function start_beam(player)
  local grip = koper.grab.grip(player)
  if not grip then return end
  stop_beam(player:get_uuid())
  beams[player:get_uuid()] = { player = player, handle = BEAM:play({
    start = { type = "entity", entity = player:get_entity_id(), socket = "main_hand" },
    finish = { type = "body", body = grip.body, ["local"] = { grip.x, grip.y, grip.z } },
  }) }
end

local function tell(player, text)
  koper.commands.run("title " .. player:get_name() .. " actionbar " .. string.format("%q", text))
end

-- the hold can end without a click: lost grip, the body gone, another item in hand
koper.every(2, function()
  for uuid, b in pairs(beams) do
    if not koper.grab.held(b.player) then stop_beam(uuid) end
  end
end)

function on_use(player, pos)
  local uuid, now = player:get_uuid(), koper.world.get_time()
  if last_click[uuid] == now then return end
  last_click[uuid] = now

  if koper.grab.held(player) then
    if player:is_sneaking() then koper.grab.let_go(player) else koper.grab.throw(player) end
    stop_beam(uuid)
    return
  end
  local why = koper.grab.start(player)
  if why then tell(player, why) else start_beam(player) end
end

koper.events.on("item:scroll", function(e)
  if e.item ~= "physics_testing:gravity_gun" or not koper.grab.held(e.player) then return end
  if e.ctrl then
    local reach = koper.grab.reach(e.player, koper.grab.reach(e.player) + e.delta * 0.5)
    tell(e.player, string.format("Distance %.1f", reach))
  elseif e.alt then
    local strength = koper.grab.strength(e.player, koper.grab.strength(e.player) * (e.delta > 0 and 1.25 or 0.8))
    tell(e.player, string.format("Strength x%.2f", strength))
  end
end)

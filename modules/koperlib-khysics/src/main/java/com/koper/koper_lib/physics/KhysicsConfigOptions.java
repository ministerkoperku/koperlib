package com.koper.koper_lib.physics;

import com.koper.koper_lib.api.config.KoperConfigOptions;

import java.util.List;
import java.util.Set;

// the settings screen's rows. a field added to KhysicsConfig without a row here fails KhysicsConfigOptionsTest
public final class KhysicsConfigOptions {
    // still in old files, nothing reads it
    static final Set<String> UNUSED = Set.of("kontraLightSpillRange");

    private KhysicsConfigOptions() {}

    public static KoperConfigOptions<KhysicsConfig> table() {
        var o = new KoperConfigOptions<>(KhysicsConfig.class, KhysicsConfig::get, KhysicsConfig::new, KhysicsConfig::save);

        o.group("Physics");
        o.toggle("enablePhysics", "Physics", "Off: nothing new can be turned into a physics body. Bodies that exist stay.").host();
        o.toggle("worldBorder", "World border stops bodies", "Moving builds stop at the world border like players do.").host();
        o.toggle("playerGrab", "Players grab bodies", "Hold the grab key on a body to carry or drag it. Left click throws it, right click pockets one that fits in 2x2x2.").host();
        o.number("grabLiftMass", "Heaviest body a player lifts", 0, 1000, "Heavier bodies are dragged along instead of lifted. A stone block weighs about 0.56.").host();
        o.number("grabMaxMass", "Heaviest body a player can grab", 0, 100_000, "Bodies heavier than this cannot be grabbed at all.").host();
        o.number("grabMaxStrength", "Strongest a script may make a grab", 1, 100, "How far a pack's item (a gravity gun) may turn up a hold's lift and pull, as a multiple of the grab key's.").host();
        o.choice("physicsBackend", "Physics engine", List.of("rapier", "elpe"),
            "rapier does everything. elpe is a lighter engine for big servers: no aerodynamics, wind, water or ragdolls.").host()
            .when(KoperConfigOptions.RESTART);
        o.number("maxKontraktionBlocks", "Biggest body, blocks", -1, 10_000_000, "A build with more blocks than this cannot become a body. -1 or 0 = no limit.").host();
        o.number("kontraSimulationDistance", "Simulation distance", 0, 100_000,
            "A body further than this from every player stands still until somebody comes back. 0 = no limit.").host();

        o.group("Air and wind");
        o.choice("defaultAeroMode", "Aerodynamics", List.of("low", "correct", "extreme"),
            "How air acts on bodies that have no mode of their own. A dimension file with its own mode wins.").host();
        o.number("propellerReaction", "Propeller reaction", 0, 1,
            "Share of a propeller's drag torque that turns its airframe. 0.25 is about what a real aircraft feels, 1 rolls small planes hard.").host();
        o.toggle("wind", "Wind", "Weather wind from the dimension files pushes bodies. Off = still air everywhere.").host();

        o.group("Hits");
        o.toggle("kontraImpacts", "Moving bodies hurt", "A moving body damages and throws the living things it runs into.").host();
        o.number("kontraImpactMinSpeed", "Slowest hit, blocks/s", 0, 1000, "Below this closing speed a body only pushes.").host();
        o.number("kontraImpactDamagePerSpeed", "Damage per speed", 0, 100,
            "Damage grows by a quarter of this for each block per second over the slowest hit.").host();
        o.number("kontraImpactLaunch", "Throw strength", 0, 20, "How much of the body's speed the thing it hit is thrown with.").host();
        o.number("kontraRagdollMinSpeed", "Ragdoll from, blocks/s", 0, 1000,
            "A hit this fast knocks a player or mob down as a ragdoll. Blast Protection raises it, up to 64 at 16 levels.").host();
        o.toggle("bodyImpactSounds", "Body impact sounds and splashes",
            "Physical collisions play vanilla block sounds, impact dust and water/lava splashes.").host();
        o.toggle("bodyImpactReactions", "Vanilla block impact reactions",
            "Note blocks, bells, amethyst, anvils, slime, honey and sculk sensors react when a body hits.").host();
        o.toggle("bodyImpactExplosives", "Explosives detonate on impact",
            "TNT, ragdolled creepers and registered mod explosives detonate when slammed hard enough against hard surfaces.").host();
        o.number("bodyImpactMaxSoundsPerTick", "Impact sounds per tick", 0, 64,
            "Caps how many body collision sounds play in one tick so big collapses do not flood audio.").host();

        o.group("Water on bodies");
        o.number("kontraFluidCellLimit", "Liquid cells per body", 0, 1_000_000,
            "How far water or lava flows over one body. 0 = only the cells it was poured into.").host();

        o.group("Trains and portals");
        o.toggle("trainDerailing", "Physical trains derail", "Off: a physical train never comes off its rails from a push or a fast curve. Create's own derailing stays.").host();
        o.number("trainDerailSensitivity", "How easily they derail", 0.05, 20, "1 = normal, 2 = twice as easily, 0.5 = half as easily.").host();
        o.number("trainDerailForce", "Wreck speed kept", 0, 10, "Share of the train's speed its wrecks keep. 0 = they stop where they came off, 1 = they fly on at full speed.").host();
        o.toggle("trainAutoRerail", "Wrecks settle onto track", "A wreck that comes to rest on track, in line with it, goes back on the rails without a wrench.").host();
        o.toggle("netherPortals", "Bodies use nether portals", "A moving body that touches a nether portal goes through it with everyone aboard.").host();

        o.group("Big bodies");
        o.number("kontraHullMinBlocks", "Giant from, blocks", 0, 10_000_000,
            "A body this big collides and draws as merged chunks, which is much cheaper. 0 = never.").host().when("Drawing changes at once, collision in worlds opened after the change.");
        o.number("kenderCpuBakeMinBlocks", "Baked drawing from, blocks", 0, 10_000_000,
            "Without native Vulkan drawing, bodies this big draw from baked chunks, with no ambient occlusion. 0 = off.");
        o.number("kontraLodStart", "Full detail up to", 8, 100_000,
            "Giants are drawn with full blocks up to this distance, then with cells of 2, 4 and 8 blocks at each doubling. Lower is faster.");
        o.number("kontraRenderDistance", "Giant draw distance", 0, 100_000, "Chunks of a giant further than this are not drawn. 0 = no limit.");

        o.group("Drawing");
        o.number("kenderBlockCullDistance", "Small body draw distance", 0, 100_000, "Blocks of a body that is not a giant are drawn up to here. 0 = no limit.");
        o.number("kenderMaxBlocksPerKontraktion", "Blocks drawn per small body", -1, 10_000_000, "The rest of the body is not drawn. -1 or 0 = no limit.");
        o.toggle("kontraFancyLight", "Lamps on bodies light up", "Light blocks on a body light the body and whatever is next to it.");
        o.toggle("kontraAmbientOcclusion", "Shaded corners on bodies", "Softens the light where opaque faces of a body meet.");
        o.toggle("kontraSleepingTerrainLight", "Sleeping bodies light terrain",
            "Exposed lamps light nearby terrain while their body sleeps. Requires Lamps on bodies light up.");
        o.choice("kontraCameraMode", "Camera on bodies", List.of("vanilla", "locked", "kontra_rot"),
            "vanilla: the view does not turn with the body. locked: it turns with it. kontra_rot: it turns and tilts with it. The camera key changes this too.");

        o.group("Network");
        o.number("kenderGeometryStreamThreshold", "Stream bodies from, blocks", 0, 10_000_000,
            "Bodies this big are sent to players piece by piece. 0 = everything in one packet.").host();
        o.number("kenderGeometryChunkBytes", "Bytes per piece", 1, 65_536, "Size of one piece of a streamed body.").host();
        o.number("kenderGeometryBytesPerTick", "Bytes per tick and player", 129, 100_000_000, "The most that is sent to one player each tick for streamed bodies.").host();
        o.number("kenderGeometryWindowBytes", "Bytes in flight per player", 129, 100_000_000, "The most that may wait for one player's answer. Keeps a slow connection from filling up.").host();
        return o;
    }
}

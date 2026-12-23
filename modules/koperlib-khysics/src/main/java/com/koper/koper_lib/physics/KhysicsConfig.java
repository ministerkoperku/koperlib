package com.koper.koper_lib.physics;

import com.koper.koper_lib.api.core.KoperConfigFile;

/** Settings owned by Khysics, local grids, and its conditional Create adapter. */
public final class KhysicsConfig {
    // made on first use: a unit test has the defaults and no config folder
    private static KoperConfigFile<KhysicsConfig> file;
    private static KhysicsConfig instance;

    public boolean enablePhysics = true;
    // ---- giants. every value below is also on the in-game settings screen
    // a body this big trades per-block colliders and per-block rendering for merged chunks. 0 keeps
    // every body on the old per-block paths
    public int kontraHullMinBlocks = 512;
    // without native Vulkan, bodies this big draw from baked chunks like giants (no AO, light per chunk). 0 = off
    public int kenderCpuBakeMinBlocks = 16;
    // past this many blocks a giant's chunks are not drawn at all. 0 = no limit
    public float kontraRenderDistance = 1024f;
    // where level of detail starts: full blocks up to here, then cells of 2, 4 and 8 blocks at each
    // doubling of it. lower is faster, the first thing to turn down on a weak machine
    public float kontraLodStart = 192f;
    // how far from every player a body keeps simulating. past it the body stands still until someone
    // comes back. 0 = no limit
    public float kontraSimulationDistance = 0f;
    public int maxKontraktionBlocks = -1;
    public String kontraCameraMode = "vanilla";
    public float kenderBlockCullDistance = 128f;
    public int kenderMaxBlocksPerKontraktion = -1;
    // geometry only: an aggregate per-player ACK window keeps slow connections bounded
    public int kenderGeometryStreamThreshold = 8_192;
    public int kenderGeometryChunkBytes = 8_192;
    public int kenderGeometryBytesPerTick = 65_536;
    public int kenderGeometryWindowBytes = 65_536;
    public boolean kontraFancyLight = true;
    public boolean kontraAmbientOcclusion = true;
    public boolean kontraSleepingTerrainLight = true;
    public int kontraLightSpillRange = 7;
    // most liquid cells one kontra holds. flowing water spreads over the hull like in the world and
    // stops here, so one bucket cannot turn a big ship into a water bomb. 0 = sources only, no flow
    public int kontraFluidCellLimit = 256;
    // which physics engine khysics runs on: rapier (everything) or elpe (cheap, for big servers)
    public String physicsBackend = "rapier";
    // aero mode for every kontra that has not been given its own (low / correct / extreme)
    public String defaultAeroMode = "correct";
    // share of a propeller's drag torque that turns its airframe (0..1). game props spin several times
    // slower than real ones for the same power, so the full reaction rolled planes far harder than any
    // real aircraft; 0.25 is about the real ratio of engine torque to aileron authority. 1 = all of it
    public float propellerReaction = 0.25f;
    // weather wind from the dimension files (khysics/dimensions/*.json). false = still air everywhere
    public boolean wind = true;
    // a moving kontra hits the living things it shoves. closing speed of the touching point in
    // blocks per second: below kontraImpactMinSpeed nothing happens, above it damage grows by
    // a quarter of kontraImpactDamagePerSpeed per block per second. Blast Protection raises the
    // survivor's kontraRagdollMinSpeed threshold. kontraImpactLaunch is the thrown velocity share
    public boolean kontraImpacts = true;
    public float kontraImpactMinSpeed = 6f;
    public float kontraImpactDamagePerSpeed = 0.6f;
    public float kontraImpactLaunch = 1.1f;
    public float kontraRagdollMinSpeed = 8f;

    // vanilla collision feedback: impact sounds from block SoundTypes, water/lava splashes,
    // impact block reactions (note blocks, bells, amethyst, anvils, sculk), and explosive impacts
    public boolean bodyImpactSounds = true;
    public boolean bodyImpactReactions = true;
    public boolean bodyImpactExplosives = true;
    public int bodyImpactMaxSoundsPerTick = 10;

    // physical Create trains. trainDerailing false: a train never comes off its rails from a push or a fast
    // curve (Create's own derailing stays). trainDerailSensitivity: how easily it comes off, 1 = default,
    // 2 = twice as easily, 0.5 = half. trainDerailForce: how much of the train's speed the wrecks keep when
    // they come off, 0 = they stop where they are, 1 = they fly on at full speed
    public boolean trainDerailing = true;
    public float trainDerailSensitivity = 1f;
    public float trainDerailForce = 1f;
    // a wreck resting on track in line with it goes back on the rails by itself, no wrench needed
    public boolean trainAutoRerail = true;

    // moving builds go through nether portals, with everyone aboard
    public boolean netherPortals = true;

    // the world border stops moving builds like it stops players
    public boolean worldBorder = true;

    // players can grab a body with the grab key (default H), carry or drag it, throw it, and pocket small ones
    public boolean playerGrab = true;
    // the heaviest body a player lifts off the ground; heavier ones up to grabMaxMass only drag behind
    public double grabLiftMass = 4.0;
    // nothing heavier than this can be grabbed at all
    public double grabMaxMass = 40.0;
    // how far a script may turn up a hold's strength (koper.grab.strength): x times the lift and pull
    public double grabMaxStrength = 4.0;

    public static KhysicsConfig get() {
        if (instance == null) load();
        return instance;
    }

    private static KoperConfigFile<KhysicsConfig> file() {
        if (file == null) file = new KoperConfigFile<>("khysics", KhysicsConfig.class, KhysicsConfig::new);
        return file;
    }

    public static void load() { instance = file().load(); }
    public static void save() { file().save(get()); }
}

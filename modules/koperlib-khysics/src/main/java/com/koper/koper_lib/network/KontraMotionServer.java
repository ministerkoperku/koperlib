package com.koper.koper_lib.network;

import com.koper.koper_lib.physics.*;
import com.koper.koper_lib.panama.KoperPhysBridge;
import com.koper.koper_lib.physics.dim.KhysDimensions;
import com.koper.koper_lib.api.core.KoperNetwork;
import net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.MoverType;
import net.minecraft.world.phys.Vec3;
import org.joml.Quaterniond;
import java.util.*;

public final class KontraMotionServer {
    private KontraMotionServer() {}
    private static final Map<UUID,KontraMotionState> PEERS = new HashMap<>();
    // same as vanilla's "moved wrongly" gate (0.0625 squared distance)
    static final double SERVER_TOLERANCE = 0.25;
    private static long nextEpoch;
    private static final Set<UUID> READY=new HashSet<>();
    private static final Map<UUID,net.minecraft.world.entity.Entity> RIDERS=new HashMap<>();
    // Short lived, nonpersistent tickets: moving crew must survive vanilla visibility changes.
    private static final net.minecraft.server.level.TicketType CREW_TICKET=new net.minecraft.server.level.TicketType(20,
        net.minecraft.server.level.TicketType.FLAG_LOADING | net.minecraft.server.level.TicketType.FLAG_SIMULATION);
    public static void track(net.minecraft.world.entity.Entity entity) {
        if(!entity.level().isClientSide() && KhysDimensions.getFor(entity.level().dimension().identifier().toString()).flight().fastFlight())
            RIDERS.put(entity.getUUID(),entity);
    }
    public static Collection<net.minecraft.world.entity.Entity> occupants(ServerLevel level) {
        var entities=new LinkedHashMap<UUID,net.minecraft.world.entity.Entity>();
        for(var entity:level.getAllEntities()) if(entity!=null) entities.put(entity.getUUID(),entity);
        for(var entity:RIDERS.values()) if(entity.level()==level && !entity.isRemoved()) entities.put(entity.getUUID(),entity);
        return List.copyOf(entities.values());
    }
    // the part of occupants() tick() acts on: seats and entities glued to a deck. every other entity
    // (deck 0, no seat) fell through tick() untouched, and copying the whole level into a map and a
    // list every tick for them was pure garbage
    private static List<net.minecraft.world.entity.Entity> movers(ServerLevel level) {
        var entities=new LinkedHashMap<UUID,net.minecraft.world.entity.Entity>();
        for(var entity:level.getAllEntities())
            if(entity!=null && (entity instanceof KontraSeat || KontraGlue.mind(entity).deckId!=0)) entities.put(entity.getUUID(),entity);
        for(var entity:RIDERS.values()) if(entity.level()==level && !entity.isRemoved()) entities.put(entity.getUUID(),entity);
        return List.copyOf(entities.values());
    }
    public static net.minecraft.world.entity.Entity tracked(UUID id) {
        var entity=RIDERS.get(id);return entity!=null && !entity.isRemoved()?entity:null;
    }
    private static void keepChunk(ServerLevel level,Vec3 at) {
        var chunk=new net.minecraft.world.level.ChunkPos(((int)Math.floor(at.x))>>4,((int)Math.floor(at.z))>>4);
        level.getChunkSource().addTicketWithRadius(CREW_TICKET,chunk,2);
        level.getChunk(chunk.x(),chunk.z());
    }
    // owner 2026-12-10 (KL-156): at 33-70 b/s the crew flew out of what the server had loaded. the player's
    // own movement then read a missing chunk and the server thread loaded it from disk on the spot, 0.5 to
    // 1.7 s a time, and after the hitch the carry session threw the rider off. load the corridor the body
    // will cross in the next few seconds instead, asynchronously: loading only, nothing in it ticks
    // -Dkoperlib.flightAhead=false turns the corridor and the chunk sender's flight mode off (A/B, escape hatch)
    static final boolean AHEAD_ON=!"false".equals(System.getProperty("koperlib.flightAhead"));
    static final double AHEAD_SECONDS=4.0, AHEAD_STEP=16.0, AHEAD_MIN_SPEED=8.0, AHEAD_MAX_BLOCKS=640.0;
    private static final net.minecraft.server.level.TicketType AHEAD_TICKET=new net.minecraft.server.level.TicketType(40,
        net.minecraft.server.level.TicketType.FLAG_LOADING);
    // what the chunk sender reads (KontraChunkSenderMixin): the horizontal velocity of the body a player
    // rides, stamped with the server tick, so a player who got off stops counting within a few ticks
    private record Ahead(Vec3 velocity,int tick) {}
    private static final Map<UUID,Ahead> AHEAD=new java.util.concurrent.ConcurrentHashMap<>();
    public static Vec3 aheadOf(ServerPlayer p) {
        var a=AHEAD.get(p.getUUID());
        if(a==null) return null;
        if(p.level().getServer().getTickCount()-a.tick()>5) { AHEAD.remove(p.getUUID()); return null; }
        return a.velocity();
    }
    private static void keepAhead(ServerPlayer p,long body) {
        AHEAD.remove(p.getUUID());
        if(!AHEAD_ON) return;
        var level=(ServerLevel)p.level();var at=p.position();
        var entry=KoperPhys.all().get(body);
        if(entry==null) return;
        var raw=KoperPhysBridge.bodyState(entry.worldHandle(),body);
        if(raw==null) return;
        var v=new com.koper.koper_lib.physics.body.KhysBodyState(body,raw).velocity();
        double speed=Math.sqrt(v.x*v.x+v.z*v.z);
        if(!Double.isFinite(speed) || speed<AHEAD_MIN_SPEED) { AHEAD_HELD.remove(p.getUUID()); return; }
        AHEAD.put(p.getUUID(),new Ahead(new Vec3(v.x,0,v.z),level.getServer().getTickCount()));
        double reach=Math.min(speed*AHEAD_SECONDS,AHEAD_MAX_BLOCKS), dx=v.x/speed, dz=v.z/speed;
        int now=level.getServer().getTickCount();
        if(aheadBudgetTick!=now) { aheadBudgetTick=now; aheadBudget=AHEAD_NEW_PER_TICK; }
        var held=AHEAD_HELD.computeIfAbsent(p.getUUID(),k -> new it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap());
        held.values().removeIf(t -> now-t>=AHEAD_REFRESH*2); // ticket timed out by now, a new add costs budget again
        long last=Long.MIN_VALUE;
        // near to far: when the server-wide budget runs out, the chunks the body reaches first are the ones held
        for(double d=AHEAD_STEP;d<=reach;d+=AHEAD_STEP) {
            var chunk=new net.minecraft.world.level.ChunkPos(((int)Math.floor(at.x+dx*d))>>4,((int)Math.floor(at.z+dz*d))>>4);
            long key=chunk.pack();
            if(key==last) continue;
            last=key;
            int since=held.getOrDefault(key,Integer.MIN_VALUE);
            if(since!=Integer.MIN_VALUE && now-since<AHEAD_REFRESH) continue; // ticket still has >= 20 ticks left
            boolean fresh=since==Integer.MIN_VALUE;
            if(fresh && aheadBudget<=0) break;
            if(fresh) aheadBudget--;
            held.put(key,now);
            level.getChunkSource().addTicketWithRadius(AHEAD_TICKET,chunk,1);
        }
    }
    // a fresh corridor chunk is a disk load (3x3 with the radius); twelve riders at 70 b/s each asking
    // for forty a tick is what turns a fast flight into a server stall. refreshes are free, new ones share this
    static final int AHEAD_NEW_PER_TICK=Integer.getInteger("koperlib.flightAheadPerTick",12);
    // the ticket lives 40 ticks: re-adding it every tick only churned the distance manager
    static final int AHEAD_REFRESH=20;
    private static int aheadBudgetTick=-1, aheadBudget;
    private static final Map<UUID,it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap> AHEAD_HELD=new java.util.concurrent.ConcurrentHashMap<>();
    public static KontraFrame frame(long id) {
        float[] p=KoperPhys.getCachedPos(id), q=KoperPhys.getCachedRot(id);
        if (p==null || q==null) return null;
        return new KontraFrame(new Vec3(p[0],p[1],p[2]),new Quaterniond(q[0],q[1],q[2],q[3]),
            Vec3.ZERO,Vec3.ZERO,new Vec3(p[0],p[1],p[2]),0);
    }
    public static Vec3 anchor(ServerPlayer p,long body) {
        var s=PEERS.get(p.getUUID()); return s!=null && s.body==body && s.dimension.equals(dimension(p))?s.anchor():null;
    }
    public static Vec3 interactionEye(ServerPlayer player) {
        var state=PEERS.get(player.getUUID());
        if(state!=null && ready(player,state.body) && state.dimension.equals(dimension(player)) && joined(bodyFor(player),state.body)) {
            var pose=frame(state.body);
            if(pose!=null) return pose.toWorld(state.anchor()).add(0,player.getEyeHeight(),0);
        }
        return player.getEyePosition();
    }
    private static boolean teleportPending(ServerPlayer p) {
        return ((com.koper.koper_lib.mixin.ServerGamePacketAccessor)p.connection).koper$pendingTeleport()!=null;
    }
    private static long bodyFor(ServerPlayer p) {return p.getVehicle() instanceof KontraSeat seat?seat.kontraId():KontraGlue.mind(p).deckId;}
    public static boolean ready(ServerPlayer p,long body) {var state=PEERS.get(p.getUUID());return state!=null && state.body==body && READY.contains(p.getUUID()) && !teleportPending(p);}
    public static boolean teleportReady(ServerPlayer p) {return !teleportPending(p);}
    public static boolean managed(ServerPlayer p) {
        var state=PEERS.get(p.getUUID());
        return !p.isPassenger() && READY.contains(p.getUUID()) && !teleportPending(p) && state!=null && state.dimension.equals(dimension(p)) && joined(bodyFor(p),state.body);
    }
    private static String dimension(ServerPlayer p) { return p.level().dimension().identifier().toString(); }
    private static void send(ServerPlayer p, KontraMotionState s, boolean correction) {
        var flight=KhysDimensions.getFor(dimension(p)).flight();
        var entry=KoperPhys.all().get(s.body);
        var raw=entry==null?null:KoperPhysBridge.bodyState(entry.worldHandle(),s.body);
        var state=raw==null?null:new com.koper.koper_lib.physics.body.KhysBodyState(s.body,raw);
        var v=state==null?new org.joml.Vector3d():state.velocity();
        var w=state==null?new org.joml.Vector3d():state.omega();
        var com=state==null?new org.joml.Vector3d():state.localCenterOfMass();
        KoperNetwork.send(p,new KontraMotionFramePayload(s.body,s.dimension,s.epoch,s.sequence(),s.anchor(),
            new Vec3(v.x,v.y,v.z),new Vec3(w.x,w.y,w.z),new Vec3(com.x,com.y,com.z),correction,flight.vacuumMomentum()));
    }
    public static Vec3 pointVelocity(long body,Vec3 at) {
        var e=KoperPhys.all().get(body);
        if(e==null) return Vec3.ZERO;
        var raw=com.koper.koper_lib.panama.KoperPhysBridge.bodyState(e.worldHandle(),body);
        if(raw==null) return Vec3.ZERO;
        var state=new com.koper.koper_lib.physics.body.KhysBodyState(body,raw);
        var pose=frame(body);if(pose==null)return Vec3.ZERO;
        var localCom=state.localCenterOfMass();var v=state.velocity();var w=state.omega();
        // Velocities are native; the lever arm belongs to the SAME cached frame as the rider.
        var coherent=new KontraFrame(pose.origin(),pose.rotation(),new Vec3(v.x,v.y,v.z),new Vec3(w.x,w.y,w.z),
            pose.toWorld(new Vec3(localCom.x,localCom.y,localCom.z)),pose.epoch());
        return coherent.velocityAt(at).scale(1.0/20);
    }
    public static void tick(MinecraftServer server) {
        for(var level:server.getAllLevels()) {
            if(!KhysDimensions.getFor(level.dimension().identifier().toString()).flight().fastFlight()) continue;
            for(var entity:movers(level)) {
                if(entity==null) continue;
                if(entity instanceof KontraSeat seat) {
                    var pose=frame(seat.kontraId());
                    var entry=KoperPhys.all().get(seat.kontraId());
                    if(pose==null || entry==null || !entry.levelKey().equals(KoperPhys.levelKey(level))) {
                        seat.ejectPassengers();seat.discard();continue;
                    }
                    track(seat);
                    if(!seat.getPassengers().isEmpty()) {
                        var local=seat.localPos();keepChunk(level,pose.toWorld(new Vec3(local[0],local[1],local[2])));
                    }
                    for(var passenger:seat.getPassengers()) track(passenger);
                    seat.syncServerPose();continue;
                }
                if(entity instanceof net.minecraft.world.entity.player.Player || entity.isPassenger()) continue;
                var mind=KontraGlue.mind(entity);var pose=frame(mind.deckId);var entry=KoperPhys.all().get(mind.deckId);
                if(mind.deckId!=0 && (pose==null || entry==null || !entry.levelKey().equals(KoperPhys.levelKey(level)))) {
                    KontraGlue.release(entity,mind,"body-unavailable",false);continue;
                }
                if(pose==null || entry==null || entry.aligned) continue;
                track(entity);
                if(mind.basePos!=null && mind.baseRot!=null) {
                    var p=mind.basePos;var q=mind.baseRot;
                    var before=new KontraFrame(new Vec3(p[0],p[1],p[2]),new Quaterniond(q[0],q[1],q[2],q[3]),Vec3.ZERO,Vec3.ZERO,new Vec3(p[0],p[1],p[2]),0);
                    var at=pose.toWorld(before.toLocal(entity.position()));
                    keepChunk(level,at);
                    entity.setPos(at);
                }
                var p=pose.origin();var q=pose.rotation();
                mind.basePos=new float[]{(float)p.x,(float)p.y,(float)p.z};
                mind.baseRot=new float[]{(float)q.x,(float)q.y,(float)q.z,(float)q.w};
            }
        }
        RIDERS.values().removeIf(entity -> entity.isRemoved() || (!(entity instanceof KontraSeat) && !entity.isPassenger() && KontraGlue.mind(entity).deckId==0)
            || !KhysDimensions.getFor(entity.level().dimension().identifier().toString()).flight().fastFlight());
        for (ServerPlayer p:server.getPlayerList().getPlayers()) {
            if (teleportPending(p)) continue;
            var mind=KontraGlue.mind(p);
            // a lift leaving its stop: the session has to start on this tick, not after the player sank in
            boolean resumed=KontraGlue.resumeFromParked(p,mind);
            long body=bodyFor(p);
            var entry=KoperPhys.all().get(body);
            var pose=frame(body);
            // every dimension: in world space a fast deck turns the player's own reports into "moved too
            // quickly" and terrain sweeps of the whole ride. creative flyers who took off from the deck ride too
            boolean eligible=body!=0 && entry!=null && pose!=null && !entry.aligned
                && (p.isPassenger() || !p.isSpectator())
                && entry.levelKey().equals(KoperPhys.levelKey((ServerLevel)p.level()))
                && ServerPlayNetworking.canSend(p,KontraMotionFramePayload.TYPE);
            var s=PEERS.get(p.getUUID());
            if (!eligible) { AHEAD.remove(p.getUUID()); AHEAD_HELD.remove(p.getUUID()); leave(p); continue; }
            keepAhead(p,body);
            // one session for the whole joined build: stepping from the hull onto a wing or the tail (other
            // bodies of one plane) restarted it, and every restart was a chance to be put somewhere else
            if (s!=null && s.body!=body && s.dimension.equals(dimension(p)) && joined(s.body,body) && frame(s.body)!=null) {
                body=s.body; pose=frame(body);
            }
            if (s==null || s.body!=body || !s.dimension.equals(dimension(p))) {
                // the body has already moved this tick and the player has not: its spot on the body is where
                // it stood while the body was parked, not where the moved body now finds it
                Vec3 spot=pose.toLocal(p.position());
                if (resumed && mind.deckId==body && mind.basePos!=null && mind.baseRot!=null) {
                    var bp=mind.basePos;var bq=mind.baseRot;
                    spot=new KontraFrame(new Vec3(bp[0],bp[1],bp[2]),new Quaterniond(bq[0],bq[1],bq[2],bq[3]),Vec3.ZERO,Vec3.ZERO,new Vec3(bp[0],bp[1],bp[2]),0).toLocal(p.position());
                }
                s=new KontraMotionState(body,dimension(p),++nextEpoch,spot);
                com.koper.koper_lib.physics.carry.KhysCarryTrace.event(false,"session-start",p.getId(),0,"body "+body+" epoch "+s.epoch);
                // a start, not a correction: the client keeps its own spot when it already rides this body
                PEERS.put(p.getUUID(),s); READY.remove(p.getUUID()); send(p,s,false);
            } else if(!READY.contains(p.getUUID())) { send(p,s,false); continue; } else if(p.isPassenger()) {
                s.solved(pose.toLocal(p.position()));
            } else {
                // Hull CCD owns travel collision. Resolve the player's small own movement at the new anchor.
                p.setPos(pose.toWorld(s.anchor()));
                p.connection.resetPosition();
        ((ServerLevel)p.level()).getChunkSource().move(p);
                p.move(MoverType.SELF,Vec3.ZERO);
                // the server's own slope solve at rest nudges a player on a tilted body a few centimetres a
                // tick; taken as the anchor, those nudges added up to a slide down the slope and a correction
                // every tick. only a real push (a hull moving into the player) moves the anchor here
                Vec3 settled=pose.toLocal(p.position());
                if (settled.distanceTo(s.anchor())>SERVER_TOLERANCE) s.solved(settled);
                else p.setPos(pose.toWorld(s.anchor()));
                if (!joined(mind.deckId,body)) { leave(p); continue; }
            }
            send(p,s,false);
        }
    }
    public static void handle(ServerPlayer p,KontraMotionPayload packet) {
        var s=PEERS.get(p.getUUID());
        if (s==null || teleportPending(p) || !s.dimension.equals(dimension(p)) || !joined(bodyFor(p),s.body)) return;
        // a report from a session that already ended is late mail, not a wrong step: no correction for it
        if (packet.epoch()!=s.epoch || packet.body()!=s.body) return;
        var pose=frame(s.body);
        boolean first=!s.started();
        // a first report is taken as it is, but only inside the body's carry zone
        if (first && pose!=null && KontraFrame.finite(packet.local()) && !KontraGlue.inCarryZone(p,s.body,pose.toWorld(packet.local()))) {
            com.koper.koper_lib.physics.carry.KhysCarryTrace.event(false,"session-reject",p.getId(),0,"first report outside the carry zone "+packet.local());
            send(p,s,true); return;
        }
        if (pose==null || !Float.isFinite(packet.yaw()) || !Float.isFinite(packet.pitch())
            || !s.accept(packet.body(),packet.dimension(),packet.epoch(),packet.sequence(),p.level().getGameTime(),packet.local())) {
            com.koper.koper_lib.physics.carry.KhysCarryTrace.event(false,"session-reject",p.getId(),0,String.format(java.util.Locale.ROOT,
                "body %d/%d epoch %d/%d seq %d/%d step %.2f",packet.body(),s.body,packet.epoch(),s.epoch,packet.sequence(),s.sequence(),
                KontraFrame.finite(packet.local())?packet.local().distanceTo(s.anchor()):-1));
            send(p,s,true); return;
        }
        READY.add(p.getUUID());
        if(p.isPassenger()) {send(p,s,false);return;}
        if (first) {
            p.setPos(pose.toWorld(packet.local()));
            p.connection.resetPosition();
            ((ServerLevel)p.level()).getChunkSource().move(p);
            p.setYRot(packet.yaw()); p.setXRot(Math.max(-90,Math.min(90,packet.pitch())));
            s.solved(packet.local());
            com.koper.koper_lib.physics.carry.KhysCarryTrace.event(false,"session-first",p.getId(),0,"took the client's spot "+packet.local());
            send(p,s,false);
            return;
        }
        p.setPos(pose.toWorld(s.anchor()));
        Vec3 own=pose.directionToWorld(packet.local().subtract(s.anchor()));
        p.move(MoverType.SELF,own);
        p.connection.resetPosition();
        ((ServerLevel)p.level()).getChunkSource().move(p);
        p.setYRot(packet.yaw()); p.setXRot(Math.max(-90,Math.min(90,packet.pitch())));
        Vec3 before=s.anchor();
        // vanilla's rule for moving players: the server replays the step and keeps the client's own
        // position unless its replay ends more than a quarter block away. on a tilted body both solves
        // round the slope differently by a few centimetres, and correcting that put the player back
        // every tick (owner: teleports, "held by an anticheat")
        Vec3 replayed=pose.toLocal(p.position());
        if (replayed.distanceTo(packet.local())<=SERVER_TOLERANCE) {
            p.setPos(pose.toWorld(packet.local()));
            s.solved(packet.local());
        } else s.solved(replayed);
        // vanilla's own move handler is skipped for this player: hunger and walk stats come from the walk on
        // the body, never from the ride
        Vec3 walked=pose.directionToWorld(s.anchor().subtract(before));
        p.checkMovementStatistics(walked.x,walked.y,walked.z);
        // Correct only actual blocked steps. ACKs preserve outstanding client prediction.
        boolean blocked=s.anchor().distanceToSqr(packet.local())>.0025;
        if(blocked) com.koper.koper_lib.physics.carry.KhysCarryTrace.event(false,"session-blocked",p.getId(),0,String.format(java.util.Locale.ROOT,
            "wanted (%.2f %.2f %.2f) got (%.2f %.2f %.2f) off %.2f",packet.local().x,packet.local().y,packet.local().z,
            s.anchor().x,s.anchor().y,s.anchor().z,s.anchor().distanceTo(packet.local())));
        send(p,s,blocked);
    }
    public static void leave(ServerPlayer p) { leave(p,true); }

    /** True when the carry session took the exit over: the client is put there in the body's frame, not in world space. */
    public static boolean rebaseDismount(ServerPlayer player, long seatBody, Vec3 exit) {
        var mind = KontraGlue.mind(player);
        var session = PEERS.get(player.getUUID());
        if (session == null || !session.dimension.equals(dimension(player)) || !joined(session.body, seatBody)) return false;
        var entry = KoperPhys.all().get(session.body);
        var pose = frame(session.body);
        if (entry == null || entry.aligned || pose == null
                || !KontraGlue.inCarryZone(player, seatBody, exit)) {
            KontraGlue.release(player, mind, "seat-exit", false);
            leave(player);
            return false;
        }
        // A seated anchor belongs to the mount. A fresh epoch also drops any outstanding walking
        // reports made before mounting, which would otherwise replay against the new exit position.
        var next = new KontraMotionState(session.body, session.dimension, ++nextEpoch, pose.toLocal(exit));
        PEERS.put(player.getUUID(), next);
        READY.remove(player.getUUID());
        mind.deckId = session.body;
        var origin = pose.origin();
        var rotation = pose.rotation();
        mind.basePos = new float[]{(float) origin.x, (float) origin.y, (float) origin.z};
        mind.baseRot = new float[]{(float) rotation.x, (float) rotation.y, (float) rotation.z, (float) rotation.w};
        mind.ghostX = mind.ghostY = mind.ghostZ = 0.0;
        mind.lostTicks = 0;
        send(player, next, true);
        return true;
    }

    public static void leave(ServerPlayer p,boolean momentum) {
        AHEAD_HELD.remove(p.getUUID());
        READY.remove(p.getUUID());
        var old=PEERS.remove(p.getUUID());
        if(old!=null) com.koper.koper_lib.physics.carry.KhysCarryTrace.event(false,"session-leave",p.getId(),0,"body "+old.body+" deck now "+KontraGlue.mind(p).deckId);
        if (old!=null && ServerPlayNetworking.canSend(p,KontraMotionFramePayload.TYPE))
            KoperNetwork.send(p,new KontraMotionFramePayload(0,dimension(p),++nextEpoch,0,Vec3.ZERO,
                momentum && old.dimension.equals(dimension(p))?pointVelocity(old.body,p.position()).scale(20):Vec3.ZERO,
                Vec3.ZERO,Vec3.ZERO,true,KhysDimensions.getFor(dimension(p)).flight().vacuumMomentum()));
    }
    // the same joined build: one body, or two bodies of one assembly
    static boolean joined(long a,long b) {
        return a!=0 && b!=0 && (a==b || KoperPhys.assemblyOf(a).contains(b));
    }
    public static void forget(UUID player) { PEERS.remove(player); READY.remove(player); }
    public static void clear() { PEERS.clear(); READY.clear(); RIDERS.clear(); }
}

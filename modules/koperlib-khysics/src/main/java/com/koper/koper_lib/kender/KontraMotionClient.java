package com.koper.koper_lib.kender;

import com.koper.koper_lib.network.*;
import com.koper.koper_lib.physics.*;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.world.phys.Vec3;
import org.joml.Quaterniond;

public final class KontraMotionClient {
    private KontraMotionClient() {}
    private static KontraMotionFramePayload session;
    private static long sequence;
    private static boolean initialized;
    private static KontraMotionFramePayload pending;
    public static void receive(KontraMotionFramePayload p) {
        var mc=Minecraft.getInstance();
        if (mc.player==null || !mc.player.level().dimension().identifier().toString().equals(p.dimension())) return;
        if (session!=null && p.epoch()<session.epoch()) return;
        boolean changed=session==null || session.epoch()!=p.epoch();
        session=p;
        if (changed) { sequence=p.sequence(); initialized=false; }
        if (p.body()==0) {
            pending=null;
            var mind=KontraGlue.mind(mc.player);
            com.koper.koper_lib.physics.carry.KhysCarryTrace.event(true,"session-left",mc.player.getId(),0,"deck "+mind.deckId);
            KontraGlue.release(mc.player,mind,"server-frame-left",false);
            mind.ghostX=p.linearVelocity().x/20;mind.ghostY=p.linearVelocity().y/20;mind.ghostZ=p.linearVelocity().z/20;
            return;
        }
        if (changed || p.correction() || !initialized) pending=p;
        applyPending();
    }
    public static void applyPending() {
        var mc=Minecraft.getInstance();
        var p=pending;
        if (p==null || mc.player==null || !mc.player.level().dimension().identifier().toString().equals(p.dimension())) return;
        // riding something that is not a seat (a boat or a turret on a deck): that vehicle places the player
        // every tick. the session's spot on the body fought it, the player jumped between the two
        var vehicle=mc.player.getVehicle();
        if (vehicle!=null && !(vehicle instanceof com.koper.koper_lib.physics.KontraSeat)) { pending=null; return; }
        // a seat exit's spot comes before the packet that takes the player off the seat; applied now the seat
        // would put the player straight back, so it waits until they are off
        if (vehicle!=null && p.correction()) return;
        var frame=frame(p.body());
        if (frame==null) return; // geometry can arrive in fragments; wait rather than move into an absent hull
        {
            var mind=KontraGlue.mind(mc.player);
            Vec3 own=frame.toLocal(mc.player.position());
            // a new session starts from where the server last heard of the player, which on a moving body is
            // ticks behind. a client already riding this body keeps its own spot and reports it; the server
            // takes it if it fits its replay, and only a real disagreement comes back as a correction
            boolean keep=!initialized && !p.correction() && mind.deckId!=0 && KontraGlue.inCarryZone(mc.player,p.body(),mc.player.position());
            Vec3 local=keep?own:p.local();
            var target=frame.toWorld(local);
            com.koper.koper_lib.physics.carry.KhysCarryTrace.event(true,keep?"session-init-kept":p.correction()?"session-correction":"session-init",
                mc.player.getId(),mc.player.position().distanceTo(target),
                String.format(java.util.Locale.ROOT,"epoch %d seq %d server local (%.2f %.2f %.2f) client local (%.2f %.2f %.2f)",
                    p.epoch(),p.sequence(),p.local().x,p.local().y,p.local().z,own.x,own.y,own.z));
            mc.player.setPos(target);
            // the frame the player was just put in is the base of the next carry. clearing it skipped the
            // carry for one tick after every correction: a tick of travel behind, 2 blocks at 40 blocks/s
            var o=frame.origin(); var q=frame.rotation();
            mind.deckId=p.body();
            mind.basePos=new float[]{(float)o.x,(float)o.y,(float)o.z};
            mind.baseRot=new float[]{(float)q.x,(float)q.y,(float)q.z,(float)q.w};
            boolean first=!initialized;
            initialized=true; pending=null;
            if(first && ClientPlayNetworking.canSend(KontraMotionPayload.TYPE))
                ClientPlayNetworking.send(new KontraMotionPayload(p.body(),p.dimension(),p.epoch(),++sequence,local,mc.player.getYRot(),mc.player.getXRot()));
        }
    }
    public static boolean managed(LocalPlayer p) {
        return initialized && session!=null && session.body()!=0 && session.dimension().equals(p.level().dimension().identifier().toString())
            && KontraGlue.mind(p).deckId!=0 && !p.isPassenger()
            && frame(session.body())!=null && ClientPlayNetworking.canSend(KontraMotionPayload.TYPE);
    }
    public static boolean fast(net.minecraft.world.entity.Entity e) {
        return e instanceof LocalPlayer p && managed(p);
    }
    public static Vec3 departure(net.minecraft.world.entity.Entity e,Vec3 at) {
        if(!(e instanceof LocalPlayer) || session==null || session.body()==0) return null;
        var pose=frame(session.body());return pose==null?null:pose.velocityAt(at).scale(1.0/20);
    }
    public static boolean vacuum(net.minecraft.world.entity.Entity e) {
        return session!=null && session.vacuum() && e instanceof LocalPlayer;
    }
    public static boolean send(LocalPlayer p) {
        if (!managed(p)) return false;
        var f=frame(session.body());
        ClientPlayNetworking.send(new KontraMotionPayload(session.body(),session.dimension(),session.epoch(),++sequence,
            f.toLocal(p.position()),p.getYRot(),p.getXRot()));
        return true;
    }
    private static KontraFrame frame(long id) {
        var k=KenderClientState.getById(id);
        if (k==null || k.currPos==null || k.currRot==null) return null;
        var p=k.currPos; var q=k.currRot;
        var origin=new Vec3(p[0],p[1],p[2]);var rotation=new Quaterniond(q[0],q[1],q[2],q[3]);
        Vec3 v=Vec3.ZERO,w=Vec3.ZERO,com=origin;
        if(session!=null && session.body()==id) {
            v=session.linearVelocity();w=session.angularVelocity();
            var local=session.localCenterOfMass();var arm=rotation.transform(new org.joml.Vector3d(local.x,local.y,local.z));
            com=origin.add(arm.x,arm.y,arm.z);
        }
        return new KontraFrame(origin,rotation,v,w,com,k.currServerTick);
    }
    public static void clear() { session=null; pending=null; initialized=false; sequence=0; }
}

package com.koper.koper_lib.network;

import com.koper.koper_lib.physics.KontraRagdollSkeleton;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.Identifier;

import java.util.ArrayList;
import java.util.List;

public final class KontraRagdollPayloads {
    private KontraRagdollPayloads() {}

    /**
     * Server to client, every tick of a ragdoll. names: bone names, trunk first. trunkRest: the
     * trunk's centre in the standing frame. at: entity position. box: hitbox relative to it.
     * bones: world position and rotation xyzw per bone. step: the physics step the bones are from. active false ends the ragdoll and carries only where the entity stands.
     */
    public record Pose(int entityId, boolean active, int step, List<String> names, float[] trunkRest, float[] at, float[] box, float[] bones)
            implements CustomPacketPayload {
        public static final Type<Pose> TYPE = new Type<>(Identifier.fromNamespaceAndPath("koper_lib", "ragdoll"));
        public static final StreamCodec<RegistryFriendlyByteBuf, Pose> CODEC = StreamCodec.of(
            (b, p) -> {
                b.writeVarInt(p.entityId); b.writeBoolean(p.active);
                if (!p.active) { write(b, p.at); return; }
                b.writeInt(p.step);
                b.writeVarInt(p.names.size());
                for (String n : p.names) b.writeUtf(n, 64);
                write(b, p.trunkRest); write(b, p.at); write(b, p.box); write(b, p.bones);
            },
            b -> {
                int id = b.readVarInt();
                if (!b.readBoolean()) {
                    float[] at = read(b, 3);
                    return end(id, new net.minecraft.world.phys.Vec3(at[0], at[1], at[2]));
                }
                int step = b.readInt();
                int n = b.readVarInt();
                if (n < 1 || n > 32) throw new IllegalArgumentException("ragdoll with " + n + " bones");
                List<String> names = new ArrayList<>(n);
                for (int i = 0; i < n; i++) names.add(b.readUtf(64));
                return new Pose(id, true, step, names, read(b, 3), read(b, 3), read(b, 6), read(b, n * 7));
            });
        /** Ends the ragdoll; the entity stands at {@code at}. */
        public static Pose end(int id, net.minecraft.world.phys.Vec3 at) {
            return new Pose(id, false, 0, List.of(), new float[3], new float[] {(float) at.x, (float) at.y, (float) at.z}, new float[6], new float[0]);
        }
        @Override public Type<? extends CustomPacketPayload> type() { return TYPE; }
    }

    /** Client to server: the local player was shoved by this kontra; the server measures the hit itself. */
    public record Hit(long kontraId) implements CustomPacketPayload {
        public static final Type<Hit> TYPE = new Type<>(Identifier.fromNamespaceAndPath("koper_lib", "kontra_hit"));
        public static final StreamCodec<RegistryFriendlyByteBuf, Hit> CODEC = StreamCodec.of(
            (b, p) -> b.writeLong(p.kontraId), b -> new Hit(b.readLong()));
        @Override public Type<? extends CustomPacketPayload> type() { return TYPE; }
    }

    /** Client to server, once per entity type: the ragdoll skeleton measured from its model. */
    public record Skeleton(String entityType, KontraRagdollSkeleton skeleton) implements CustomPacketPayload {
        public static final Type<Skeleton> TYPE = new Type<>(Identifier.fromNamespaceAndPath("koper_lib", "ragdoll_skeleton"));
        public static final StreamCodec<RegistryFriendlyByteBuf, Skeleton> CODEC = StreamCodec.of(
            (b, p) -> {
                b.writeUtf(p.entityType, 256);
                b.writeFloat(p.skeleton.height());
                b.writeVarInt(p.skeleton.bones().size());
                for (var bone : p.skeleton.bones()) {
                    b.writeUtf(bone.name(), 64);
                    write(b, bone.center()); write(b, bone.half()); write(b, bone.pivot());
                }
            },
            b -> {
                String type = b.readUtf(256);
                float height = b.readFloat();
                int n = b.readVarInt();
                if (n < 1 || n > 32) throw new IllegalArgumentException("skeleton with " + n + " bones");
                List<KontraRagdollSkeleton.Bone> bones = new ArrayList<>(n);
                for (int i = 0; i < n; i++) bones.add(new KontraRagdollSkeleton.Bone(b.readUtf(64), read(b, 3), read(b, 3), read(b, 3)));
                return new Skeleton(type, new KontraRagdollSkeleton(height, bones));
            });
        @Override public Type<? extends CustomPacketPayload> type() { return TYPE; }
    }

    private static void write(RegistryFriendlyByteBuf b, float[] v) { for (float f : v) b.writeFloat(f); }

    private static float[] read(RegistryFriendlyByteBuf b, int n) {
        float[] out = new float[n];
        for (int i = 0; i < n; i++) out[i] = b.readFloat();
        return out;
    }
}

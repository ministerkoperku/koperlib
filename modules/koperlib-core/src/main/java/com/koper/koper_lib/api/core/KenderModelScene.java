package com.koper.koper_lib.api.core;

import com.mojang.blaze3d.vertex.PoseStack;
import net.fabricmc.api.EnvType;
import net.fabricmc.api.Environment;
import net.minecraft.client.renderer.OrderedSubmitNodeCollector;
import net.minecraft.core.BlockPos;
import net.minecraft.resources.Identifier;
import net.minecraft.world.level.block.state.BlockState;

import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/** Model geometry owned by a client assembly independently of a native physics body. */
@Environment(EnvType.CLIENT)
public final class KenderModelScene {
    public enum Result { SUBMITTED_CPU, UNHANDLED, UNAVAILABLE }

    public record Owner(UUID session, Identifier namespace, UUID identity, UUID lifetime) {
        public Owner {
            Objects.requireNonNull(session);
            Objects.requireNonNull(namespace);
            Objects.requireNonNull(identity);
            Objects.requireNonNull(lifetime);
        }
    }

    /** Pose maps the block corner into camera space; subtract double world coordinates first. */
    public record Context(Owner owner, BlockPos localPos, BlockState state,
                          PoseStack.Pose cornerToCamera, int packedLight, int tint) {
        public Context {
            Objects.requireNonNull(owner);
            localPos = Objects.requireNonNull(localPos).immutable();
            cornerToCamera = Objects.requireNonNull(cornerToCamera).copy();
        }

        @Override public PoseStack.Pose cornerToCamera() { return cornerToCamera.copy(); }
    }

    public interface Provider {
        Result submit(OrderedSubmitNodeCollector collector, Context context);
        default void dispose(Owner owner) {}
        default void clear() {}
    }

    private record Identity(Identifier namespace, UUID id) {}
    private static final Map<Identity, Owner> OWNERS = new HashMap<>();
    private static UUID session = UUID.randomUUID();
    private static Provider provider;

    private KenderModelScene() {}

    public static void install(Provider value) {
        Provider previous;
        synchronized (KenderModelScene.class) {
            previous = provider;
            OWNERS.clear();
            session = UUID.randomUUID();
            provider = value;
        }
        if (previous != null) previous.clear();
    }

    /** Reacquiring a disposed identity starts a new lifetime and cannot revive old contexts. */
    public static synchronized Owner owner(Identifier namespace, UUID identity) {
        var key = new Identity(Objects.requireNonNull(namespace), Objects.requireNonNull(identity));
        return OWNERS.computeIfAbsent(key, ignored -> new Owner(session, namespace, identity, UUID.randomUUID()));
    }

    /** Submit and lifecycle callbacks run on the client/render thread, outside registry locks. */
    public static Result submit(OrderedSubmitNodeCollector collector, Context context) {
        Objects.requireNonNull(context);
        Provider current;
        synchronized (KenderModelScene.class) {
            Owner owner = context.owner();
            if (provider == null || !owner.session().equals(session)
                    || !owner.equals(OWNERS.get(new Identity(owner.namespace(), owner.identity()))))
                return Result.UNAVAILABLE;
            current = provider;
        }
        return Objects.requireNonNull(current.submit(collector, context));
    }

    public static void dispose(Owner owner) {
        Provider current;
        synchronized (KenderModelScene.class) {
            if (owner == null || !OWNERS.remove(new Identity(owner.namespace(), owner.identity()), owner)) return;
            current = provider;
        }
        if (current != null) current.dispose(owner);
    }

    /** World changes and resource reloads invalidate every extracted context from the old session. */
    public static void clear() {
        Provider current;
        synchronized (KenderModelScene.class) {
            OWNERS.clear();
            session = UUID.randomUUID();
            current = provider;
        }
        if (current != null) current.clear();
    }
}

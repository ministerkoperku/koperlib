package com.koper.koper_lib.compat.create;

import com.zurrtum.create.content.trains.entity.CarriageContraptionEntity;
import net.minecraft.world.phys.Vec3;
import org.joml.Quaternionf;
import org.joml.Vector3f;

public interface KoperCreateBogeyFrame {
    void koperlib$mountOffset(Vec3 offset);

    /** Null means Create already owns the entire placement of the bogey. */
    static Vec3 mountOffset(CarriageContraptionEntity entity, float partialTick, int spacing) {
        if (Float.isNaN(((KoperCreateContraptionAccess) entity).koperlib$railRiderYaw())) return null;
        float[] rotation = KoperCreateContraptions.parentRotation(entity);
        if (rotation == null) return null;
        Vec3 correction = KoperCreateContraptions.renderCorrection(entity, partialTick, System.nanoTime());

        // Create's rear bogey is spaced along the entity's original heading. The train body
        // supplies the rest of the rotation, while the bogey's steering angles are already world-space.
        float yaw = (float) Math.toRadians(entity.getViewYRot(partialTick) + 90f);
        float pitch = (float) Math.toRadians(-entity.getViewXRot(partialTick));
        Vector3f offset = new Quaternionf(rotation[0], rotation[1], rotation[2], rotation[3])
            .rotateY(yaw).rotateX(pitch).transform(new Vector3f(0, 0, spacing));
        return correction.add(offset.x, offset.y, offset.z);
    }
}

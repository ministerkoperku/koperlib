package com.koper.koper_lib.compat.create;

import com.koper.koper_lib.api.khysics.blockentity.KhysBlockEntityUpdates;
import com.zurrtum.create.foundation.blockEntity.SmartBlockEntity;

/** Loaded only when Create is installed on the client. */
public final class CreateClientBlockEntityUpdates {
    private CreateClientBlockEntityUpdates() {}

    public static int copycatMaterialId(net.minecraft.world.level.block.entity.BlockEntity entity) {
        return entity instanceof com.zurrtum.create.content.decoration.copycat.CopycatBlockEntity copycat
            ? net.minecraft.world.level.block.Block.getId(copycat.getMaterial()) : 0;
    }

    public static void install(KhysBlockEntityUpdates updates) {
        updates.register(SmartBlockEntity.class, SmartBlockEntity::readClient);
    }
}

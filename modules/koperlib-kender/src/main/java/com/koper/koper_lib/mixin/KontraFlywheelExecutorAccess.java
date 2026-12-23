package com.koper.koper_lib.mixin;

import com.zurrtum.create.client.flywheel.impl.task.ParallelTaskExecutor;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

import java.util.concurrent.atomic.AtomicBoolean;

@Mixin(ParallelTaskExecutor.class)
public interface KontraFlywheelExecutorAccess {
    @Accessor("running") AtomicBoolean koperlib$running();
}

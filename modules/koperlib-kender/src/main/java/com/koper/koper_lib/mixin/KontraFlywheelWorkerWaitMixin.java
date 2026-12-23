package com.koper.koper_lib.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.zurrtum.create.client.flywheel.impl.task.ParallelTaskExecutor;
import com.zurrtum.create.client.flywheel.impl.task.ThreadGroupNotifier;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;

@Mixin(targets = "com.zurrtum.create.client.flywheel.impl.task.ParallelTaskExecutor$WorkerThread")
public class KontraFlywheelWorkerWaitMixin {
    @Shadow @Final private ParallelTaskExecutor this$0;

    @WrapOperation(method = "spinThenWait", at = @At(value = "INVOKE",
            target = "Lcom/zurrtum/create/client/flywheel/impl/task/ThreadGroupNotifier;awaitNotification()V"))
    private void koperlib$waitWhileRunning(ThreadGroupNotifier notifier, Operation<Void> original) {
        // Check under the same monitor as stopWorkers' notification, so shutdown cannot wake us
        // just before we enter wait and then block forever trying to join this worker.
        synchronized (notifier) {
            if (((KontraFlywheelExecutorAccess) this$0).koperlib$running().get()) original.call(notifier);
        }
    }
}

package com.koper.koper_lib.coremod;

import org.junit.jupiter.api.Test;
import org.objectweb.asm.Handle;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.*;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class KoperMixinAuditTest {
    @Test void lateWrapperIsCheckedAfterItsOperationBridgeIsWoven() {
        var audit = new KoperMixinAudit();
        var target = target();
        target.methods.getFirst().instructions.add(new MethodInsnNode(Opcodes.INVOKESTATIC,
            target.name, "redirect$ragdoll", "()V", false));
        var redirect = new MethodNode(0, "redirect$ragdoll", "()V", null, null);
        redirect.instructions.add(new MethodInsnNode(Opcodes.INVOKESTATIC, "example/Renderer", "submit", "()V", false));
        target.methods.add(redirect);
        audit.observe(target, "example.ModelMixin", mixin());
        assertEquals(1, audit.pendingTargets());
        target.methods.getFirst().instructions.add(new MethodInsnNode(Opcodes.INVOKESTATIC,
            target.name, "wrapOperation$test$draw", "()V", false));
        assertTrue(audit.finish(target).isEmpty());
        assertEquals(0, audit.pendingTargets());
    }

    @Test void originalTargetPresenceDoesNotProveTheHandlerIsInvoked() {
        var audit = new KoperMixinAudit();
        var target = target();
        target.methods.getFirst().instructions.add(new MethodInsnNode(Opcodes.INVOKESTATIC,
            "example/Renderer", "submit", "()V", false));
        audit.observe(target, "example.ModelMixin", mixin());
        var failures = audit.finish(target);
        assertEquals(1, failures.size());
        assertEquals("example.ModelMixin", failures.getFirst().mixin());
        assertEquals("draw", failures.getFirst().original().name);
        assertTrue(audit.finish(target).isEmpty(), "A repeated export must not duplicate errors");
    }

    @Test void invokedynamicReferencesMustMatchTheExactHandlerDescriptor() {
        var audit = new KoperMixinAudit();
        var target = target();
        var bootstrap = new Handle(Opcodes.H_INVOKESTATIC, "example/Bootstrap", "make", "()V", false);
        target.methods.getFirst().instructions.add(new InvokeDynamicInsnNode("run", "()V", bootstrap,
            new Handle(Opcodes.H_INVOKESTATIC, target.name, "wrapOperation$test$draw", "(I)V", false)));
        audit.observe(target, "example.ModelMixin", mixin());
        assertEquals(1, audit.finish(target).size());
        target.methods.getFirst().instructions.add(new InvokeDynamicInsnNode("run", "()V", bootstrap,
            new Handle(Opcodes.H_INVOKESTATIC, target.name, "wrapOperation$test$draw", "()V", false)));
        audit.observe(target, "example.ModelMixin", mixin());
        assertTrue(audit.finish(target).isEmpty());
    }

    @Test void lateClassesAreCheckedWithoutAStartupSummaryOrDiskExport() {
        var audit = new KoperMixinAudit();
        assertTrue(audit.finish(target()).isEmpty());
        var late = target();
        late.name = "example/LateTarget";
        audit.observe(late, "example.ModelMixin", mixin());
        assertEquals(1, audit.finish(late).size());
    }

    @Test void lateMergedWrapMethodsAreStillAudited() {
        var audit = new KoperMixinAudit();
        var target = target();
        target.methods.removeLast();
        var mixin = mixin();
        mixin.methods.getFirst().visibleAnnotations.getFirst().desc =
            "Lcom/llamalad7/mixinextras/injector/wrapmethod/WrapMethod;";
        audit.observe(target, "example.ModelMixin", mixin);
        target.methods.add(new MethodNode(0, "wrapMethod$test$draw", "()V", null, null));
        assertEquals(1, audit.finish(target).size(), "Late declarations must not escape the final audit");
    }

    private static ClassNode target() {
        var node = new ClassNode();
        node.name = "example/Target";
        node.methods.add(new MethodNode(0, "submit", "()V", null, null));
        node.methods.add(new MethodNode(0, "wrapOperation$test$draw", "()V", null, null));
        return node;
    }

    private static ClassNode mixin() {
        var node = new ClassNode();
        var draw = new MethodNode(0, "draw", "()V", null, null);
        var annotation = new AnnotationNode("Lcom/llamalad7/mixinextras/injector/wrapoperation/WrapOperation;");
        annotation.values = List.of("method", List.of("submit()V"));
        draw.visibleAnnotations = List.of(annotation);
        node.methods.add(draw);
        return node;
    }
}

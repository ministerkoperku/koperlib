package com.koper.koper_lib.coremod;

import org.objectweb.asm.Handle;
import org.objectweb.asm.tree.*;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;

/** Collect during plugin application; judge only the final, late-woven class. */
final class KoperMixinAudit {
    record Handler(String mixin, String name, String descriptor, MethodNode original) {}
    private record Applied(String name, ClassNode source) {}
    private static final String[] PREFIXES = {"handler$", "redirect$", "modify$", "localvar$", "constant$",
        "args$", "wrapOperation$", "wrapMethod$", "wrapWithCondition$", "modifyExpressionValue$", "modifyReturnValue$", "modifyReceiver$"};
    private final Map<String, List<Applied>> pending = new HashMap<>();

    synchronized void observe(ClassNode target, String mixinName, ClassNode mixin) {
        pending.computeIfAbsent(target.name, ignored -> new ArrayList<>()).add(new Applied(mixinName, mixin));
    }

    private static List<Handler> handlers(ClassNode target, List<Applied> mixins) {
        var handlers = new ArrayList<Handler>();
        for (Applied mixin : mixins) {
            for (MethodNode merged : target.methods) {
                if (java.util.Arrays.stream(PREFIXES).noneMatch(merged.name::startsWith)) continue;
                MethodNode original = null;
                for (MethodNode candidate : mixin.source().methods) {
                    if (merged.name.endsWith("$" + candidate.name) && injection(candidate)
                            && (original == null || candidate.name.length() > original.name.length())) original = candidate;
                }
                if (original != null) handlers.add(new Handler(mixin.name(), merged.name, merged.desc, original));
            }
        }
        return handlers;
    }

    synchronized List<Handler> finish(ClassNode target) {
        var mixins = pending.remove(target.name);
        if (mixins == null) return List.of();
        var handlers = handlers(target, mixins);
        var called = new HashSet<String>();
        for (MethodNode method : target.methods) for (AbstractInsnNode instruction : method.instructions) {
            if (instruction instanceof MethodInsnNode call && call.owner.equals(target.name))
                called.add(call.name + call.desc);
            if (instruction instanceof InvokeDynamicInsnNode call) for (Object argument : call.bsmArgs)
                if (argument instanceof Handle handle && handle.getOwner().equals(target.name))
                    called.add(handle.getName() + handle.getDesc());
        }
        return handlers.stream().filter(handler -> !called.contains(handler.name() + handler.descriptor())).toList();
    }

    synchronized int pendingTargets() { return pending.size(); }

    private static boolean injection(MethodNode method) {
        for (List<AnnotationNode> annotations : java.util.Arrays.asList(method.visibleAnnotations, method.invisibleAnnotations))
            if (annotations != null) for (AnnotationNode annotation : annotations)
                if (annotation.desc.startsWith("Lorg/spongepowered/asm/mixin/injection/")
                        || annotation.desc.startsWith("Lcom/llamalad7/mixinextras/")) return true;
        return false;
    }
}

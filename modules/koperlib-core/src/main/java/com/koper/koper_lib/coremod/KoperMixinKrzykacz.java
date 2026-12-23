package com.koper.koper_lib.coremod;

import org.objectweb.asm.tree.AnnotationNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.MethodNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.spongepowered.asm.mixin.MixinEnvironment;
import org.spongepowered.asm.mixin.extensibility.IMixinConfigPlugin;
import org.spongepowered.asm.mixin.extensibility.IMixinInfo;
import org.spongepowered.asm.mixin.transformer.IMixinTransformer;
import org.spongepowered.asm.mixin.transformer.ext.Extensions;
import org.spongepowered.asm.mixin.transformer.ext.IExtension;
import org.spongepowered.asm.mixin.transformer.ext.ITargetClassContext;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

// every koperlib mixin that got applied but whose handler NOTHING calls gets yelled at here.
// require = 0 + a renamed/moved/inherited mc method = the mixin just quietly dies, this catches that.
// -Dkoperlib.mixinAudit=true force loads all targets so late classes get checked too (omni turns it on)
public class KoperMixinKrzykacz implements IMixinConfigPlugin {
    private static final Logger LOG = LoggerFactory.getLogger("KoperLib/MixinGuard");
    private static final Set<String> APPLIED = ConcurrentHashMap.newKeySet();
    private static final AtomicInteger DEAD = new AtomicInteger();
    private static final List<String> DEAD_LIST = java.util.Collections.synchronizedList(new ArrayList<>());
    private static final KoperMixinAudit AUDIT = new KoperMixinAudit();
    private static boolean installed;

    @Override public void onLoad(String mixinPackage) { installFinalAudit(); }
    @Override public String getRefMapperConfig() { return null; }
    @Override public boolean shouldApplyMixin(String targetClassName, String mixinClassName) { return true; }
    @Override public void acceptTargets(Set<String> myTargets, Set<String> otherTargets) {}
    @Override public List<String> getMixins() { return null; }
    @Override public void preApply(String targetClassName, ClassNode targetClass, String mixinClassName, IMixinInfo mixinInfo) {}

    @Override
    public void postApply(String targetClassName, ClassNode targetClass, String mixinClassName, IMixinInfo mixinInfo) {
        APPLIED.add(mixinClassName);
        AUDIT.observe(targetClass, mixinClassName, mixinInfo.getClassNode(0));
    }

    private static synchronized void installFinalAudit() {
        if (installed) return;
        var transformer = MixinEnvironment.getCurrentEnvironment().getActiveTransformer();
        if (!(transformer instanceof IMixinTransformer mixin) || !(mixin.getExtensions() instanceof Extensions extensions))
            throw new IllegalStateException("Mixin final-class auditing requires its extension registry");
        extensions.add(new IExtension() {
            @Override public boolean checkActive(MixinEnvironment environment) { return true; }
            @Override public void preApply(ITargetClassContext context) {}
            @Override public void postApply(ITargetClassContext context) {}
            @Override public void export(MixinEnvironment environment, String name, boolean force, ClassNode target) {
                for (var handler : AUDIT.finish(target)) {
                    String line = handler.mixin() + "#" + handler.original().name + " -> " + name;
                    DEAD_LIST.add(line);
                    DEAD.incrementAndGet();
                    LOG.error("[koperlib mixin] DID NOT TAKE EFFECT: {}. No final bytecode invocation references the handler. {} {}",
                        line, reason(target, handler.original()), describe(handler.original()));
                }
            }
        });
        installed = true;
    }

    // "@Inject(method=[render], at=INVOKE Lx;y()V)" from the handler's own annotation
    private static String describe(MethodNode m) {
        List<AnnotationNode> all = new ArrayList<>();
        if (m.visibleAnnotations != null) all.addAll(m.visibleAnnotations);
        if (m.invisibleAnnotations != null) all.addAll(m.invisibleAnnotations);
        for (AnnotationNode a : all) {
            if (!a.desc.startsWith("Lorg/spongepowered/asm/mixin/injection/") && !a.desc.startsWith("Lcom/llamalad7/mixinextras/")) continue;
            String kind = a.desc.substring(a.desc.lastIndexOf('/') + 1, a.desc.length() - 1);
            return "Declared as @" + kind + "(" + values(a) + ")";
        }
        return "";
    }

    private static String values(AnnotationNode a) {
        if (a.values == null) return "";
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i + 1 < a.values.size(); i += 2) {
            Object k = a.values.get(i), v = a.values.get(i + 1);
            if (!"method".equals(k) && !"at".equals(k) && !"target".equals(k) && !"value".equals(k)) continue;
            if (sb.length() > 0) sb.append(", ");
            sb.append(k).append('=').append(show(v));
        }
        return sb.toString();
    }

    private static String show(Object v) {
        if (v instanceof AnnotationNode n) return "@At(" + values(n) + ")";
        if (v instanceof List<?> list) return list.stream().map(KoperMixinKrzykacz::show).toList().toString();
        return String.valueOf(v);
    }

    private static String reason(ClassNode target, MethodNode original) {
        if (original == null) return "Its injection point matched nothing.";
        String desc = describe(original);
        java.util.regex.Matcher mm = java.util.regex.Pattern.compile("method=\\[([^\\]]*)]").matcher(desc);
        if (mm.find()) {
            for (String t : mm.group(1).split(",\\s*")) {
                String name = t.contains("(") ? t.substring(0, t.indexOf('(')) : t;
                String d = t.contains("(") ? t.substring(t.indexOf('(')) : null;
                boolean declared = target.methods.stream().anyMatch(x -> x.name.equals(name) && (d == null || x.desc.equals(d)));
                if (!declared) return "Reason: " + target.name + " does not DECLARE '" + t + "' (renamed, parameters changed, "
                    + "or only inherited from a superclass; a mixin can only hook methods the class itself declares).";
            }
        }
        return "Reason: the method is there, but the injection point inside it (the call/field/constant in @At) "
            + "no longer occurs there (Minecraft moved or changed that code).";
    }

    // called once the game is up: optional audit, then one line saying how bad it is
    public static void summary() {
        if (Boolean.getBoolean("koperlib.mixinAudit")) {
            try { MixinEnvironment.getCurrentEnvironment().audit(); }
            catch (Throwable t) { LOG.error("[koperlib mixin] audit failed", t); }
        }
        if (AUDIT.pendingTargets() != 0) LOG.error("[koperlib mixin] {} target classes have not reached final verification", AUDIT.pendingTargets());
        if (DEAD.get() == 0 && AUDIT.pendingTargets() == 0) LOG.info("[koperlib mixin] all {} applied koperlib mixins took effect", APPLIED.size());
        else LOG.error("[koperlib mixin] {} koperlib mixin handler(s) DID NOT TAKE EFFECT: {}", DEAD.get(), DEAD_LIST);
    }

    public static int deadCount() { return DEAD.get(); }
    public static List<String> dead() { return List.copyOf(DEAD_LIST); }
}

package com.koper.koper_lib.api;

import com.koper.koper_lib.KoperLib;

// Public, stable entry point for OTHER mods — import this, not the internals.
// Everything koperlib exposes (geo models/animations, geo entities, koper-blocks, armor, events,
// bone control, fullpack control) hangs off here. Phase 7 fills out the sub-facades; this is the anchor
// so the rest of the codebase + downstream mods target a single stable surface.
@KoperApi.Level(KoperApi.Tier.STABLE)
public final class KoperApi {

    private KoperApi() {}

    /// Semver of the Lua and Java scripting API (apiver). Must match the native engine's
    /// `api::API_VERSION`; the loader logs an error when they disagree.
    public static final String API_VERSION = "1.0.0";
    /// Pack format generation this KoperLib reads natively. K1 = KoperLib 0.x, K2 = 1.x, K3 = 2.x.
    public static final String K_FORMAT = "K1";

    /// koperlib version (x.y.z — x=release, y=beta/bugfix, z=alpha)
    public static String version() {
        return KoperLib.VERSION;
    }

    public static String apiVersion() {
        return API_VERSION;
    }

    public enum Tier { STABLE, EXPERIMENTAL }

    /// Stability of a public Java type or member. STABLE keeps its signature and meaning for the
    /// whole apiver major. Anything under api/ without this annotation is EXPERIMENTAL.
    @java.lang.annotation.Retention(java.lang.annotation.RetentionPolicy.RUNTIME)
    @java.lang.annotation.Target({java.lang.annotation.ElementType.TYPE, java.lang.annotation.ElementType.METHOD,
        java.lang.annotation.ElementType.FIELD, java.lang.annotation.ElementType.CONSTRUCTOR})
    @java.lang.annotation.Documented
    public @interface Level {
        Tier value();
        String since() default API_VERSION;
    }

    // Phase 7 — to be added (delegating to existing systems, internals hidden):
    //   models()    — register/query geo models + animations
    //   entities()  — spawn/animate geo entities, drive states
    //   blocks()    — register/place/animate koper-blocks
    //   armor()     — register geo armor
    //   events()    — hook Fabric + koperlib events (also exposed to Lua)
    //   bones()     — drive bone transforms (setBone, smooth helpers)
    //   fullpacks() — load/reload/enable fullpacks
}

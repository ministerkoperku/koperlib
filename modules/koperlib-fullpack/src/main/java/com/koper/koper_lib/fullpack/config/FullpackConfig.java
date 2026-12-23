package com.koper.koper_lib.fullpack.config;

import com.koper.koper_lib.api.core.KoperConfigFile;

/** Settings owned by the Fullpack content and scripting engine. */
public final class FullpackConfig {
    private static final KoperConfigFile<FullpackConfig> FILE = new KoperConfigFile<>(
        "fullpack", FullpackConfig.class, FullpackConfig::new);
    private static FullpackConfig instance;

    public int scriptTimeoutMs = 5000;
    // heap cap per pack lua vm. 0 = unlimited, which lets one bad pack take the server's ram
    public int scriptMemoryMb = 64;
    public boolean autoReloadScripts = false;
    // lets a noapiver pack that asks for "sandbox": false run Lua with files and os access.
    // needed on the server to run it and on every client that joins such a server
    public boolean trustFullpacks = false;
    // a joining client without this server's Fullpacks may download them, after a warning (never packs
    // with Java, packs outside the Lua sandbox or packs that come with a mod). over this size: manual only
    public boolean serveFullpacks = true;
    public int maxServedPackMb = 64;
    public float globalDamageMultiplier = 1.0f;
    public float globalHealthMultiplier = 1.0f;
    public boolean disableCustomMobs = false;
    // the creative sub-tab panel's dark look, flipped by its moon button
    public boolean creativePanelDark = false;

    public static FullpackConfig get() {
        if (instance == null) load();
        return instance;
    }

    public static void load() { instance = FILE.load(); }
    public static void save() { FILE.save(get()); }
}

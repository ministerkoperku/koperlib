package com.koper.koper_lib.core;

import com.koper.koper_lib.config.KoperLibConfig;
import org.slf4j.Logger;

// one line per item, block, gui, model or graph: the log shows them only in KoperLib's debug mode
// (debugMode in core.json), otherwise they go to debug.log. a normal start stays readable
public final class KoperLog {
    private KoperLog() {}

    public static void detail(Logger log, String format, Object... args) {
        boolean debug;
        try { debug = KoperLibConfig.get().debugMode; } catch (Throwable t) { debug = false; }
        if (debug) log.info(format, args);
        else log.debug(format, args);
    }
}

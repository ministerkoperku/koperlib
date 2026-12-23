package com.koper.koper_lib.api.core;

/**
 * A mount that poses whoever rides it: a player animation (.kodel model and clip) drawn while seated.
 * Empty model or clip leaves the vanilla riding pose. A held item's own animation still wins.
 */
public interface KoperRiderPose {
    String koperRiderModel();

    String koperRiderClip();
}

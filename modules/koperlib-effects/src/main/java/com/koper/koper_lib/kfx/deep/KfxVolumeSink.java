package com.koper.koper_lib.kfx.deep;

// Takes the volumes an effect shows this frame. The values are copied, so one object can be reused.
@FunctionalInterface
public interface KfxVolumeSink {
    void add(KfxVolume volume);
}

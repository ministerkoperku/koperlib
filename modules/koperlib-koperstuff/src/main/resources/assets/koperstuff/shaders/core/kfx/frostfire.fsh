#version 330
#extension GL_ARB_separate_shader_objects : require

#include <koper_lib:kfx_volume.glsl>

// cold fire: thin sheets instead of a body, with ice glitter in it. params.x is how thick a sheet is
Matter matter(KfxVolume v, vec3 p, float h, int detail) {
    if (h < 0.0 || h > 1.1) return NOTHING;
    float t = kfxTime(v);
    float a = h * 4.0 - t * 1.4;
    p.xz = mat2(cos(a), -sin(a), sin(a), cos(a)) * p.xz;
    float r = length(p.xz), width = mix(0.85, 0.15, h);
    float inside = smoothstep(0.0, 0.35, width - r) * smoothstep(0.0, 0.08, h) * smoothstep(1.1, 0.6, h);
    if (inside <= 0.0) return NOTHING;
    vec3 q = vec3(p.x * 1.6, p.y * 0.9 - t * 2.0, p.z * 1.6) + kfxSeed(v);
    float n = fbm(q + vec3(noise(q), 0.0, noise(q + 9.0)) * kfxTurbulence(v), 4);
    float sheet = pow(1.0 - abs(2.0 * n - 1.0), 2.0 / max(v.params.x, 0.05));
    float spark = smoothstep(0.93, 1.0, noise(p * 14.0 - vec3(0.0, t * 9.0, 0.0)));
    float light = sheet * 2.2 + spark * 5.0 + 0.12;
    return Matter(sheet * inside * v.look.y * 0.5, 0.0,
        mix(v.color.rgb, v.hot.rgb, clamp(sheet * (1.0 - h) + spark, 0.0, 1.0)) * light * inside * v.hot.w, vec3(0.0));
}

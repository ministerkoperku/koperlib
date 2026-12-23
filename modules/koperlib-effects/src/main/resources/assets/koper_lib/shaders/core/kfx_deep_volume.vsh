#version 330
#extension GL_ARB_separate_shader_objects : require

#include <minecraft:projection.glsl>
#include <koper_lib:kfx_deep.glsl>

// a world position at depth d is (rayA + d * rayB).xyz / (rayA + d * rayB).w
layout(location = 0) out vec4 rayA;
layout(location = 1) flat out vec4 rayB;
layout(location = 2) flat out int volume;

void main() {
    volume = gl_VertexIndex / 6;
    KfxVolume v = Volumes[volume];
    mat4 viewProj = ProjMat * ViewRot;

    // the screen rectangle around the box. a corner behind the eye has no place on screen, take it all then
    vec2 lo = vec2(1.0), hi = vec2(-1.0);
    for (int i = 0; i < 8; i++) {
        vec3 corner = mix(v.boxMin.xyz, v.boxMax.xyz, vec3(i & 1, (i >> 1) & 1, (i >> 2) & 1));
        vec4 clip = viewProj * vec4(corner, 1.0);
        if (clip.w < 0.05) {
            lo = vec2(-1.0);
            hi = vec2(1.0);
            break;
        }
        lo = min(lo, clip.xy / clip.w);
        hi = max(hi, clip.xy / clip.w);
    }
    lo = clamp(lo, vec2(-1.0), vec2(1.0));
    hi = clamp(hi, vec2(-1.0), vec2(1.0));

    const vec2 QUAD[6] = vec2[](vec2(0, 0), vec2(1, 0), vec2(1, 1), vec2(0, 0), vec2(1, 1), vec2(0, 1));
    vec2 ndc = mix(lo, hi, QUAD[gl_VertexIndex % 6]);
    mat4 inv = inverse(viewProj);
    rayA = inv * vec4(ndc, 0.0, 1.0);
    rayB = inv[2];
    gl_Position = vec4(ndc, 0.5, 1.0);
}

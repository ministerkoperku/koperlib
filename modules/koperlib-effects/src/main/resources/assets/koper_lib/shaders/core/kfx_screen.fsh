#version 330
#extension GL_ARB_separate_shader_objects : require

#include <koper_lib:kfx_deep.glsl>

uniform sampler2D SceneColor;

layout(location = 0) in vec2 texCoord;
layout(location = 0) out vec4 fragColor;

void main() {
    vec2 out_ = texCoord - Center.xy;
    vec3 c = vec3(0.0);
    float split = Screen.y * 0.016;
    int taps = Screen.z > 0.003 ? 14 : 1;
    float jitter = fract(52.9829189 * fract(dot(floor(gl_FragCoord.xy), vec2(0.06711056, 0.00583715))));
    for (int i = 0; i < taps; i++) {
        float back = taps == 1 ? 0.0 : (float(i) + jitter) / float(taps) * Screen.z * 0.35;
        vec2 at = Center.xy + out_ * (1.0 - back);
        c.r += textureLod(SceneColor, clamp(at + out_ * split, 0.0, 1.0), 0.0).r;
        c.g += textureLod(SceneColor, clamp(at, 0.0, 1.0), 0.0).g;
        c.b += textureLod(SceneColor, clamp(at - out_ * split, 0.0, 1.0), 0.0).b;
    }
    c /= float(taps);
    if (Screen.x > 0.01) {
        // ink on paper: hard black and white, thrown from the hit along speed lines
        float angle = atan(out_.y, out_.x), lines = fract(sin(floor(angle * 46.0) * 91.7) * 4375.5);
        float light = max(c.r, max(c.g, c.b)) + (lines - 0.72) * smoothstep(0.12, 0.9, length(out_)) * 0.55;
        float ink = smoothstep(0.40, 0.46, light);
        c = vec3(Screen.x > 0.5 ? 1.0 - ink : ink);
    }
    fragColor = vec4(mix(c, Flash.rgb, Flash.w), 1.0);
}

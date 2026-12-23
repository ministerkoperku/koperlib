#version 330
#extension GL_ARB_separate_shader_objects : require

uniform sampler2D SceneDepth;
uniform sampler2D NoiseTex;
uniform sampler2D Sprite;

layout(location = 0) in vec2 uv;
layout(location = 1) in vec4 color;
layout(location = 2) flat in vec4 look;
layout(location = 3) in float away;
layout(location = 0) out vec4 fragColor;

void main() {
    float scene = texelFetch(SceneDepth, ivec2(gl_FragCoord.xy), 0).r;
    // reversed z. the hair of slack keeps a crack lying on the floor from fighting it
    if (gl_FragCoord.z * 1.002 < scene) discard;
    vec4 t = textureLod(Sprite, uv, 0.0);
    float a = t.a * color.a;
    if (look.z > 0.0) {
        float n = textureLod(NoiseTex, uv * 0.045 + 0.31, 0.0).r * 0.65 + textureLod(NoiseTex, uv * 0.11, 0.0).r * 0.35;
        a *= smoothstep(look.z * 1.15 - 0.15, look.z * 1.15, n);
    }
    if (look.w > 0.0 && scene > 0.0) a *= clamp((away * gl_FragCoord.z / scene - away) / 0.45, 0.0, 1.0);
    if (a < 0.002) discard;
    fragColor = vec4(t.rgb * color.rgb * look.y * a, a * (1.0 - look.x));
}

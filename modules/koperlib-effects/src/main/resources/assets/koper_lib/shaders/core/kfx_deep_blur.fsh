#version 330
#extension GL_ARB_separate_shader_objects : require

uniform sampler2D InSampler;
#ifdef SHRINK
uniform sampler2D Sprites;
#endif

layout(location = 0) in vec2 texCoord;
layout(location = 0) out vec4 fragColor;

#ifdef SHRINK
// 4x4 box from four bilinear taps, with a cap so a single white texel cannot flicker the whole glow
void main() {
    vec2 px = 1.0 / vec2(textureSize(InSampler, 0));
    vec3 c = min(textureLod(InSampler, texCoord + px * vec2(-1, -1), 0.0).rgb, vec3(6.0))
           + min(textureLod(InSampler, texCoord + px * vec2( 1, -1), 0.0).rgb, vec3(6.0))
           + min(textureLod(InSampler, texCoord + px * vec2(-1,  1), 0.0).rgb, vec3(6.0))
           + min(textureLod(InSampler, texCoord + px * vec2( 1,  1), 0.0).rgb, vec3(6.0));
    // quads are drawn at full size, sixteen taps so a thin bolt does not drop out between them
    vec2 cell = 1.0 / vec2(textureSize(InSampler, 0)) * 4.0;
    vec3 s = vec3(0.0);
    for (int i = 0; i < 16; i++) {
        vec3 q = textureLod(Sprites, texCoord + (vec2(i & 3, i >> 2) - 1.5) * 0.25 * cell, 0.0).rgb;
        s += min(max(q - 0.25, 0.0), vec3(8.0));
    }
    fragColor = vec4(c * 0.25 + s * 0.0625, 1.0);
}
#else
void main() {
    vec2 px = vec2(BLUR_X, BLUR_Y) / vec2(textureSize(InSampler, 0));
    vec3 c = textureLod(InSampler, texCoord, 0.0).rgb * 0.1964;
    c += (textureLod(InSampler, texCoord + px * 1.4118, 0.0).rgb + textureLod(InSampler, texCoord - px * 1.4118, 0.0).rgb) * 0.2969;
    c += (textureLod(InSampler, texCoord + px * 3.2941, 0.0).rgb + textureLod(InSampler, texCoord - px * 3.2941, 0.0).rgb) * 0.0945;
    c += (textureLod(InSampler, texCoord + px * 5.1765, 0.0).rgb + textureLod(InSampler, texCoord - px * 5.1765, 0.0).rgb) * 0.0104;
    fragColor = vec4(c, 1.0);
}
#endif

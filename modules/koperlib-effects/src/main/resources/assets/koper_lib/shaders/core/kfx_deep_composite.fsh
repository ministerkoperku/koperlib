#version 330
#extension GL_ARB_separate_shader_objects : require

#include <koper_lib:kfx_deep.glsl>

uniform sampler2D SceneColor;
uniform sampler2D SceneDepth;
uniform sampler2D VolumeColor;
uniform sampler2D VolumeBend;
uniform sampler2D VolumeBloom;
uniform sampler2D Sprites;

layout(location = 0) in vec2 texCoord;
layout(location = 1) in vec4 rayA;
layout(location = 2) flat in vec4 rayB;
layout(location = 0) out vec4 fragColor;

// reversed z, so 1/depth grows with distance and its ratio is a relative distance
float distanceOf(float depth) { return 1.0 / max(depth, 1.0e-6); }

void main() {
    ivec2 full = textureSize(SceneDepth, 0), small = textureSize(VolumeColor, 0);
    float depth = texelFetch(SceneDepth, ivec2(gl_FragCoord.xy), 0).r;
    float here = distanceOf(depth);

    // a small tent around the pixel: it hides the march jitter, and the depth weight keeps smoke off the edges in front of it
    vec2 at = gl_FragCoord.xy / Info.y - 0.5;
    ivec2 corner = ivec2(floor(at));
    vec4 volume = vec4(0.0);
    vec2 bend = vec2(0.0);
    float total = 0.0;
    for (int y = -1; y <= 2; y++) for (int x = -1; x <= 2; x++) {
        ivec2 c = clamp(corner + ivec2(x, y), ivec2(0), small - 1);
        vec2 away = abs(vec2(corner + ivec2(x, y)) - at);
        float w = max(0.0, 1.5 - away.x) * max(0.0, 1.5 - away.y);
        float there = distanceOf(texelFetch(SceneDepth, min(ivec2((vec2(c) + 0.5) * Info.y), full - 1), 0).r);
        w *= 1.0 / (1.0e-3 + abs(there - here) / min(there, here));
        volume += texelFetch(VolumeColor, c, 0) * w;
        bend += texelFetch(VolumeBend, c, 0).rg * w;
        total += w;
    }
    volume /= total;
    bend /= total;

    vec2 uv = texCoord + bend;
    // a bent ray must not pick up something standing in front of the effect
    if (dot(bend, bend) > 0.0) {
        float other = distanceOf(textureLod(SceneDepth, clamp(uv, 0.0, 1.0), 0.0).r);
        if (other < here * 0.5 || any(lessThan(uv, vec2(0.0))) || any(greaterThan(uv, vec2(1.0)))) uv = texCoord;
    }
    vec3 scene = textureLod(SceneColor, uv, 0.0).rgb;

    // fire lights the blocks and mobs around it
    if (depth > 0.0) {
        vec4 worldH = rayA + depth * rayB;
        vec3 world = worldH.xyz / worldH.w;
        vec3 n = cross(dFdx(world), dFdy(world));
        n = dot(n, n) > 0.0 ? normalize(n) : vec3(0.0);
        n = dot(n, world) > 0.0 ? -n : n;
        vec3 light = vec3(0.0);
        for (int i = 0; i < int(Info.x); i++) {
            vec4 l = Volumes[i].light;
            if (l.w <= 0.0) continue;
            vec3 to = Volumes[i].base.xyz + Volumes[i].axis.xyz * Volumes[i].axis.w * 0.4 - world;
            float d = length(to), fall = clamp(1.0 - d / l.w, 0.0, 1.0);
            light += l.rgb * fall * fall * (0.35 + 0.65 * max(dot(n, to / max(d, 1.0e-3)), 0.0));
        }
        // the lift lets a black night wall show something, the product keeps the texture in it
        scene += (scene * 1.8 + 0.035) * light * (1.0 - scene * 0.75);
    }

    vec4 sprite = texelFetch(Sprites, ivec2(gl_FragCoord.xy), 0);
    float open = 1.0 - clamp(sprite.a, 0.0, 1.0);
    vec3 glow = volume.rgb * open + sprite.rgb + textureLod(VolumeBloom, texCoord, 0.0).rgb * Info.z;
    vec3 shown = scene * open * (1.0 - clamp(volume.a, 0.0, 1.0));
    // screen the light in through a film curve: bright flame rolls off to yellow and white, it never clips flat
    fragColor = vec4(1.0 - (1.0 - clamp(shown, 0.0, 1.0)) * exp(-glow), 1.0);
}

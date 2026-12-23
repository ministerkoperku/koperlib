#ifndef KFX_DEEP_GLSL
#define KFX_DEEP_GLSL

#define KFX_MAX_VOLUMES 80

// mirrors KfxDeepRenderer.upload, field for field
struct KfxVolume {
    vec4 base;    // camera relative foot of the volume, w = built-in kind, -1 for a custom shader
    vec4 axis;    // unit axis, w = length
    vec4 shape;   // radius, seconds alive, life 0..1, seed
    vec4 color;   // rgb, w = fade
    vec4 hot;     // rgb, w = emission strength
    vec4 look;    // turbulence, density, speed, refraction
    vec4 ambient; // light around the volume, w = how much sun or moon reaches it
    vec4 light;   // light cast on the world, w = reach in blocks
    vec4 boxMin;  // xyz, w = variant
    vec4 boxMax;  // xyz, w = 1 for a round volume, 0 for a column
    vec4 params;  // free numbers for a custom shader
};

layout(std140) uniform KfxDeep {
    mat4 ViewRot;
    vec4 Sun;     // direction to the sun or the moon, w = marching steps
    vec4 Info;    // volume count, screen texels per volume texel, bloom, unused
    vec4 Flash;   // rgb, w = amount
    vec4 Screen;  // hit frame, split colours, zoom blur, unused
    vec4 Center;  // screen uv the blur runs away from
    KfxVolume Volumes[KFX_MAX_VOLUMES];
};

#endif

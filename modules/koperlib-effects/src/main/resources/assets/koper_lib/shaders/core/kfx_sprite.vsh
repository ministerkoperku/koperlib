#version 330
#extension GL_ARB_separate_shader_objects : require

#include <minecraft:projection.glsl>
#include <koper_lib:kfx_deep.glsl>

layout(location = 0) in vec3 Position;
layout(location = 1) in vec2 UV0;
layout(location = 2) in vec4 Color;
layout(location = 3) in ivec2 UV2; // packed by KfxStage.look

layout(location = 0) out vec2 uv;
layout(location = 1) out vec4 color;
layout(location = 2) flat out vec4 look; // emission, brightness, erode, soft
layout(location = 3) out float away;

void main() {
    gl_Position = ProjMat * (ViewRot * vec4(Position, 1.0));
    uv = UV0;
    color = Color;
    look = vec4(float(UV2.x & 127) / 127.0, float((UV2.x >> 7) & 255) / 8.0, float(UV2.y & 127) / 127.0, float((UV2.y >> 7) & 1));
    away = gl_Position.w;
}

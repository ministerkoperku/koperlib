#version 330
#extension GL_ARB_separate_shader_objects : require

#include <minecraft:projection.glsl>
#include <koper_lib:kfx_deep.glsl>

layout(location = 0) out vec2 texCoord;
layout(location = 1) out vec4 rayA;
layout(location = 2) flat out vec4 rayB;

void main() {
    texCoord = vec2((gl_VertexIndex << 1) & 2, gl_VertexIndex & 2);
    vec2 ndc = texCoord * 2.0 - 1.0;
    mat4 inv = inverse(ProjMat * ViewRot);
    rayA = inv * vec4(ndc, 0.0, 1.0);
    rayB = inv[2];
    gl_Position = vec4(ndc, 0.0, 1.0);
}

#ifndef KFX_VOLUME_GLSL
#define KFX_VOLUME_GLSL

// The marching half of a KFX volume shader. A fragment shader includes this one file and writes matter():
// what fills the volume at a point. Depth, light, shadowing, glow and heat haze happen here.
//
//   #version 330
//   #extension GL_ARB_separate_shader_objects : require
//   #include <koper_lib:kfx_volume.glsl>
//   Matter matter(KfxVolume v, vec3 p, float h, int detail) { ... }

#include <minecraft:projection.glsl>
#include <koper_lib:kfx_deep.glsl>

uniform sampler2D SceneDepth;
uniform sampler2D NoiseTex;

layout(location = 0) in vec4 rayA;
layout(location = 1) flat in vec4 rayB;
layout(location = 2) flat in int volume;

layout(location = 0) out vec4 outColor; // light toward the eye, w = coverage
layout(location = 1) out vec4 outBend;  // screen uv offset of whatever is behind

struct Matter {
    float density; // how fast it hides what is behind, per radius of travel
    float heat;    // 0..1, only drives the haze
    vec3 glow;     // light it gives off, per radius of travel
    vec3 albedo;   // colour it scatters sun, sky and block light with; black takes no light and costs no shadow taps
};

struct Ray {
    vec3 from, dir;   // camera relative, in blocks
    float near, far;  // the part inside the volume's box and in front of the scene
    float jitter;     // 0..1, different per pixel, hides the steps
    vec2 uv;
};

const Matter NOTHING = Matter(0.0, 0.0, vec3(0.0), vec3(0.0));

// p: position in radii with y along the axis, h: 0 at the foot and 1 at the tip of a column.
// detail: octaves worth spending here, lower for shadow taps
Matter matter(KfxVolume v, vec3 p, float h, int detail);
#ifdef KFX_TRACE
// takes a whole ray instead: write outColor and outBend and return true, or return false to march
bool trace(KfxVolume v, Ray ray);
#endif

float kfxTime(KfxVolume v) { return v.shape.y * v.look.z; }
float kfxLife(KfxVolume v) { return v.shape.z; }
float kfxSeed(KfxVolume v) { return v.shape.w; }
float kfxTurbulence(KfxVolume v) { return v.look.x; }

// red holds a slice and green the slice above it, so one tap is a full trilinear lookup
float noise(vec3 p) {
    vec3 i = floor(p), f = p - i;
    f = f * f * (3.0 - 2.0 * f);
    vec2 s = textureLod(NoiseTex, (i.xy + vec2(37.0, 239.0) * i.z + f.xy + 0.5) / 256.0, 0.0).rg;
    return mix(s.r, s.g, f.z);
}

const mat3 KFX_TURN = mat3(0.00, 0.80, 0.60, -0.80, 0.36, -0.48, -0.60, -0.48, 0.64);

float fbm(vec3 p, int octaves) {
    float sum = 0.0, amp = 0.5, total = 0.0;
    for (int i = 0; i < octaves; i++) {
        sum += amp * noise(p);
        total += amp;
        amp *= 0.5;
        p = KFX_TURN * p * 2.03;
    }
    // summed noise huddles around the middle, stretch it back to a usable 0..1
    return clamp((sum / total - 0.5) * 1.7 + 0.5, 0.0, 1.0);
}

// dark ember, flame, white core
vec3 flame(float heat, vec3 color, vec3 hot) {
    vec3 c = mix(color * vec3(0.60, 0.20, 0.10), color, smoothstep(0.05, 0.45, heat));
    c = mix(c, hot, smoothstep(0.55, 1.0, heat));
    return c * (0.25 + 2.6 * heat * heat);
}

vec2 toUv(vec3 p) {
    vec4 clip = ProjMat * (ViewRot * vec4(p, 1.0));
    return clip.xy / max(clip.w, 1.0e-3) * 0.5 + 0.5;
}

// uv offset for a ray that leaves in another direction. the bend only makes sense while it stays on screen
vec2 bendTo(vec3 from, vec3 dir, float reach, vec2 uv) {
    vec3 p = from + dir * reach;
    if ((ProjMat * (ViewRot * vec4(p, 1.0))).w < 0.05) return vec2(0.0);
    return clamp(toUv(p) - uv, vec2(-0.45), vec2(0.45));
}

void main() {
    KfxVolume v = Volumes[volume];
    ivec2 full = textureSize(SceneDepth, 0);
    vec2 uv = gl_FragCoord.xy * Info.y / vec2(full);
    float depth = texelFetch(SceneDepth, min(ivec2(gl_FragCoord.xy * Info.y), full - 1), 0).r;

    // reversed z: 1 is the near plane, 0 the far one
    vec4 nearH = rayA + rayB, sceneH = rayA + max(depth, 1.0e-6) * rayB;
    vec3 ro = nearH.xyz / nearH.w, scene = sceneH.xyz / sceneH.w;
    float far = length(scene - ro);
    vec3 rd = (scene - ro) / max(far, 1.0e-5);
    if (depth <= 0.0) far = 1.0e6;

    vec3 safe = mix(rd, vec3(1.0e-5), lessThan(abs(rd), vec3(1.0e-5)));
    vec3 a = (v.boxMin.xyz - ro) / safe, b = (v.boxMax.xyz - ro) / safe;
    vec3 lo = min(a, b), hi = max(a, b);
    float t0 = max(max(lo.x, max(lo.y, lo.z)), 0.0);
    float t1 = min(min(hi.x, min(hi.y, hi.z)), far);
    if (t1 <= t0) discard;
    float jitter = fract(52.9829189 * fract(dot(floor(gl_FragCoord.xy), vec2(0.06711056, 0.00583715))));

#ifdef KFX_TRACE
    if (trace(v, Ray(ro, rd, t0, t1, jitter, uv))) return;
#endif

    float R = v.shape.x;
    vec3 up = v.axis.xyz;
    vec3 side = normalize(abs(up.y) < 0.99 ? cross(up, vec3(0, 1, 0)) : cross(up, vec3(0, 0, 1)));
    mat3 toLocal = transpose(mat3(side, up, cross(side, up)));
    float len = max(v.axis.w / R, 1.0e-3);
    vec3 origin = toLocal * (ro - v.base.xyz) / R, dir = toLocal * rd, sun = toLocal * Sun.xyz;

    float start = t0 / R, end = t1 / R, ds = max((end - start) / Sun.w, 0.012);
    float s = start + ds * jitter;
    vec3 sum = vec3(0.0);
    float through = 1.0, heat = 0.0;
    for (int i = 0; i < 96 && s < end; i++) {
        vec3 l = origin + dir * s;
        Matter m = matter(v, l, l.y / len, 5);
        if (m.density > 0.001 || m.heat > 0.001 || dot(m.glow, m.glow) > 0.0) {
            // thins out toward the ground and walls instead of ending in a hard line
            float soft = clamp((end - s) / 0.12, 0.0, 1.0);
            float keep = exp(-m.density * ds * soft);
            vec3 light = m.glow * ds * soft;
            if (dot(m.albedo, m.albedo) > 0.0) {
                float shade = 0.0;
                for (int k = 1; k <= 3; k++) {
                    vec3 q = l + sun * 0.11 * float(k * k);
                    shade += matter(v, q, q.y / len, 2).density * 0.11 * float(2 * k - 1);
                }
                // light that scatters more than once keeps the dark side from going black
                float direct = 0.75 * exp(-shade) + 0.25 * exp(-shade * 0.25);
                light += m.albedo * (v.ambient.rgb + v.ambient.w * direct) * (1.0 - keep);
            }
            sum += through * light;
            through *= keep;
            heat += m.heat * ds;
            if (through < 0.015) { through = 0.0; break; }
        }
        s += ds;
    }

    float fade = v.color.a;
    outColor = vec4(sum * fade, (1.0 - through) * fade);
    outBend = vec4(0.0);
    if (v.look.w > 0.0) {
        // hot air above and around the flame, not only inside it
        vec3 mid = origin + dir * 0.5 * (start + end);
        float h = mid.y / len;
        bool ball = v.boxMax.w > 0.5;
        float around = ball ? smoothstep(1.0, 0.4, length(mid))
            : smoothstep(1.25, 0.2, length(mid.xz)) * smoothstep(-0.1, 0.15, h) * smoothstep(1.2, 0.7, h);
        vec3 q = vec3(mid.x * 3.0, mid.y * 2.2 - kfxTime(v) * 4.0, mid.z * 3.0) + v.shape.w;
        vec2 wave = vec2(noise(q), noise(q + 57.3)) - 0.5;
        outBend.xy = wave * (around + 0.6 * min(heat, 1.0)) * v.look.w * fade * 0.10 * R / (max(1.0, 0.5 * (t0 + t1)) + R);
    }
}

#endif

#version 330
#extension GL_ARB_separate_shader_objects : require

#define KFX_TRACE
#include <koper_lib:kfx_volume.glsl>

const int FIRE = 0, SMOKE = 1, EXPLOSION = 2, JET = 3, PLASMA = 4, SHOCKWAVE = 5, SINGULARITY = 6;

Matter fireAt(KfxVolume v, vec3 l, float h) {
    Matter m = NOTHING;
    if (h < -0.08 || h > 1.15) return m;
    float t = kfxTime(v), turb = v.look.x, up = clamp(h, 0.0, 1.2);
    // slow sway of the whole column, more toward the tip
    vec2 sway = vec2(noise(vec3(l.y * 0.45 - t * 1.1, v.shape.w, t * 0.3)),
                     noise(vec3(v.shape.w, l.y * 0.45 - t * 1.1, t * 0.3 + 9.0))) - 0.5;
    l.xz += sway * up * 0.8 * turb;
    float r = length(l.xz);
    float width = mix(0.82, 0.10, pow(up, 0.8)) * smoothstep(-0.08, 0.12, h);
    if (r > width + 0.7) return m;
    // tall cells rising fast, pushed sideways by slower big ones: licks instead of clouds
    vec3 q = vec3(l.x * 1.9, l.y * 0.80 - t * 2.9, l.z * 1.9) + v.shape.w;
    vec3 warp = vec3(noise(q * 0.8), 0.0, noise(q * 0.8 + 31.7)) - vec3(0.5, 0.0, 0.5);
    float n = fbm(q + warp * 1.8 * turb, 4);
    // the edge is eaten away harder the higher it gets, that is what tears tongues off the tip
    float body = width - r + (n - 0.44) * turb * (0.45 + 1.05 * up);
    float d = smoothstep(0.0, 0.30, body) * (1.0 - smoothstep(0.80, 1.15, h));
    if (d <= 0.0) return m;
    float lick = fbm(q * vec3(1.7, 1.1, 1.7) + warp * 2.0 + 13.0, 3);
    m.heat = clamp(smoothstep(0.0, 0.85, body) * 0.75 + (lick - 0.42) * 0.85 + 0.30 * (1.0 - up) - 0.18, 0.0, 1.0);
    m.glow = flame(m.heat, v.color.rgb, v.hot.rgb) * d * (0.30 + 1.1 * lick * lick) * v.hot.w * 1.75;
    m.density = d * v.look.y * 0.55;
    return m;
}

Matter jetAt(KfxVolume v, vec3 l, float h) {
    Matter m = NOTHING;
    if (h < 0.0 || h > 1.05) return m;
    float t = kfxTime(v), turb = v.look.x;
    float width = mix(0.42, 1.0, sqrt(h));
    float r = length(l.xz) / width;
    if (r > 1.6) return m;
    vec3 q = vec3(l.x * 2.1, l.y * 0.55 - t * 9.0, l.z * 2.1) + v.shape.w;
    float n = fbm(q, 4);
    float d = smoothstep(0.0, 0.5, 1.0 - r + (n - 0.5) * turb * (0.25 + 1.3 * h));
    d *= pow(clamp(1.0 - h, 0.0, 1.0), 0.8);
    if (d <= 0.0) return m;
    float core = smoothstep(0.75, 0.0, r) * (1.0 - smoothstep(0.05, 0.60, h));
    // standing shock cells of an over pressured nozzle
    if (v.boxMin.w > 0.5) {
        float cell = 0.5 + 0.5 * cos(l.y * 3.4);
        core *= 0.25 + 1.3 * pow(cell, 4.0) * smoothstep(0.55, 0.0, r);
    }
    m.heat = clamp(d * 0.45 * (0.5 + n) + core * 0.75, 0.0, 1.0);
    m.glow = flame(m.heat, v.color.rgb, v.hot.rgb) * d * (0.4 + 0.9 * n) * v.hot.w * 1.25;
    m.density = d * v.look.y * 0.30;
    return m;
}

Matter smokeAt(KfxVolume v, vec3 l, float h, int detail) {
    Matter m = NOTHING;
    if (h < -0.1 || h > 1.12) return m;
    float t = kfxTime(v), up = clamp(h, 0.0, 1.0);
    vec2 sway = vec2(noise(vec3(l.y * 0.3 - t * 0.5, v.shape.w, 1.0)),
                     noise(vec3(v.shape.w, l.y * 0.3 - t * 0.5, 7.0))) - 0.5;
    l.xz -= sway * up * 1.4 * v.look.x;
    float width = mix(0.38, 1.05, pow(up, 0.65));
    float r = length(l.xz);
    if (r > width + 0.7) return m;
    vec3 q = vec3(l.x * 1.35, l.y * 1.15 - t * 1.1, l.z * 1.35) + v.shape.w;
    float n = fbm(q, detail);
    float d = smoothstep(0.02, 0.40, width - r + (n - 0.55) * 1.25 * v.look.x);
    d *= smoothstep(-0.1, 0.06, h) * (1.0 - smoothstep(0.50, 1.12, h));
    m.density = d * v.look.y * mix(3.6, 1.7, up);
    m.albedo = v.color.rgb;
    // lit from below by whatever burns there
    float under = exp(-up * 5.5);
    m.heat = under * d;
    m.glow = v.hot.rgb * v.hot.w * under * d * 0.8;
    return m;
}

Matter blastAt(KfxVolume v, vec3 l, int detail) {
    Matter m = NOTHING;
    float life = kfxLife(v), turb = v.look.x;
    float grow = 1.0 - pow(1.0 - clamp(life * 1.25, 0.0, 1.0), 5.0);
    // hot gas rolls upward and leaves a stem behind
    vec3 c = l - vec3(0.0, 0.95 * life * life + 0.25 * grow, 0.0);
    float size = 0.18 + 0.64 * grow;
    float ball = size - length(c * vec3(1.0, 1.0 + 0.45 * life, 1.0));
    float stem = 0.22 * grow - length(l.xz);
    float solid = c.y < 0.0 && l.y > -0.1 ? max(ball, stem * smoothstep(0.15, 0.5, life) - 0.4 * (1.0 - smoothstep(0.15, 0.5, life))) : ball;
    if (solid < -0.42) return m;
    vec3 q = c / max(size, 0.2) * 1.9 + vec3(0.0, -kfxTime(v) * 0.55, 0.0) + v.shape.w;
    float n = fbm(q, detail);
    // round heads with sharp creases between them
    float billow = 1.0 - abs(2.0 * fbm(q * 1.3 + 5.0, detail) - 1.0);
    float bulge = (n - 0.5) * 0.45 + (0.55 - billow) * 0.22;
    // late in life the noise eats the cloud from its thin parts instead of fading it out flat
    float d = smoothstep(0.0, 0.14, solid + bulge * turb * size - 0.30 * smoothstep(0.45, 1.0, life));
    d *= 1.0 - smoothstep(0.72, 1.0, life);
    if (d <= 0.0) return m;
    float cool = smoothstep(0.02, 0.62, life);
    m.heat = clamp(1.05 - 1.45 * cool + (billow - 0.60) * 1.9 * (0.55 + cool) * (1.0 - 0.7 * smoothstep(0.35, 0.7, life)), 0.0, 1.0);
    // white only in the flash itself. after that a thick ball of soot shows its orange skin
    float flash = 1.0 - smoothstep(0.02, 0.16, life);
    vec3 skin = mix(v.color.rgb * vec3(0.55, 0.16, 0.06), v.color.rgb, m.heat);
    skin = mix(skin, v.hot.rgb, max(flash, 0.28 * smoothstep(0.80, 1.0, m.heat)));
    m.glow = skin * m.heat * m.heat * d * v.hot.w * mix(7.0, 26.0, flash);
    m.density = d * v.look.y * 7.0;
    m.albedo = vec3(0.26, 0.235, 0.215);
    return m;
}

Matter plasmaAt(KfxVolume v, vec3 l) {
    Matter m = NOTHING;
    float r = length(l);
    if (r > 1.05) return m;
    float t = v.shape.y * v.look.z;
    // inner layers turn faster, so the filaments wind up
    float a = t * 0.9 + (1.0 - r) * 3.0 * v.look.x;
    l.xz = mat2(cos(a), -sin(a), sin(a), cos(a)) * l.xz;
    vec3 q = l * 2.3 + vec3(0.0, t * 0.35, 0.0) + v.shape.w;
    vec3 w = vec3(noise(q + t * 0.3), noise(q + 17.1), noise(q + 43.7 - t * 0.2)) - 0.5;
    float ridge = 1.0 - 0.6 * abs(2.0 * fbm(q + w * 1.7 * v.look.x, 3) - 1.0);
    float thread = pow(ridge, 14.0) * smoothstep(1.0, 0.75, r);
    float core = exp(-r * r * 26.0);
    float rim = smoothstep(0.80, 0.97, r) * smoothstep(1.03, 0.97, r);
    m.heat = clamp(thread * 0.8 + core, 0.0, 1.0);
    m.glow = (mix(v.color.rgb, v.hot.rgb, m.heat) * (thread * 5.0 + core * 9.0)
        + v.color.rgb * (rim * 0.55 + 0.10 * (1.0 - r))) * v.hot.w;
    m.density = (thread * 0.6 + core * 2.0 + rim * 0.10) * v.look.y;
    return m;
}

Matter matter(KfxVolume v, vec3 p, float h, int detail) {
    int kind = int(v.base.w + 0.5);
    if (kind == FIRE) return fireAt(v, p, h);
    if (kind == JET) return jetAt(v, p, h);
    if (kind == SMOKE) return smokeAt(v, p, h, detail);
    if (kind == EXPLOSION) return blastAt(v, p, detail);
    return plasmaAt(v, p);
}

void shockwave(KfxVolume v, vec3 ro, vec3 rd, float far, vec2 uv) {
    float R = v.shape.x;
    vec3 oc = ro - v.base.xyz;
    float b = dot(oc, rd), c = dot(oc, oc) - R * R, disc = b * b - c;
    if (disc <= 0.0) discard;
    float root = sqrt(disc), t = -b - root;
    if (t < 0.0) t = -b + root;
    if (t < 0.0 || t > far) discard;
    vec3 n = (oc + rd * t) / R;
    // seen edge on the shell is thick, face on it is not there
    float rim = pow(1.0 - abs(dot(n, rd)), 3.5);
    float soft = clamp((far - t) / (0.12 * R), 0.0, 1.0);
    float a = rim * soft * v.color.a;
    outBend = vec4(bendTo(ro + rd * t, normalize(rd - n * a * v.look.w * 0.35), 24.0, uv), 0.0, 0.0);
    outColor = vec4(v.color.rgb * a * v.hot.w * 0.35, a * 0.04);
}

// marches a ray that gravity really bends, and hands the leftover bend to the background
void singularity(KfxVolume v, vec3 ro, vec3 rd, float t0, float t1, float jitter, vec2 uv) {
    float R = v.shape.x, horizon = 0.17;
    vec3 p = (ro + rd * t0 - v.base.xyz) / R, d = rd;
    vec3 up = v.axis.xyz;
    float time = v.shape.y * v.look.z, travel = 0.0, limit = (t1 - t0) / R;
    vec3 sum = vec3(0.0);
    float through = 1.0;
    vec3 side = normalize(abs(up.y) < 0.9 ? cross(up, vec3(0, 1, 0)) : cross(up, vec3(1, 0, 0)));
    vec3 front = cross(up, side);
    const int STEPS = 72;
    for (int i = 0; i < STEPS && travel < limit && through > 0.01; i++) {
        float r = length(p);
        if (r < horizon) { through = 0.0; break; }
        float ds = clamp(r * 0.10, 0.012, 0.07);
        if (i == 0) ds *= jitter;
        d = normalize(d - p / (r * r * r) * ds * 0.105 * v.look.w * smoothstep(1.0, 0.75, r));
        vec3 next = p + d * ds;
        float y0 = dot(p, up), y1 = dot(next, up);
        float x = length(p - up * y0);
        if (x > 0.26 && x < 0.86) {
            float thick = 0.012 + 0.03 * x;
            float near = y0 * y1 < 0.0 ? 0.0 : min(abs(y0), abs(y1));
            float slab = exp(-near * near / (thick * thick));
            float ang = atan(dot(p, side), dot(p, front));
            float spin = time * 0.55 / pow(x, 1.5);
            vec2 at = vec2(cos(ang + spin), sin(ang + spin)) * x;
            float n = fbm(vec3(at * 5.0, x * 14.0) + v.shape.w, 3);
            float band = smoothstep(0.26, 0.31, x) * smoothstep(0.86, 0.45, x) * smoothstep(0.25, 0.75, n);
            // the side turning toward the eye is brighter
            vec3 flow = normalize(cross(up, p));
            float beam = pow(1.0 + 0.55 * dot(flow, -d), 3.0);
            float a = slab * band * ds * 26.0;
            sum += through * mix(v.color.rgb, v.hot.rgb, smoothstep(0.55, 0.28, x)) * a * beam * v.hot.w * 2.2;
            through *= exp(-a * 0.8 * v.look.y);
        }
        p = next;
        travel += ds;
    }
    float fade = v.color.a;
    outColor = vec4(sum * fade, (1.0 - through) * fade);
    outBend = vec4(through > 0.01 ? bendTo(p * R + v.base.xyz, normalize(mix(rd, d, fade)), 30.0, uv) : vec2(0.0), 0.0, 0.0);
}

bool trace(KfxVolume v, Ray ray) {
    int kind = int(v.base.w + 0.5);
    if (kind == SHOCKWAVE) shockwave(v, ray.from, ray.dir, ray.far, ray.uv);
    else if (kind == SINGULARITY) singularity(v, ray.from, ray.dir, ray.near, ray.far, ray.jitter, ray.uv);
    else return false;
    return true;
}

// Selector 10 is an opt-in robot policy, never a class written into GreenMarine's capture.
// Sample the untinted albedo so biome/instance tint cannot change metal into glass.
fn kenderSurface(r: f32, g: f32, b: f32, surface: f32, roughness: f32) -> vec2<f32> {
    if (surface > 9.5 && surface < 10.5) {
        if (b - r > 0.12 && g - r > 0.06 && b > g * 0.85) {
            return vec2<f32>(5.0, 0.06);
        }
        return vec2<f32>(2.0, clamp(roughness, 0.12, 0.35));
    }
    return vec2<f32>(surface, roughness);
}

fn kenderBodyRoughness(roughness: f32) -> f32 {
    if (roughness < 0.0) { return -roughness - 1.0; }
    return roughness;
}

// Negative pushed roughness marks a bound addon map. Class0 leaves the model fallback intact.
fn kenderProperties(r: f32, g: f32, b: f32, surface: f32, roughness: f32,
                    mapR: f32, mapG: f32, mapB: f32, mapA: f32) -> vec4<f32> {
    if (roughness < 0.0 && mapA > 0.5 / 255.0) {
        return vec4<f32>(round(mapA * 255.0), clamp(mapR, 0.0, 1.0), clamp(mapG, 0.0, 1.0), clamp(mapB, 0.0, 1.0));
    }
    return vec4<f32>(kenderSurface(r,g,b,surface,kenderBodyRoughness(roughness)).x,
                     kenderSurface(r,g,b,surface,kenderBodyRoughness(roughness)).y, 1.0, 0.0);
}

// Emissive glass is a display beneath a dark cover; keep neutral artwork brighter than its substrate.
fn kenderDisplayLevel(r: f32, g: f32, b: f32, surface: f32, emission: f32) -> f32 {
    if (surface > 4.5 && surface < 5.5 && emission > 0.0) {
        return 0.12 + 0.88 * clamp((min(r, min(g, b)) - 0.55) / 0.33, 0.0, 1.0);
    }
    return 1.0;
}

fn kenderDielectricF0(surface: f32, emission: f32) -> f32 {
    if (surface > 4.5 && surface < 5.5 && emission > 0.0) { return 0.16; }
    return 0.04;
}

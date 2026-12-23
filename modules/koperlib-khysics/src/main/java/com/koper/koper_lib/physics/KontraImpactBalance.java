package com.koper.koper_lib.physics;

final class KontraImpactBalance {
    private KontraImpactBalance() {}

    record RagdollTime(int minTicks, int maxTicks) {}

    static float damage(double speed, float minimum, float coefficient) {
        return (float) Math.max(0, (speed - minimum) * coefficient * .25);
    }

    static RagdollTime ragdoll(double speed, float minimum, int blastLevels) {
        float protection = Math.clamp(blastLevels, 0, 16) / 16f;
        double threshold = minimum + (Math.max(64, minimum) - minimum) * protection;
        if (speed < threshold) return new RagdollTime(0, 0);
        if (protection == 1f) return new RagdollTime(4, 8);
        return new RagdollTime(Math.max(1, Math.round((float) Math.min(100, 20 + speed * 2) * (1 - protection))), 0);
    }
}

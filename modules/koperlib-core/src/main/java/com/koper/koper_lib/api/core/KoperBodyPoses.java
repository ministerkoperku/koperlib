package com.koper.koper_lib.api.core;

// where a physics body stands, for modules that cannot see khysics (KFX anchors riding a body).
// x, y, z, then the rotation quaternion qx, qy, qz, qw; null when the body is unknown on that side.
// the client answers with the pose the body is drawn at this frame, so an effect on it moves with it
public final class KoperBodyPoses {
    public interface Provider {
        float[] pose(long body);
    }

    private static volatile Provider server, client;

    private KoperBodyPoses() {}

    public static void installServer(Provider value) { server = value; }

    public static void installClient(Provider value) { client = value; }

    public static float[] server(long body) {
        Provider current = server;
        return current == null ? null : current.pose(body);
    }

    public static float[] client(long body) {
        Provider current = client;
        return current == null ? null : current.pose(body);
    }
}

package com.koper.koper_lib.kodel;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

// a face an editor left out has no uv rect and must not be drawn. a vanilla torch's glow is six flat
// cubes with one face each; drawing the rest made a solid box in the texture's top left colour
class KodelMissingFaceTest {

    private static KodelModel cube(int facesWithUv, float[] size) {
        return cube(facesWithUv, -1, size);
    }

    // only: the one face index that gets a uv rect, -1 for the first facesWithUv faces
    private static KodelModel cube(int facesWithUv, int only, float[] size) {
        KodelModel.KodelCube cube = new KodelModel.KodelCube();
        System.arraycopy(size, 0, cube.size, 0, 3);
        for (int f = 0; f < 6; f++) {
            cube.faces[f] = new KodelModel.KodelFace();
            if (only >= 0 ? f == only : f < facesWithUv) {
                cube.faces[f].uw = 2f;
                cube.faces[f].vh = 2f;
            }
        }
        KodelModel.KodelBone bone = new KodelModel.KodelBone();
        bone.name = "root";
        bone.parent = -1;
        bone.cubes.add(cube);
        KodelModel model = new KodelModel();
        model.texWidth = 16;
        model.texHeight = 16;
        model.bones.add(bone);
        return model;
    }

    private static int vertices(KodelModel model) {
        return KodelModelRender.bakeSkinned(model).length / KodelModelRender.SKIN_STRIDE;
    }

    @Test
    void aFullCubeDrawsSixFaces() {
        assertEquals(6 * 4, vertices(cube(6, new float[] {2, 2, 2})));
    }

    @Test
    void aFlatCubeWithOneFaceDrawsOneFace() {
        // face 2 is the top, the face a cube flat in y really has
        assertEquals(4, vertices(cube(1, 2, new float[] {3, 0, 3})));
    }

    // its sides along the flat axis have no area in Blockbench; drawn with the cube's anti-fighting
    // thickness they were dark lines along every flat plane (owner 2026-11-20)
    @Test
    void aFlatCubeDrawsOnlyItsTwoFlatFaces() {
        assertEquals(2 * 4, vertices(cube(6, new float[] {3, 0, 3})));
        assertEquals(0, vertices(cube(1, 0, new float[] {3, 0, 3})));
    }

    @Test
    void aCubeWithNoUvDrawsNothing() {
        assertEquals(0, vertices(cube(0, new float[] {2, 2, 2})));
    }
}

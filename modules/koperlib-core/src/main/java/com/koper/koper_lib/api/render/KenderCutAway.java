package com.koper.koper_lib.api.render;

import net.fabricmc.api.EnvType;
import net.fabricmc.api.Environment;
import net.minecraft.client.Minecraft;

// a box of the world drawn as if it were empty: chunk meshes see air there and bodies skip the blocks whose
// centre falls inside. an editor's cut view uses it to look into a build. one box at a time, client only
@Environment(EnvType.CLIENT)
public final class KenderCutAway {

	// min x y z, max x y z in world blocks (max exclusive), null: nothing is cut
	private static volatile int[] box;

	private KenderCutAway() {}

	public static void set(int minX, int minY, int minZ, int maxX, int maxY, int maxZ) {
		int[] next = maxX > minX && maxY > minY && maxZ > minZ ? new int[]{minX, minY, minZ, maxX, maxY, maxZ} : null;
		int[] old = box;
		if (java.util.Arrays.equals(old, next)) return;
		box = next;
		remesh(old);
		remesh(next);
	}

	public static void clear() {
		int[] old = box;
		if (old == null) return;
		box = null;
		remesh(old);
	}

	public static boolean active() { return box != null; }

	public static boolean hidesBlock(int x, int y, int z) {
		int[] b = box;
		return b != null && x >= b[0] && y >= b[1] && z >= b[2] && x < b[3] && y < b[4] && z < b[5];
	}

	public static boolean hides(double x, double y, double z) {
		int[] b = box;
		return b != null && x >= b[0] && y >= b[1] && z >= b[2] && x < b[3] && y < b[4] && z < b[5];
	}

	// the extractor marks one block round it too: the faces of the blocks round the box were culled against it
	private static void remesh(int[] b) {
		if (b == null) return;
		var mc = Minecraft.getInstance();
		if (mc.levelExtractor == null) return;
		mc.levelExtractor.setBlocksDirty(b[0], b[1], b[2], b[3] - 1, b[4] - 1, b[5] - 1);
	}
}

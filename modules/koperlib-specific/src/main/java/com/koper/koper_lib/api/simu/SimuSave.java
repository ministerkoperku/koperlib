package com.koper.koper_lib.api.simu;

import com.koper.koper_lib.api.simu.core.SimuKeyedNetwork;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.resources.Identifier;
import net.minecraft.world.level.saveddata.SavedData;
import net.minecraft.world.level.saveddata.SavedDataType;

/**
 * One network's amounts in the level's data folder. Holds the tag it was loaded from until a network
 * adopts it, then writes the live network's amounts on every save. See {@link KoperSimu#persist}.
 */
final class SimuSave extends SavedData {
    private CompoundTag loaded;
    private SimuKeyedNetwork<SimuKey> live;

    private SimuSave() { this(new CompoundTag()); }
    SimuSave(CompoundTag loaded) { this.loaded = loaded; }

    static SavedDataType<SimuSave> type(Identifier network) {
        // one file per network. slashes would mean folders the storage may not make, so flatten them
        Identifier file = Identifier.fromNamespaceAndPath(network.getNamespace(), "simu_" + network.getPath().replace('/', '_'));
        @SuppressWarnings("DataFlowIssue")
        SavedDataType<SimuSave> type = new SavedDataType<>(file, SimuSave::new,
                CompoundTag.CODEC.xmap(SimuSave::new, SimuSave::write), null);
        return type;
    }

    /** Hands the saved amounts to the network (live nodes now, the rest when they are put) and saves it from now on. */
    void adopt(SimuKeyedNetwork<SimuKey> network) {
        if (live == network) return;
        live = network;
        if (loaded != null) network.restore(SimuNbt.read(loaded));
        loaded = null;
    }

    CompoundTag write() {
        return live != null ? SimuNbt.write(live.amounts()) : loaded == null ? new CompoundTag() : loaded;
    }
}

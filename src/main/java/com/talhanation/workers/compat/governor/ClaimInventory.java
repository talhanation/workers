package com.talhanation.workers.compat.governor;

import com.talhanation.recruits.governor.GovernorManager;
import com.talhanation.recruits.world.RecruitsClaim;
import com.talhanation.workers.entities.AbstractWorkerEntity;
import com.talhanation.workers.entities.workarea.AbstractWorkAreaEntity;
import com.talhanation.workers.entities.workarea.BuildArea;
import com.talhanation.workers.entities.workarea.StorageArea;
import com.talhanation.workers.world.WorkAreaIndex;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import it.unimi.dsi.fastutil.longs.LongSet;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.Container;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.ChunkPos;

import java.util.*;

/**
 * What the owner has in the claim: work areas, workers and the items in the storages.
 * Collected once per daily check, never kept.
 */
public final class ClaimInventory {

    public final ServerLevel level;
    public final RecruitsClaim claim;
    public final UUID owner;
    private final LongSet chunks = new LongOpenHashSet();
    public final List<AbstractWorkAreaEntity> areas = new ArrayList<>();
    public final List<AbstractWorkerEntity> workers = new ArrayList<>();
    /** Workers without owner in the claim that can be hired (e.g. wandering workers), the Governor hires them too. */
    public final List<AbstractWorkerEntity> freeWorkers = new ArrayList<>();
    public final List<StorageArea> storages = new ArrayList<>();
    /** Items in all storages of the owner in the claim. */
    public final Map<Item, Integer> stock = new HashMap<>();
    /** Slots of all chests of the storages, and the empty ones of them. */
    public int slots;
    public int freeSlots;

    private ClaimInventory(ServerLevel level, RecruitsClaim claim, UUID owner) {
        this.level = level;
        this.claim = claim;
        this.owner = owner;
        for (ChunkPos chunk : claim.getClaimedChunks()) chunks.add(chunk.toLong());
    }

    public static ClaimInventory collect(ServerLevel level, RecruitsClaim claim, UUID owner) {
        ClaimInventory inv = new ClaimInventory(level, claim, owner);

        for (AbstractWorkAreaEntity area : WorkAreaIndex.get(level).inChunks(AbstractWorkAreaEntity.class, claim.getClaimedChunks())) {
            if (area.isAlive() && owner.equals(area.getPlayerUUID())) inv.areas.add(area);
        }

        // the owner's workers in the claim, and the workers of the Governor that stand a little outside of it
        for (AbstractWorkerEntity worker : level.getEntitiesOfClass(AbstractWorkerEntity.class, GovernorManager.getClaimBox(level, claim, 64),
                w -> w.isAlive() && w.isOwned() && owner.equals(w.getOwnerUUID()))) {
            if (inv.contains(worker.blockPosition()) || GovernorWorkers.isGovernorWorker(worker, claim.getUUID())) inv.workers.add(worker);
        }
        for (AbstractWorkerEntity worker : level.getEntitiesOfClass(AbstractWorkerEntity.class, GovernorManager.getClaimBox(level, claim, 0),
                w -> w.isAlive() && !w.isOwned() && w.canBeHired())) {
            if (inv.contains(worker.blockPosition())) inv.freeWorkers.add(worker);
        }

        // the same chest can belong to two storage areas, count it once
        Set<Container> counted = Collections.newSetFromMap(new IdentityHashMap<>());
        for (StorageArea storage : inv.areas(StorageArea.class)) {
            inv.storages.add(storage);
            storage.scanStorageBlocks();
            for (Container container : storage.storageMap.values()) {
                if (!counted.add(container)) continue;
                inv.slots += container.getContainerSize();
                for (int i = 0; i < container.getContainerSize(); i++) {
                    ItemStack stack = container.getItem(i);
                    if (!stack.isEmpty()) inv.stock.merge(stack.getItem(), stack.getCount(), Integer::sum);
                    else inv.freeSlots++;
                }
            }
        }
        return inv;
    }

    public boolean contains(BlockPos pos) {
        return chunks.contains(ChunkPos.asLong(pos.getX() >> 4, pos.getZ() >> 4));
    }

    public boolean containsChunk(int chunkX, int chunkZ) {
        return chunks.contains(ChunkPos.asLong(chunkX, chunkZ));
    }

    public <T extends AbstractWorkAreaEntity> List<T> areas(Class<T> type) {
        List<T> list = new ArrayList<>();
        for (AbstractWorkAreaEntity area : areas) if (type.isInstance(area)) list.add(type.cast(area));
        return list;
    }

    public <T extends AbstractWorkerEntity> List<T> workers(Class<T> type) {
        List<T> list = new ArrayList<>();
        for (AbstractWorkerEntity worker : workers) if (type.isInstance(worker)) list.add(type.cast(worker));
        return list;
    }

    public int count(Item item) {
        return stock.getOrDefault(item, 0);
    }

    /** Build areas of the Governor of this claim that are not finished yet. */
    public List<BuildArea> governorBuilds() {
        List<BuildArea> list = new ArrayList<>();
        for (BuildArea area : areas(BuildArea.class)) {
            if (claim.getUUID().equals(area.governorClaim) && !area.isDone()) list.add(area);
        }
        return list;
    }

    /** Position the Governor plans around: the first storage, else the claim center. */
    public BlockPos anchor() {
        if (!storages.isEmpty()) return storages.get(0).getOnPos();
        ChunkPos center = claim.getCenter() != null ? claim.getCenter() : claim.getClaimedChunks().get(0);
        return new BlockPos(center.getMiddleBlockX(), level.getSeaLevel(), center.getMiddleBlockZ());
    }
}

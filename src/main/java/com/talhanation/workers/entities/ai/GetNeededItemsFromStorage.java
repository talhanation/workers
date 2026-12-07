package com.talhanation.workers.entities.ai;

import com.talhanation.workers.entities.AbstractWorkerEntity;
import com.talhanation.workers.entities.workarea.StorageArea;
import com.talhanation.workers.world.NeededItem;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.world.Container;
import net.minecraft.world.SimpleContainer;
import net.minecraft.world.item.ItemStack;

import java.util.*;

public class GetNeededItemsFromStorage extends AbstractChestGoal {
    int timer;
    public State state;
    public boolean errorMessageDone;
    private int retryTime;
    /** The storages looked through on this trip, by name, for the message when none had the items. */
    private final List<String> checked = new ArrayList<>();
    /** 0 = not looked yet, 1 = the storages set for his job, 2 = all other storages of the owner. */
    private int pass;
    /** A storage was in range at all (else the message is "no storage", not "none has it"). */
    private boolean anyStorage;
    /** Last "not in the storages" message and when, so the same text is not repeated every trip. */
    private String lastMissingText = "";
    private long lastMissingTime = Long.MIN_VALUE / 2;
    private static final long MISSING_REPEAT = 6000L;
    public GetNeededItemsFromStorage(AbstractWorkerEntity worker) {
        super(worker);
        setFlags(EnumSet.of(Flag.LOOK));
    }

    @Override
    public boolean canUse() {
        // hungry with an upkeep: the upkeep goes first
        return !worker.needsToGetFood() && !worker.needsToDeposit() && worker.needsToGetItems() && super.canUse();
    }

    @Override
    public void start() {
        super.start();
        errorMessageDone = false;
        retryTime = 0;
        // every trip looks through all storages again: the player may have filled them since the last one
        visited.clear();
        storageAreaStack.clear();
        checked.clear();
        pass = 0;
        anyStorage = false;
        setState(State.SELECT_STORAGE);
    }

    public void tick(){
        if(this.worker.getCommandSenderWorld().isClientSide()) return;

        switch (state){
            case SELECT_STORAGE -> {
                errorMessageDone = false;

                if (storageAreaStack.isEmpty()) {
                    if (pass >= 2) {
                        // all storages looked through, none had it: only now the player is told
                        setState(anyStorage ? State.ERROR_NOT_IN_ANY_STORAGE : State.ERROR_NO_STORAGE_FOUND);
                        return;
                    }
                    // first the storages of his job, then any other storage of the owner
                    pass++;
                    scanAvailableStorageAreas(false, pass == 2);
                    if (!storageAreaStack.isEmpty()) anyStorage = true;
                    // looked into without walking: he only walks to storages that have something he needs
                    storageAreaStack.removeIf(area -> {
                        if (hasNeededItem(area)) return false;
                        this.visited.add(area.getUUID());
                        checked.add(area.getName().getString());
                        return true;
                    });
                    return;
                }

                this.storageArea = storageAreaStack.pop();

                setState(State.MOVE_TO_STORAGE);
            }

            case MOVE_TO_STORAGE -> {
                if(moveToPosition(storageArea.getOnPos())) return;

                setState(State.SCAN_STORAGE);
            }

            case SCAN_STORAGE -> {
                storageArea.scanStorageBlocks();
                blockPosStack = new Stack<>();

                if(storageArea.storageMap.isEmpty()){
                    if(storageArea != null) this.visited.add(storageArea.getUUID());
                    setState(State.ERROR_STORAGE_NO_CONTAINERS);
                    return;
                }

                // Pre-scan: only target chests that actually contain a needed item,
                // so the worker walks straight to the right chest instead of opening every chest in the storage area.
                for(Map.Entry<BlockPos, Container> entry : storageArea.storageMap.entrySet()){
                    if(containerHasNeededItem(entry.getValue())){
                        this.blockPosStack.push(entry.getKey());
                    }
                }

                if(blockPosStack.isEmpty()) {
                    if(storageArea != null) this.visited.add(storageArea.getUUID());
                    setState(State.ERROR_ITEM_NOT_IN_STORAGE);
                    return;
                }

                setState(State.SELECT_CHEST);
            }

            case SELECT_CHEST -> {
                if(blockPosStack.isEmpty()){
                    if(storageArea != null) this.visited.add(storageArea.getUUID());
                    setState(State.ERROR_ITEM_NOT_IN_STORAGE);
                    return;
                }
                else{
                    blockPosStack.sort(Comparator.comparing(pos -> pos.getCenter().distanceToSqr(worker.position())));
                    blockPosStack.sort(Comparator.reverseOrder());

                    chestPos = blockPosStack.pop();
                }

                setState(State.MOVE_TO_CHEST);
            }

            case MOVE_TO_CHEST -> {
                if(moveToPosition(chestPos)) return;

                setState(State.CHECK_CHEST);
            }

            case CHECK_CHEST -> {
                container = getContainer(chestPos);
                if(container == null){
                    if(!blockPosStack.isEmpty()) chestPos = blockPosStack.pop();

                    setState(State.SELECT_CHEST);
                    return;
                }

                setState(State.OPEN_CHEST);
            }

            case OPEN_CHEST -> {
                worker.getLookControl().setLookAt(chestPos.getCenter());
                this.interactChest(container, true);
                if(timer++ < 20){
                    return;
                }
                timer = 0;

                setState(State.TAKE_NEEDED_ITEMS);
            }

            case TAKE_NEEDED_ITEMS -> {
                worker.getLookControl().setLookAt(chestPos.getCenter());

                if(takeNeededItems()){
                    setState(State.CLOSE_CHEST_DONE);
                }
                else{
                    setState(State.CLOSE_CHEST_NOT_DONE);
                }
            }

            case CLOSE_CHEST_DONE -> {
                worker.getLookControl().setLookAt(chestPos.getCenter());
                this.interactChest(container, false);

                if(timer++ < 20){
                    return;
                }
                timer = 0;

                setState(State.DONE);
            }

            case CLOSE_CHEST_NOT_DONE -> {
                worker.getLookControl().setLookAt(chestPos.getCenter());
                this.interactChest(container, false);

                if(timer++ < 20){
                    return;
                }
                timer = 0;

                if(!worker.hasFreeInvSlot()){
                    setState(State.ERROR_OWN_INVENTORY_FULL);
                    return;
                }

                setState(State.SELECT_CHEST);
            }

            case DONE -> {
                worker.neededItems.clear();
                worker.lastStorage = this.storageArea.getUUID();
            }

            case ERROR_NO_STORAGE_FOUND -> {
                // there is no storage in range at all (not: the storages do not have it)
                if(!errorMessageDone) {
                    if(hasReportedNeeds()) worker.notifyOwner(Component.translatableWithFallback("chat.workers.text.noStorageForItems",
                            "%s: There is no storage nearby, I need: %s", worker.getName().getString(), itemNames()));
                    worker.neededItems.removeIf(neededItem -> neededItem.silent);

                    worker.neededItems.removeIf(neededItem -> neededItem.required);
                    errorMessageDone = true;
                }

                if(++retryTime >= 20*60){
                    retryTime = 0;
                    this.start();
                }
            }

            case ERROR_ITEM_NOT_IN_STORAGE -> {
                // this storage does not have it: on to the next one, the message comes once all were looked through
                if(storageArea != null) checked.add(storageArea.getName().getString());
                setState(State.SELECT_STORAGE);
            }

            case ERROR_NOT_IN_ANY_STORAGE -> {
                if(!errorMessageDone){
                    errorMessageDone = true;
                    if(hasReportedNeeds()) notifyMissing(Component.translatableWithFallback("chat.workers.text.itemsNotInStorage",
                            "%s: I looked in %s, none of them has: %s", worker.getName().getString(), String.join(", ", checked), itemNames()));
                }
                // the work goal asks again later, then the storages are looked through again
                worker.neededItems.clear();
            }

            case ERROR_STORAGE_NO_CONTAINERS -> {
                if(!errorMessageDone){
                    if(storageArea != null) worker.notifyOwner(Component.literal(worker.getName().getString() + ": Storage [" + storageArea.getName().getString() + "] has no containers!"));
                    errorMessageDone = true;
                }

                setState(State.SELECT_STORAGE);
            }

            case ERROR_OWN_INVENTORY_FULL -> {
                // no message: he empties his bag into the storage (the deposit goal takes over, canUse is false
                // now) and then fetches the rest
                worker.forcedDeposit = true;
            }
        }
    }

    /** The needed items as text: "1x Iron Pickaxe, 8x Bone Meal". */
    private String itemNames() {
        List<String> names = new ArrayList<>();
        for (NeededItem needed : worker.neededItems) {
            if (!needed.silent) names.add(needed.toString());
        }
        return String.join(", ", names);
    }

    /** Silent needs (bone meal) are only taken along when a storage has them, the player is not told. */
    private boolean hasReportedNeeds() {
        for (NeededItem needed : worker.neededItems) {
            if (!needed.silent) return true;
        }
        return false;
    }

    /**
     * Sends the message even when the worker already spoke today (the player has to know why he waits),
     * but the same text only every {@link #MISSING_REPEAT} ticks.
     */
    private void notifyMissing(Component message) {
        long time = worker.getCommandSenderWorld().getGameTime();
        String text = message.getString();
        if (text.equals(lastMissingText) && time - lastMissingTime < MISSING_REPEAT) return;
        lastMissingText = text;
        lastMissingTime = time;
        worker.notifyOwnerAlways(message);
    }

    private boolean takeNeededItems() {
        SimpleContainer inventory = worker.getInventory();

        if (container == null || container.isEmpty()) {
            return false;
        }

        List<NeededItem> neededItems = worker.neededItems;
        if (neededItems.isEmpty()) return false;

        boolean anyTaken = false;

        for (int i = 0; i < container.getContainerSize(); i++) {
            ItemStack itemInChest = container.getItem(i);
            if (itemInChest.isEmpty()) continue;

            for (int j = neededItems.size() - 1; j >= 0; j--) {
                NeededItem needed = neededItems.get(j);
                if (needed.matches(itemInChest)) {
                    int neededCount = needed.count;
                    int availableCount = itemInChest.getCount();
                    int toExtract = Math.min(neededCount, availableCount);

                    ItemStack extracted = itemInChest.split(toExtract);
                    ItemStack leftover = inventory.addItem(extracted);

                    if (!leftover.isEmpty()) {
                        itemInChest.grow(toExtract);
                        return false;
                    }


                    NeededItem.applyToNeededItems(extracted, neededItems);
                    anyTaken = true;

                    if (itemInChest.isEmpty()) {
                        break;
                    }
                }
            }
        }


        if (!anyTaken) {
            return false;
        }


        for (NeededItem needed : neededItems) {
            if (!needed.required) {
                return false;
            }
        }

        return true;
    }

    /** Does a chest of the storage hold anything he needs (looked at from afar). */
    private boolean hasNeededItem(StorageArea area) {
        area.scanStorageBlocks();
        for (Container container : area.storageMap.values()) {
            if (containerHasNeededItem(container)) return true;
        }
        return false;
    }

    private boolean containerHasNeededItem(Container container) {
        if (container == null) return false;
        List<NeededItem> neededItems = worker.neededItems;
        if (neededItems.isEmpty()) return false;
        for (int i = 0; i < container.getContainerSize(); i++) {
            ItemStack stack = container.getItem(i);
            if (stack.isEmpty()) continue;
            for (NeededItem needed : neededItems) {
                if (needed.matches(stack)) return true;
            }
        }
        return false;
    }

    public void setState(State state) {
        //if(worker.getOwner() != null) worker.getOwner().sendSystemMessage(Component.literal(state.toString()));
        this.state = state;
    }

    public enum State{
        SELECT_STORAGE,
        MOVE_TO_STORAGE,
        SCAN_STORAGE,
        SELECT_CHEST,
        MOVE_TO_CHEST,
        CHECK_CHEST,
        OPEN_CHEST,
        TAKE_NEEDED_ITEMS,
        CLOSE_CHEST_NOT_DONE,
        CLOSE_CHEST_DONE,
        DONE,
        ERROR_NO_STORAGE_FOUND,
        ERROR_ITEM_NOT_IN_STORAGE,
        ERROR_NOT_IN_ANY_STORAGE,
        ERROR_STORAGE_NO_CONTAINERS,
        ERROR_OWN_INVENTORY_FULL
    }
}

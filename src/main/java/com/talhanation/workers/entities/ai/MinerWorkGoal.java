package com.talhanation.workers.entities.ai;

import com.google.common.collect.ImmutableSet;
import com.talhanation.workers.entities.AbstractWorkerEntity;
import com.talhanation.workers.entities.MinerEntity;
import com.talhanation.workers.entities.workarea.MiningArea;
import com.talhanation.workers.world.NeededItem;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.sounds.SoundSource;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.ai.goal.Goal;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.PickaxeItem;
import net.minecraft.world.item.ShovelItem;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.material.FluidState;

import javax.annotation.Nullable;
import java.util.*;
import java.util.stream.Collectors;

public class MinerWorkGoal extends Goal {

    public MinerEntity minerEntity;
    public State state;
    public String errorMessage;
    public boolean errorMessageDone;
    public BlockPos blockPos;
    public Stack<BlockPos> stackToBreak;
    public Stack<BlockPos> stackToPlace;
    // Loop guard: detect CHECK cycles that make no mining progress (e.g. unreachable
    // blocks the scan keeps re-finding) and finish instead of switching states forever.
    private int lastBreakCount = -1;
    private int noProgressChecks = 0;
    private static final int MAX_NO_PROGRESS_CHECKS = 3;
    private static final int MINING_REACH = 10;
    private static final double MINING_REACH_SQR = MINING_REACH * MINING_REACH;
    /** Ticks without getting nearer to the target after which the miner gives the way up: walled in or built over. */
    private static final int MOVE_STUCK_TICKS = 200;
    /** Target he walks to, the nearest distance so far and the tick he last got nearer. */
    @Nullable
    private BlockPos moveTarget;
    private double moveBest;
    private int moveSince;
    /** {@link MiningArea#getAreaChanges()} of the current area when he took it. */
    private int seenAreaChanges;
    /** Levels mode: a block over his head he digs away because he stands stuck under it. */
    private BlockPos headBlock;
    private net.minecraft.world.phys.Vec3 stillPos;
    private int stillSince;

    public MinerWorkGoal(MinerEntity minerEntity) {
        this.minerEntity = minerEntity;
        setFlags(EnumSet.of(Flag.LOOK, Flag.MOVE));
    }

    @Override
    public boolean canUse() {
        return !minerEntity.needsToSleep() && minerEntity.shouldWork() && !minerEntity.needsToGetToChest() && this.isMiningAreaAvailable();
    }

    /** The next choice of a work area takes the nearest one (see {@link AbstractWorkerEntity#takeNearestAreaPick}). */
    private boolean pickNearest;

    @Override
    public void start() {
        super.start();
        if(this.minerEntity.getCommandSenderWorld().isClientSide()) return;
        if(minerEntity.getFollowState() == 0) minerEntity.setFollowState(6); //Working

        this.lastBreakCount = -1;
        this.noProgressChecks = 0;
        this.moveTarget = null;
        // a new start of the work (morning, sent to work again): the nearest work area first
        if (minerEntity.takeNearestAreaPick()) {
            if (minerEntity.currentMiningArea != null) minerEntity.currentMiningArea.setBeingWorkedOn(false);
            minerEntity.currentMiningArea = null;
            pickNearest = true;
        }
        setState(State.SELECT_WORK_AREA);
    }
    boolean workDone;
    @Override
    public void tick() {
        super.tick();
        if(this.minerEntity.getCommandSenderWorld().isClientSide()) return;
        if(state == null) return;
        if(blockPos != null) this.minerEntity.getLookControl().setLookAt(blockPos.getCenter());

        if(!isMiningAreaAvailable()) return;

        if(checkPlaceTorch()) return;

        if(this.clearHeadroom()) return;

        if(state != State.SELECT_WORK_AREA && this.minerEntity.currentMiningArea == null){
            this.blockPos = null;
            setState(State.SELECT_WORK_AREA);
            return;
        }

        // the area was moved, rotated or resized: the plan of the old box is dropped, he walks to the new one
        if(state != State.SELECT_WORK_AREA && this.minerEntity.currentMiningArea.getAreaChanges() != seenAreaChanges){
            this.seenAreaChanges = this.minerEntity.currentMiningArea.getAreaChanges();
            this.blockPos = null;
            this.moveTarget = null;
            this.lastBreakCount = -1;
            this.noProgressChecks = 0;
            setState(State.MOVE_TO_WORK_AREA);
            return;
        }

        if(minerEntity.tickCount % 20 == 0){
            if(blockPos != null && moveToPosition(blockPos, 3)) return;
        }

        if(state == State.MINING){
            if(this.mineBlocks(this.stackToBreak)) return;

            setState(State.PREPARE_MINE_WALLS);
        }

        if(state == State.MINE_WALLS){
            if(this.mineBlocks(this.stackToBreak)) return;

            setState(State.CHECK);
        }

        // levels mode: the ladder down to the current level first, then down to its floor
        if(state == State.SHAFT){
            if(this.digShaft()) return;
            this.blockPos = null;
            setState(State.DESCEND);
            return;
        }

        if(minerEntity.tickCount % 5 != 0) return;
        switch(state){
            case SELECT_WORK_AREA ->{
                if(minerEntity.currentMiningArea != null) setState(State.MOVE_TO_WORK_AREA);

                List<MiningArea> areas = getAvailableWorkAreasByPriority((ServerLevel) minerEntity.getCommandSenderWorld(), minerEntity, minerEntity.currentMiningArea);
                if (pickNearest) {
                    pickNearest = false;
                    AbstractWorkerEntity.sortNearestFree(areas, minerEntity);
                }

                if (!areas.isEmpty()) {
                    minerEntity.currentMiningArea = areas.get(0);
                }

                if(minerEntity.currentMiningArea == null) return;

                minerEntity.currentMiningArea.setBeingWorkedOn(true);
                this.minerEntity.currentMiningArea.setTime(0);
                this.seenAreaChanges = minerEntity.currentMiningArea.getAreaChanges();
                workDone = false;
                setState(State.MOVE_TO_WORK_AREA);
            }

            case MOVE_TO_WORK_AREA ->{
                this.blockPos = null;
                BlockPos areaPos = minerEntity.currentMiningArea.getOnPos();
                // walled in, built over or moved into the rock: he does not get nearer, he works from where he is
                if(!this.isStuckMovingTo(areaPos) && this.moveToPosition(areaPos, 1)) return;

                minerEntity.getNavigation().stop();
                this.moveTarget = null;
                setState(State.PREPARE_CLOSE_FLOOR);
            }

            case PREPARE_MINING -> {
                this.blockPos = null;
                MiningArea mine = this.minerEntity.currentMiningArea;
                // levels mode: a level starts only when its ladder is there, and he is on its floor
                if(mine.isLevels() && (!mine.isShaftDone(mine.getCurrentLevel()) || !mine.isOnCurrentLevel(minerEntity))){
                    setState(State.SHAFT);
                    return;
                }

                if(this.minerEntity.currentMiningArea.stackToBreak.isEmpty()){
                    this.minerEntity.currentMiningArea.scanBreakArea();
                }

                this.stackToBreak = this.minerEntity.currentMiningArea.stackToBreak;

                if(stackToBreak.isEmpty()){
                    setState(State.PREPARE_MINE_WALLS);
                    return;
                }

                minerEntity.switchMainHandItem(itemStack -> itemStack.getItem() instanceof PickaxeItem);

                boolean hasAxe = minerEntity.getMainHandItem().getItem() instanceof PickaxeItem;
                if(!hasAxe){
                    // without a pickaxe he does not dig: he waits for one, the area is not given up
                    minerEntity.addNeededItem(new NeededItem(stack -> stack.getItem() instanceof PickaxeItem, 1, true));
                    return;
                }

                boolean areaHasShovelBlocks = stackToBreak.stream().anyMatch(pos ->
                        minerEntity.getCommandSenderWorld().getBlockState(pos).is(BlockTags.MINEABLE_WITH_SHOVEL));
                boolean hasShovel = minerEntity.getInventory().hasAnyMatching(itemStack -> itemStack.getItem() instanceof ShovelItem);
                if(areaHasShovelBlocks && !hasShovel){
                    minerEntity.addNeededItem(new NeededItem(stack -> stack.getItem() instanceof ShovelItem, 1, true));
                }

                setState(State.MINING);
            }

            case PREPARE_MINE_WALLS -> {
                this.minerEntity.currentMiningArea.scanForOresOnWalls();

                this.stackToBreak = minerEntity.currentMiningArea.stackToBreak;
                if(stackToBreak.isEmpty()){
                    setState(State.CHECK);
                    return;
                }

                minerEntity.switchMainHandItem(itemStack -> itemStack.getItem() instanceof PickaxeItem);

                boolean hasAxe = minerEntity.getMainHandItem().getItem() instanceof PickaxeItem;
                if(!hasAxe){
                    minerEntity.addNeededItem(new NeededItem(stack -> stack.getItem() instanceof PickaxeItem, 1, true));
                    return;
                }
                setState(State.MINE_WALLS);
            }

            case PREPARE_CLOSE_FLOOR -> {
                if(!this.minerEntity.currentMiningArea.getCloseFloor() && !this.minerEntity.currentMiningArea.getCloseFluids()){
                    setState(State.PREPARE_MINING);
                    return;
                }

                if(minerEntity.currentMiningArea.stackToPlace.isEmpty()){
                    this.minerEntity.currentMiningArea.scanFloorArea();
                }

                this.stackToPlace = minerEntity.currentMiningArea.stackToPlace;

                if(stackToPlace.isEmpty()){
                    setState(State.PREPARE_MINING);
                    return;
                }

                setState(State.CLOSE_FLOOR);
            }

            case CLOSE_FLOOR -> {
                if(!this.minerEntity.currentMiningArea.getCloseFloor() && !this.minerEntity.currentMiningArea.getCloseFluids()){
                    setState(State.PREPARE_MINING);
                    return;
                }

                ItemStack fill = this.minerEntity.currentMiningArea.getFillItem();
                minerEntity.switchMainHandItem(itemStack -> itemStack.is(fill.getItem()));

                if(this.closeHoles(this.stackToPlace)) return;

                setState(State.PREPARE_MINING);
            }

            case DESCEND -> {
                MiningArea mine = this.minerEntity.currentMiningArea;
                BlockPos stand = mine.standPos(mine.getCurrentLevel());
                if(mine.isOnCurrentLevel(minerEntity)){
                    minerEntity.getNavigation().stop();
                    this.moveTarget = null;
                    setState(State.PREPARE_MINING);
                    return;
                }
                if(this.isStuckMovingTo(stand)){
                    // he does not get down (the ladder is broken or blocked): he says so once and tries again later
                    minerEntity.getNavigation().stop();
                    this.moveTarget = null;
                    if(!errorMessageDone){
                        errorMessageDone = true;
                        minerEntity.notifyOwner(Component.literal(minerEntity.getName().getString() + ": I can not get down the ladder of my mine."));
                    }
                    setState(State.SHAFT);
                    return;
                }
                minerEntity.getNavigation().moveTo(stand.getX() + 0.5D, stand.getY(), stand.getZ() + 0.5D, 0.8F);
            }

            case CHECK -> {
                this.minerEntity.currentMiningArea.scanBreakArea();
                this.stackToBreak = this.minerEntity.currentMiningArea.stackToBreak;

                // levels mode: the level is dug out, the next one below
                if(stackToBreak.isEmpty() && this.minerEntity.currentMiningArea.isLevels() && this.minerEntity.currentMiningArea.nextLevel()){
                    this.lastBreakCount = -1;
                    this.noProgressChecks = 0;
                    this.errorMessageDone = false;
                    setState(State.PREPARE_CLOSE_FLOOR);
                    return;
                }

                if(stackToBreak.isEmpty()){
                    setState(State.DONE);
                }
                else{
                    // Progress check: if the remaining count didn't shrink since the
                    // last CHECK, the leftover blocks are likely unreachable. Give up
                    // after a few stalls instead of cycling states forever.
                    int count = stackToBreak.size();
                    boolean hasPickaxe = minerEntity.getInventory().hasAnyMatching(itemStack -> itemStack.getItem() instanceof PickaxeItem)
                            || minerEntity.getMainHandItem().getItem() instanceof PickaxeItem;
                    // no progress without a pickaxe is no reason to give the area up
                    if(!hasPickaxe){
                        noProgressChecks = 0;
                    }
                    else if(lastBreakCount >= 0 && count >= lastBreakCount){
                        noProgressChecks++;
                    }
                    else{
                        noProgressChecks = 0;
                    }
                    lastBreakCount = count;

                    if(noProgressChecks >= MAX_NO_PROGRESS_CHECKS){
                        setState(State.DONE);
                    }
                    else{
                        setState(State.PREPARE_CLOSE_FLOOR);
                    }
                }
            }

            case DONE -> {
                this.minerEntity.currentMiningArea.setDone(true);
                if(this.minerEntity.getFollowState() == 6) this.minerEntity.setFollowState(0);//Wander
                blockPos = null;
                minerEntity.currentMiningArea = null;
                this.start();

                this.minerEntity.forcedDeposit = true;
            }

            case ERROR ->{
                if(!errorMessageDone){
                    errorMessageDone = true;
                }
            }
        }
    }

    private boolean checkPlaceTorch() {
        if(minerEntity.getCommandSenderWorld().getRawBrightness(minerEntity.getOnPos().above(), 0) <= 7){
            BlockState onPosState = minerEntity.getCommandSenderWorld().getBlockState(minerEntity.getOnPos());
            BlockState stateAbove = minerEntity.getCommandSenderWorld().getBlockState(minerEntity.getOnPos().above());
            if(stateAbove.isAir() && !onPosState.isAir()){
                // without torches he keeps working in the dark instead of standing still
                return placeTorch();
            }

        }
        return false;
    }

    /**
     * Places a torch at the miner's feet. The main hand stays as it is (the pickaxe), one torch is used.
     * @return true if a torch was placed, false if he has none (they are requested)
     */
    public boolean placeTorch(){
        if (minerEntity.getInventory().hasAnyOf(ImmutableSet.of(Items.TORCH))){
            minerEntity.getCommandSenderWorld().setBlock(minerEntity.getOnPos().above(), Blocks.TORCH.defaultBlockState(), 3);
            minerEntity.getCommandSenderWorld().playSound(null, this.minerEntity.getX(), this.minerEntity.getY(), this.minerEntity.getZ(), SoundEvents.WOOD_PLACE, SoundSource.BLOCKS, 1.0F, 1.0F);
            this.minerEntity.swing(InteractionHand.MAIN_HAND);

            for (int i = 0; i < minerEntity.getInventory().getContainerSize(); ++i) {
                ItemStack itemstack = minerEntity.getInventory().getItem(i);
                if(itemstack.is(Items.TORCH)){
                    itemstack.shrink(1);
                    break;
                }
            }
            return true;
        }
        NeededItem torch = new NeededItem(itemStack -> itemStack.is(Items.TORCH), 16, true);
        if(!minerEntity.neededItems.contains(torch)) minerEntity.addNeededItem(torch);
        return false;
    }

    /**
     * True if the miner has not got nearer to the position for {@link #MOVE_STUCK_TICKS}: the way is blocked
     * (the area was built over or moved into the rock) or the path ends short of it.
     */
    private boolean isStuckMovingTo(BlockPos pos) {
        double distance = minerEntity.position().distanceTo(pos.getCenter());
        if(!pos.equals(moveTarget)){
            this.moveTarget = pos;
            this.moveBest = distance;
            this.moveSince = minerEntity.tickCount;
            return false;
        }
        if(distance < moveBest - 0.5D){
            this.moveBest = distance;
            this.moveSince = minerEntity.tickCount;
            return false;
        }
        return minerEntity.tickCount - moveSince > MOVE_STUCK_TICKS;
    }

    // ------------------------------------------------------------------ levels mode

    /**
     * Levels mode: he wants to move but has not moved for 3 seconds and a natural block is over his head (he can
     * not jump or climb out): he digs it away. The block is dug to the end, he does nothing else meanwhile.
     * @return true while he digs such a block
     */
    private boolean clearHeadroom() {
        MiningArea mine = minerEntity.currentMiningArea;
        if (mine == null || !mine.isLevels()) {
            this.headBlock = null;
            this.stillPos = null;
            return false;
        }
        Level level = minerEntity.getCommandSenderWorld();
        if (headBlock != null) {
            BlockState state = level.getBlockState(headBlock);
            if (!mine.mayClearForHead(level, headBlock)) {
                this.headBlock = null;
                this.stillPos = null;
                return false;
            }
            minerEntity.getNavigation().stop();
            minerEntity.getLookControl().setLookAt(headBlock.getCenter());
            minerEntity.changeTool(state);
            minerEntity.mineBlock(headBlock);
            minerEntity.swing(InteractionHand.MAIN_HAND);
            return true;
        }
        if (stillPos == null || minerEntity.position().distanceToSqr(stillPos) > 0.25D) {
            this.stillPos = minerEntity.position();
            this.stillSince = minerEntity.tickCount;
            return false;
        }
        if (minerEntity.tickCount - stillSince < 60 || minerEntity.tickCount % 10 != 0) return false;
        boolean wantsToMove = minerEntity.getNavigation().isInProgress() || state == State.DESCEND
                || state == State.SHAFT || state == State.MOVE_TO_WORK_AREA;
        if (!wantsToMove) return false;
        BlockPos feet = minerEntity.blockPosition();
        for (BlockPos pos : new BlockPos[]{feet.above(), feet.above(2)}) {
            if (mine.mayClearForHead(level, pos)) {
                this.headBlock = pos.immutable();
                this.stillSince = minerEntity.tickCount;
                return true;
            }
        }
        return false;
    }

    /**
     * Digs the ladder column of the current level from the top down and puts a ladder into every cell (a block
     * behind it where the wall is open). He stays beside the column while digging, never above the hole.
     * @return true while there is still something to do
     */
    private boolean digShaft() {
        MiningArea mine = minerEntity.currentMiningArea;
        Level level = minerEntity.getCommandSenderWorld();
        Direction facing = mine.ladderFacing();
        List<BlockPos> cells = mine.shaftCells(mine.getCurrentLevel());
        int missingLadders = 0;
        for (BlockPos cell : cells) if (!level.getBlockState(cell).is(Blocks.LADDER)) missingLadders++;
        if (missingLadders == 0) return false;

        for (BlockPos cell : cells) {
            BlockState state = level.getBlockState(cell);
            if (state.is(Blocks.LADDER)) continue;

            // a new level starts only with a ladder in his bag: else he digs down and can not get up again
            ItemStack ladder = minerEntity.getMatchingItem(stack -> stack.is(Items.LADDER));
            if (ladder == null) {
                if (minerEntity.neededItems.stream().noneMatch(n -> n.matches(new ItemStack(Items.LADDER)))) {
                    minerEntity.addNeededItem(new NeededItem(stack -> stack.is(Items.LADDER), Math.max(missingLadders, 8), true));
                }
                minerEntity.getNavigation().stop();
                return true;
            }

            // never stand over the hole: a step aside on the same height
            BlockPos feet = minerEntity.blockPosition();
            if (feet.getX() == cell.getX() && feet.getZ() == cell.getZ() && feet.getY() > cell.getY()) {
                BlockPos aside = feet.relative(facing).relative(facing.getClockWise());
                minerEntity.getNavigation().moveTo(aside.getX() + 0.5D, aside.getY(), aside.getZ() + 0.5D, 0.8F);
                return true;
            }
            // too far down for his reach: he climbs down the ladders that are already there
            if (minerEntity.distanceToSqr(cell.getCenter()) > MINING_REACH_SQR) {
                BlockPos above = cell.above();
                if (this.isStuckMovingTo(above)) {
                    // he does not get there: tries again (the level waits for its ladder)
                    minerEntity.getNavigation().stop();
                    this.moveTarget = null;
                    return true;
                }
                minerEntity.getNavigation().moveTo(above.getX() + 0.5D, above.getY(), above.getZ() + 0.5D, 0.8F);
                return true;
            }
            this.blockPos = cell;
            FluidState fluid = level.getFluidState(cell);
            boolean water = fluid.is(net.minecraft.tags.FluidTags.WATER);
            boolean free = state.isAir() || water || (state.canBeReplaced() && fluid.isEmpty());

            if (!free) {
                if (!fluid.isEmpty()) {
                    // lava: closed first, then dug out
                    placeFill(cell);
                    return true;
                }
                this.minerEntity.changeTool(state);
                this.minerEntity.mineBlock(cell);
                this.minerEntity.swing(InteractionHand.MAIN_HAND);
                return true;
            }
            if (minerEntity.tickCount % 5 != 0) return true;

            // the ladder needs a wall behind it
            BlockPos wall = cell.relative(facing.getOpposite());
            if (!level.getBlockState(wall).isFaceSturdy(level, wall, facing)) {
                placeFill(wall);
                return true;
            }
            BlockState ladderState = Blocks.LADDER.defaultBlockState()
                    .setValue(net.minecraft.world.level.block.LadderBlock.FACING, facing)
                    .setValue(net.minecraft.world.level.block.LadderBlock.WATERLOGGED, water && fluid.isSource());
            level.setBlockAndUpdate(cell, ladderState);
            level.playSound(null, cell, SoundEvents.LADDER_PLACE, SoundSource.BLOCKS, 1.0F, 1.0F);
            ladder.shrink(1);
            minerEntity.swing(InteractionHand.MAIN_HAND);
            return true;
        }
        return false;
    }

    /** Puts the fill block of the area there (asks for it if he has none). */
    private void placeFill(BlockPos pos) {
        ItemStack fill = minerEntity.currentMiningArea.getFillItem();
        ItemStack stack = minerEntity.getMatchingItem(itemStack -> itemStack.is(fill.getItem()));
        if (stack == null || !(stack.getItem() instanceof BlockItem blockItem)) {
            minerEntity.addNeededItem(new NeededItem(itemStack -> itemStack.is(fill.getItem()), 16, true));
            return;
        }
        if (minerEntity.tickCount % 5 != 0) return;
        minerEntity.getCommandSenderWorld().setBlockAndUpdate(pos, blockItem.getBlock().defaultBlockState());
        minerEntity.getCommandSenderWorld().playSound(null, pos, SoundEvents.STONE_PLACE, SoundSource.BLOCKS, 1.0F, 1.0F);
        stack.shrink(1);
        minerEntity.swing(InteractionHand.MAIN_HAND);
    }

    private boolean isMiningAreaAvailable() {
        if(minerEntity.currentMiningArea == null || !minerEntity.currentMiningArea.isRemoved()) return true;
        else {
            minerEntity.currentMiningArea = null;
        }
        return false;
    }

    public void setState(State state) {
        //if(minerEntity.getOwner() != null) minerEntity.getOwner().sendSystemMessage(Component.literal(state.toString()));
        this.state = state;
    }

    int blockBreakTime;
    public boolean mineBlocks(Stack<BlockPos> positions){
        if(positions != null){
            if(blockPos == null){
                if(!positions.isEmpty()){
                    blockPos = this.getNewMiningPosition(positions);
                }
                return blockPos != null;
            }

            BlockState state = minerEntity.getCommandSenderWorld().getBlockState(blockPos);
            if(state.isAir() || minerEntity.shouldIgnoreBlock(state)){
                if(!positions.isEmpty()){
                    blockPos = this.getNewMiningPosition(positions);
                }
                else{
                    this.blockPos = null;
                    return false;
                }
                blockBreakTime = 0;
            }
            else{
                if(minerEntity.distanceToSqr(blockPos.getCenter()) > MINING_REACH_SQR){
                    // out of reach and he does not get nearer: the block is left, the next check finds it again
                    if(this.isStuckMovingTo(blockPos)){
                        minerEntity.getNavigation().stop();
                        this.moveTarget = null;
                        this.blockPos = null;
                        blockBreakTime = 0;
                        return true;
                    }
                    this.moveToPosition(blockPos, MINING_REACH);
                    return true;
                }

                this.moveTarget = null;
                // only what lies open to a free space (or right at him): never a pocket deep in the rock, where
                // nobody can get to (and so no tunnel or stairs without a way to it)
                if(minerEntity.distanceToSqr(blockPos.getCenter()) > 6.25D && !this.isReachableNow(blockPos)){
                    this.blockPos = null;
                    blockBreakTime = 0;
                    return true;
                }
                this.minerEntity.changeTool(state);

                this.minerEntity.mineBlock(blockPos);
                this.minerEntity.swing(InteractionHand.MAIN_HAND);
            }
            return true;
        }
        return false;
    }

    private BlockPos getNewMiningPosition(Stack<BlockPos> positions) {
        BlockPos newPosition;

        if(blockPos != null && positions.contains(blockPos.above())){
            newPosition = blockPos.above();
        }
        else if(blockPos != null && positions.contains(blockPos.below())){
            newPosition = blockPos.below();
        }
        else{
            if(positions.isEmpty()){
                setState(State.MOVE_TO_WORK_AREA);
                return null;
            }

            BlockPos origin = this.minerEntity.currentMiningArea.getOnPos();

            newPosition = positions.stream()
                    .filter(this::isReachableNow)
                    .min(Comparator.comparingDouble(pos -> pos.distSqr(origin)))
                    .orElse(null);

            if(newPosition == null){
                newPosition = positions.stream()
                        .min(Comparator.comparingDouble(pos -> pos.distSqr(origin)))
                        .orElse(null);
            }
        }
        positions.remove(newPosition);
        return newPosition;
    }

    private boolean isReachableNow(BlockPos pos) {
        Level level = minerEntity.getCommandSenderWorld();
        BlockPos minerPos = minerEntity.blockPosition();
        for(Direction dir : Direction.values()){
            BlockPos n = pos.relative(dir);
            if(n.equals(minerPos) || n.equals(minerPos.above())){
                return true;
            }
            BlockState ns = level.getBlockState(n);
            if(ns.isAir() || minerEntity.shouldIgnoreBlock(ns)){
                return true;
            }
        }
        return false;
    }
    public boolean closeHoles(Stack<BlockPos> positions){
        if(positions != null){
            ItemStack fill = minerEntity.currentMiningArea.getFillItem();

            ItemStack fillBlockFromInv = minerEntity.getMatchingItem(itemStack -> itemStack.is(fill.getItem()));
            if(fillBlockFromInv == null){
                minerEntity.addNeededItem(new NeededItem(itemStack -> itemStack.is(fill.getItem()), 16, true));
                // levels mode: no level without its holes closed, he waits for the fill blocks
                if (minerEntity.currentMiningArea.isLevels() && (blockPos != null || !positions.isEmpty())) return true;
                this.blockPos = null;
                return false;
            }

            if(blockPos == null){
                if(!positions.isEmpty()){
                    blockPos = positions.pop();
                }
                else{
                    return false;
                }
            }

            BlockState state = minerEntity.getCommandSenderWorld().getBlockState(blockPos);
            FluidState fluid = minerEntity.getCommandSenderWorld().getFluidState(blockPos);
            if(!state.isAir() && fluid.isEmpty()){
                if(!positions.isEmpty()){
                    blockPos = positions.pop();
                }
                else{
                    return false;
                }
            }
            else if(fillBlockFromInv.getItem() instanceof BlockItem blockItem) {
                minerEntity.getCommandSenderWorld().setBlockAndUpdate(blockPos, blockItem.getBlock().defaultBlockState());
                minerEntity.getCommandSenderWorld().playSound(null, blockPos.getX(), blockPos.getY(), blockPos.getZ(), SoundEvents.STONE_PLACE, SoundSource.BLOCKS, 1.0F, 1.0F);
                fillBlockFromInv.shrink(1);
                this.minerEntity.swing(InteractionHand.MAIN_HAND);
            }
            return true;
        }
        this.blockPos = null;
        return false;
    }
    @Override
    public boolean canContinueToUse() {
        return canUse();
    }

    @Override
    public boolean isInterruptable() {
        return true;
    }

    @Override
    public boolean requiresUpdateEveryTick() {
        return true;
    }

    public static List<MiningArea> getAvailableWorkAreasByPriority(ServerLevel level, MinerEntity minerEntity, @Nullable MiningArea currentArea) {
        List<MiningArea> list = minerEntity.findWorkAreas(MiningArea.class, AbstractWorkerEntity.WORK_AREA_RANGE);

        Map<MiningArea, Integer> priorityMap = new HashMap<>();

        for (MiningArea area : list) {
            if (area == null || area == currentArea || !area.canWorkHere(minerEntity)) continue;

            if(area.isDone()) continue;

            // part of a building that is scanned or not built yet: the miner would dig it out
            if(area.isInBuildArea()) continue;

            int priority = 0;

            boolean perfectCandidate = area.isWorkerPerfectCandidate(minerEntity);

            if (perfectCandidate) {
                priority += 10;
            } else {
                priority += 1;
            }

            if (!area.isBeingWorkedOn()) {
                priority += 3;
            }

            priority += area.time;

            //double dist = area.position().distanceToSqr(minerEntity.position());
            //priority -= dist / 10.0;

            priorityMap.put(area, priority);
        }


        List<MiningArea> sorted = new ArrayList<>(priorityMap.keySet());
        sorted.sort((a, b) -> Integer.compare(priorityMap.get(b), priorityMap.get(a)));

        return sorted;
    }



    public boolean moveToPosition(BlockPos pos, int threshold){
        if(pos == null){
            return false;
        }
        else{
            double distance = minerEntity.getHorizontalDistanceTo(pos.getCenter());
            if(distance < threshold){
                minerEntity.getNavigation().stop();
                return false;
            }
            else{

                // start() already claimed the working state; calling it here every
                // tick would override owner commands and pull the worker back to work.
                minerEntity.getNavigation().moveTo(pos.getX(), pos.getY(), pos.getZ(), 0.8F);
                minerEntity.getLookControl().setLookAt(pos.getCenter());
            }
            return true;
        }
    }

    public enum State{
        SELECT_WORK_AREA,
        MOVE_TO_WORK_AREA,
        PREPARE_MINE_WALLS,
        MINE_WALLS,
        PREPARE_CLOSE_FLOOR,
        CLOSE_FLOOR,
        PREPARE_MINING,
        MINING,
        CHECK,
        /** Levels mode: digging the ladder column of the current level and putting the ladders in. */
        SHAFT,
        /** Levels mode: climbing down the ladder to the floor of the current level. */
        DESCEND,
        DONE,
        ERROR

    }
}
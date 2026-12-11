package com.talhanation.workers.entities.workarea;

import com.talhanation.workers.client.gui.MiningAreaScreen;
import com.talhanation.workers.config.WorkersServerConfig;
import com.talhanation.workers.entities.MinerEntity;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.network.syncher.EntityDataAccessor;
import net.minecraft.network.syncher.EntityDataSerializers;
import net.minecraft.network.syncher.SynchedEntityData;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.*;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.*;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.material.FluidState;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import net.minecraftforge.api.distmarker.Dist;
import net.minecraftforge.api.distmarker.OnlyIn;
import net.minecraftforge.common.Tags;
import net.minecraftforge.registries.ForgeRegistries;

import java.util.Stack;
import java.util.stream.Stream;

public class MiningArea extends AbstractWorkAreaEntity {
    public static final EntityDataAccessor<Integer> HEIGHT_OFFSET = SynchedEntityData.defineId(MiningArea.class, EntityDataSerializers.INT);
    public static final EntityDataAccessor<Boolean> CLOSE_FLOOR = SynchedEntityData.defineId(MiningArea.class, EntityDataSerializers.BOOLEAN);
    public static final EntityDataAccessor<Boolean> CLOSE_FLUIDS = SynchedEntityData.defineId(MiningArea.class, EntityDataSerializers.BOOLEAN);
    public static final EntityDataAccessor<Boolean> MINE_WALL_ORES = SynchedEntityData.defineId(MiningArea.class, EntityDataSerializers.BOOLEAN);
    public static final EntityDataAccessor<ItemStack> FILL_ITEM = SynchedEntityData.defineId(MiningArea.class, EntityDataSerializers.ITEM_STACK);
    public static final EntityDataAccessor<Integer> MODE = SynchedEntityData.defineId(MiningArea.class, EntityDataSerializers.INT);
    public static final EntityDataAccessor<Boolean> KEEP_ON = SynchedEntityData.defineId(MiningArea.class, EntityDataSerializers.BOOLEAN);
    /** Levels mode: no longer used (the depth is the y size), kept for older saves. */
    public static final EntityDataAccessor<Integer> LEVEL_COUNT = SynchedEntityData.defineId(MiningArea.class, EntityDataSerializers.INT);
    /** Levels mode: the mine is at most this many levels (rows) deep, then it is done. */
    public static final int MAX_LEVEL_HEIGHT = 16;
    public static final int MAX_LEVELS = 32;
    /** Levels mode: the level being dug now (0 = the top one). */
    private int currentLevel;
    public Stack<BlockPos> stackToPlace = new Stack<>();
    public Stack<BlockPos> stackToBreak = new Stack<>();

    public MiningArea(EntityType<?> type, Level level) {
        super(type, level);
    }
    protected void defineSynchedData() {
        super.defineSynchedData();
        this.entityData.define(HEIGHT_OFFSET, 1);
        this.entityData.define(CLOSE_FLOOR, false);
        this.entityData.define(CLOSE_FLUIDS, true);
        this.entityData.define(MINE_WALL_ORES, true);
        this.entityData.define(FILL_ITEM, new ItemStack(Blocks.COBBLESTONE));
        this.entityData.define(MODE, MiningMode.CUSTOM.getIndex());
        this.entityData.define(KEEP_ON, false);
        this.entityData.define(LEVEL_COUNT, 4);
    }

    @Override
    public void readAdditionalSaveData(CompoundTag tag) {
        super.readAdditionalSaveData(tag);
        this.setCloseFloor(tag.getBoolean("closeFloor"));
        this.setCloseFluids(tag.getBoolean("closeFluids"));
        this.setMineWallOres(tag.getBoolean("mineWallOres"));
        if (tag.contains("fillItem")) {
            this.setFillItem(ItemStack.of(tag.getCompound("fillItem")));
        }
        this.setMode(tag.getInt("miningMode"));
        this.setKeepOn(tag.getBoolean("keepOn"));
        if (tag.contains("levelCount")) this.setLevelCount(tag.getInt("levelCount"));
        this.currentLevel = tag.getInt("currentLevel");
    }

    @Override
    public void addAdditionalSaveData(CompoundTag tag) {
        super.addAdditionalSaveData(tag);
        tag.putBoolean("closeFloor", this.getCloseFloor());
        tag.putBoolean("closeFluids", this.getCloseFluids());
        tag.putBoolean("mineWallOres", this.getMineWallOres());
        tag.put("fillItem", this.getFillItem().save(new CompoundTag()));
        tag.putInt("miningMode", this.getMode().getIndex());
        tag.putBoolean("keepOn", this.getKeepOn());
        tag.putInt("levelCount", this.getLevelCount());
        tag.putInt("currentLevel", this.currentLevel);
    }

    @Override
    public void tick() {
        super.tick();
        if(this.isDone() && !this.getKeepOn()) this.remove(RemovalReason.DISCARDED);
    }

    public Item getRenderItem()  {
        return Items.IRON_PICKAXE;
    }

    @Override
    @OnlyIn(Dist.CLIENT)
    public Screen getScreen(Player player) {
        return new MiningAreaScreen(this, player);
    }
    @Override
    public AABB createArea() {
        Direction facing = getFacing();
        int width = getWidthSize() - 1;
        int depth = getDepthSize() - 1;
        int height = getHeightSize();

        // Unified, facing-relative axes for BOTH custom and stairs so switching mode
        // never rotates the area: width (length) runs along the facing direction and
        // depth (breadth) runs to the right of it. fwd/side are unit offsets per facing.
        int fwdX, fwdZ, sideX, sideZ;
        switch (facing) {
            case NORTH -> { fwdX = 0;  fwdZ = -1; sideX = +1; sideZ = 0;  }
            case SOUTH -> { fwdX = 0;  fwdZ = +1; sideX = -1; sideZ = 0;  }
            case WEST  -> { fwdX = -1; fwdZ = 0;  sideX = 0;  sideZ = -1; }
            default    -> { fwdX = +1; fwdZ = 0;  sideX = 0;  sideZ = +1; }//EAST
        }

        if (isLevels()) {
            // from the ground the area stands on down to the floor of its last level
            BlockPos start = this.getOnPos();
            int bottom = levelRows(getTotalLevels() - 1)[1];
            BlockPos end = new BlockPos(start.getX() + fwdX * width + sideX * depth, bottom, start.getZ() + fwdZ * width + sideZ * depth);
            return new AABB(start, end);
        }

        if (isStairs()) {
            int yReach = (getMode() == MiningMode.STAIRS_UP) ? (height - 1) : -(height - 1);
            BlockPos start = (getMode() == MiningMode.STAIRS_UP) ? getOnPos().above() : getOnPos().above(3);
            BlockPos end = start.offset(fwdX * width + sideX * depth, yReach, fwdZ * width + sideZ * depth);
            return new AABB(start, end);
        }

        BlockPos start = this.getOnPos().offset(0, this.getHeightOffset(), 0);
        BlockPos end = start.offset(fwdX * width + sideX * depth, height, fwdZ * width + sideZ * depth);
        return new AABB(start, end);
    }

    /**
     * The area stands in a build area: it is part of a building that is scanned or not built yet (the entrance of
     * a mine), not work. A finished build area is removed, then the area can be worked.
     */
    public boolean isInBuildArea() {
        Vec3 center = Vec3.atCenterOf(this.getOnPos());
        for (BuildArea buildArea : this.getCommandSenderWorld().getEntitiesOfClass(BuildArea.class, new AABB(this.getOnPos()).inflate(64))) {
            if (buildArea.isRemoved()) continue;
            if (buildArea.getArea().inflate(1).contains(center)) return true;
        }
        return false;
    }

    public boolean isStairs() {
        MiningMode mode = getMode();
        return mode == MiningMode.STAIRS_DOWN || mode == MiningMode.STAIRS_UP;
    }

    // ------------------------------------------------------------------ levels mode

    public boolean isLevels() {
        return getMode() == MiningMode.LEVELS_DOWN;
    }

    public int getLevelCount() {
        return this.entityData.get(LEVEL_COUNT);
    }

    public void setLevelCount(int count) {
        this.entityData.set(LEVEL_COUNT, Math.max(1, Math.min(MAX_LEVELS, count)));
    }

    /**
     * All levels of the mine: the y size of the area (1 to 16). A level is one row of the whole footprint (the
     * first 16x1x16 at the ground, the next one below ...), each with a ladder down to it.
     */
    public int getTotalLevels() {
        return Math.max(1, Math.min(MAX_LEVEL_HEIGHT, getHeightSize()));
    }

    public int getCurrentLevel() {
        return currentLevel;
    }

    /** Levels mode: the level being dug now, set by the offline simulation (it read the next levels ahead). */
    public void setCurrentLevel(int level) {
        this.currentLevel = Math.max(0, Math.min(getTotalLevels() - 1, level));
    }

    /**
     * The rows of a level: {top y, bottom y, Integer.MIN_VALUE (no ceiling)}. A level is one row; the top one is
     * the ground the area stands on, every next one the row below.
     */
    public int[] levelRows(int level) {
        int y = this.getOnPos().getY() - level;
        return new int[]{y, y, Integer.MIN_VALUE};
    }

    /** A ladder hangs on this block: it is never dug away, else the ladder falls off. */
    public static boolean holdsLadder(Level level, BlockPos pos) {
        for (Direction dir : Direction.Plane.HORIZONTAL) {
            BlockState state = level.getBlockState(pos.relative(dir));
            if (state.is(Blocks.LADDER) && state.getValue(LadderBlock.FACING) == dir) return true;
        }
        return false;
    }

    /** The current level is not too deep for the world (bedrock and a few rows above it stay). */
    public boolean levelFits(int level) {
        return levelRows(level)[1] > this.getCommandSenderWorld().getMinBuildHeight() + 5;
    }

    /** The blocks of the current level (whole footprint, its rows only). */
    public AABB currentLevelBox() {
        AABB all = this.getArea();
        int[] rows = levelRows(currentLevel);
        return new AABB(all.minX, rows[1], all.minZ, all.maxX, rows[0], all.maxZ);
    }

    /** Column of the ladder: the corner where the area stands, the ladder hangs on the wall behind it. */
    public BlockPos ladderColumn(int y) {
        BlockPos on = this.getOnPos();
        return new BlockPos(on.getX(), y, on.getZ());
    }

    /** The ladder faces into the area: the direction the area runs. */
    public Direction ladderFacing() {
        return getFacing();
    }

    /** The cells of the ladder down to the bottom of the level, top first (through its safety ceiling too). */
    public java.util.List<BlockPos> shaftCells(int level) {
        int[] rows = levelRows(level);
        java.util.List<BlockPos> cells = new java.util.ArrayList<>();
        int top = rows[2] != Integer.MIN_VALUE ? rows[2] : rows[0];
        for (int y = top; y >= rows[1]; y--) cells.add(ladderColumn(y));
        return cells;
    }

    /** Every cell of the ladder down to this level has its ladder. */
    public boolean isShaftDone(int level) {
        for (BlockPos cell : shaftCells(level)) {
            if (!this.getCommandSenderWorld().getBlockState(cell).is(Blocks.LADDER)) return false;
        }
        return true;
    }

    /** Where the miner stands to dig a level: at the foot of its ladder. */
    public BlockPos standPos(int level) {
        return ladderColumn(levelRows(level)[1]);
    }

    /** The miner is on the floor of the current level (inside the footprint, at its height). */
    public boolean isOnCurrentLevel(net.minecraft.world.entity.Entity entity) {
        int[] rows = levelRows(currentLevel);
        int y = entity.blockPosition().getY();
        if (y < rows[1] || y > rows[0]) return false;
        AABB box = this.getArea();
        return entity.getX() >= box.minX - 0.5D && entity.getX() <= box.maxX + 1.5D && entity.getZ() >= box.minZ - 0.5D && entity.getZ() <= box.maxZ + 1.5D;
    }

    /** The current level is done: on to the next. False if it was the last one (or the world ends below). */
    public boolean nextLevel() {
        // after the last level the mine is done (also with "keep on")
        if (currentLevel + 1 >= getTotalLevels()) return false;
        if (!levelFits(currentLevel + 1)) return false;
        currentLevel++;
        this.stackToBreak.clear();
        this.stackToPlace.clear();
        return true;
    }

    public int getHeightOffset() {
        return this.entityData.get(HEIGHT_OFFSET);
    }
    public void setHeightOffset(int offset) {
        this.entityData.set(HEIGHT_OFFSET, offset);
    }

    public boolean getCloseFloor() {
        return this.entityData.get(CLOSE_FLOOR);
    }
    public void setCloseFloor(boolean close) {
        this.entityData.set(CLOSE_FLOOR, close);
    }

    public boolean getCloseFluids() {
        return this.entityData.get(CLOSE_FLUIDS);
    }
    public void setCloseFluids(boolean close) {
        this.entityData.set(CLOSE_FLUIDS, close);
    }

    public boolean getMineWallOres() {
        return this.entityData.get(MINE_WALL_ORES);
    }
    public void setMineWallOres(boolean mine) {
        this.entityData.set(MINE_WALL_ORES, mine);
    }

    public ItemStack getFillItem() {
        ItemStack stack = this.entityData.get(FILL_ITEM);
        // Guard against an empty/invalid selection so closing always has a block.
        if (stack.isEmpty() || !(stack.getItem() instanceof BlockItem)) {
            return new ItemStack(Blocks.COBBLESTONE);
        }
        return stack;
    }
    public void setFillItem(ItemStack stack) {
        this.entityData.set(FILL_ITEM, stack.isEmpty() ? new ItemStack(Blocks.COBBLESTONE) : stack);
    }

    public MiningMode getMode() {
        return MiningMode.fromIndex(this.entityData.get(MODE));
    }
    public void setMode(int index) {
        this.entityData.set(MODE, index);
    }

    public boolean getKeepOn() {
        return this.entityData.get(KEEP_ON);
    }
    public void setKeepOn(boolean keepOn) {
        this.entityData.set(KEEP_ON, keepOn);
    }


    /**
     * Drops any cached work plan so the next scan rebuilds from the CURRENT
     * geometry. Must be called whenever the area definition changes (size,
     * depth/width, height offset, facing/rotation, mode); otherwise the miner
     * keeps consuming the old stairs/box layout — even across goal restarts,
     * because PREPARE_MINING only rescans when the break stack is empty.
     */
    public void resetWork() {
        this.stackToBreak.clear();
        this.stackToPlace.clear();
        this.setDone(false);
        this.setTime(0);
    }

    @Override
    protected void onAreaChanged() {
        // the time stays: the screens raise it after a move so the area is taken next
        this.currentLevel = 0;
        this.stackToBreak.clear();
        this.stackToPlace.clear();
        this.setDone(false);
    }

    public void scanBreakArea() {
        // Always recompute: facing/size/mode/position can all change at runtime,
        // and a cached box would leave stairs (and custom) scanning the old shape.
        AABB area = this.getArea();
        stackToBreak.clear();

        Level level = this.getCommandSenderWorld();
        boolean stairs = isStairs();

        if (isLevels()) {
            // only the rows of the current level; the ladder column is dug (and laddered) before
            BlockPos.betweenClosedStream(currentLevelBox()).forEach(pos -> {
                BlockState state = level.getBlockState(pos);
                if (!state.isAir() && level.getFluidState(pos).isEmpty() && !isAir(state) && !shouldIgnore(state)
                        && !holdsLadder(level, pos)) {
                    stackToBreak.push(pos.immutable());
                }
            });
            if (currentLevel == 0) {
                // headroom: a level is one row, the ground above it (a slope, an overhang, leaves) is dug away two
                // rows high, else the miner can not stand, jump or get out of the mine
                int top = this.getOnPos().getY();
                BlockPos.betweenClosedStream(new AABB(area.minX, top + 1, area.minZ, area.maxX, top + 2, area.maxZ)).forEach(pos -> {
                    if (isHeadroomBlock(level, pos)) stackToBreak.push(pos.immutable());
                });
                // the way out at the top of the ladder: over the block the ladder hangs on
                BlockPos behind = ladderColumn(top).relative(ladderFacing().getOpposite());
                for (int dy = 1; dy <= 2; dy++) {
                    BlockPos pos = behind.above(dy);
                    if (isHeadroomBlock(level, pos)) stackToBreak.push(pos.immutable());
                }
            }
            return;
        }

        BlockPos.betweenClosedStream(area).forEach(pos -> {
            BlockState state = level.getBlockState(pos);
            FluidState fluidState = level.getFluidState(pos);

            // STAIRS: only carve out the air cells of the staircase profile; the
            // step blocks (#) are left standing. Custom keeps its full-box behaviour.
            if (stairs) {
                if (isStairsAir(pos) && !state.isAir() && fluidState.isEmpty()
                        && !isAir(state) && !shouldIgnore(state)) {
                    stackToBreak.push(pos.immutable());
                }
                return;
            }

            if (pos.getY() != area.maxY && !state.isAir() && fluidState.isEmpty()) {
                if (!isAir(state) && !shouldIgnore(state)) {
                    stackToBreak.push(pos.immutable());
                }
            }
        });
    }

    /**
     * Stairs profile test. Returns true if the given position is an "air" cell of
     * the staircase (i.e. should be mined out). The staircase keeps a block at
     * (column i from the entity, row r from the top) when {@code r >= 2 && i < r};
     * everything else is carved away, producing a step every block along x with
     * two head-room rows kept open at the top. Width (z) is fixed.
     */
    public boolean isStairsAir(BlockPos pos) {
        // Always recompute: facing/size/mode/position can all change at runtime,
        // and a cached box would leave stairs (and custom) scanning the old shape.
        AABB area = this.getArea();

        BlockPos origin = this.getOnPos();

        // Row index measured from the top of the box for BOTH modes. DOWN has its
        // entrance at the top and digs down; UP has its entrance at the bottom and
        // digs up, but the carved profile is identical — only the box grows the
        // other way (see createArea) and the entity sits at the opposite corner.
        int r = (int) area.maxY - pos.getY();

        // Column along the staircase run. The run follows the facing direction:
        // X for EAST/WEST, Z for NORTH/SOUTH (matching createArea's axis layout).
        Direction facing = getFacing();
        int i = (facing == Direction.NORTH || facing == Direction.SOUTH)
                ? Math.abs(pos.getZ() - origin.getZ())
                : Math.abs(pos.getX() - origin.getX());

        // STAIRS_UP enters at the bottom of the run, so mirror the distance along the
        // run: the entity stands at the foot (in air) and the steps rise away from it.
        if (getMode() == MiningMode.STAIRS_UP) {
            i = (getWidthSize() - 1) - i;
        }

        // Two diagonals leave stone standing: the rising floor (i < r-1) and the
        // ceiling (i >= r+4). Between them is a constant 4-block tall walkable
        // corridor — the floor-to-ceiling clearance the staircase keeps open.
        boolean keepBlock = (i < (r - 1)) || (i >= (r + 4));
        return !keepBlock;
    }

    public boolean shouldIgnore(BlockState state){
        // the torches the miner placed himself, and the ladders of a levels mine
        if (state.is(Blocks.TORCH) || state.is(Blocks.WALL_TORCH) || state.is(Blocks.LADDER)) return true;
        ResourceLocation id = ForgeRegistries.BLOCKS.getKey(state.getBlock());
        if(id == null) return false;
        return WorkersServerConfig.MinerIgnore.get().contains(id.toString());
    }

    public void scanForOresOnWalls() {
        // Always recompute: facing/size/mode/position can all change at runtime,
        // and a cached box would leave stairs (and custom) scanning the old shape.
        AABB area = this.getArea();
        stackToBreak.clear();

        // Off when the "mine wall ores" toggle is disabled, and never on a staircase
        // (which is meant to stay a clean stepped tunnel).
        if (!getMineWallOres() || isStairs()) return;

        Level level = this.getCommandSenderWorld();

        // levels: beside the current level only, the safety ceilings stay whole
        AABB scanBox = isLevels() ? currentLevelBox() : area;
        getWallBlocks(scanBox, 3).forEach(pos -> {
            BlockState state = level.getBlockState(pos);
            if (isLevels() && (pos.getY() < scanBox.minY || pos.getY() > scanBox.maxY)) return;

            if (isOre(state) && hasAirNeighbor(pos, level) && !holdsLadder(level, pos)) {
                stackToBreak.push(pos.immutable());
            }
        });
    }

    /**
     * Levels mode, before a level is dug. With "close floor" every hole around it is closed with the fill block, so
     * no miner falls into a cave or walks off into one and he always gets back to the ladder: the ring of blocks
     * beside the row of the level (also beside the ladder) unless it is open land under the sky, and the row below
     * it under the whole footprint (the next level digs it away again). With "close fluids" the fluids there.
     */
    private void sealLevel(Level level) {
        boolean holes = getCloseFloor();
        boolean fluids = getCloseFluids();
        if (!holes && !fluids) return;
        AABB box = currentLevelBox();
        int y = (int) Math.floor(box.minY);
        int minX = (int) Math.floor(box.minX), maxX = (int) Math.floor(box.maxX);
        int minZ = (int) Math.floor(box.minZ), maxZ = (int) Math.floor(box.maxZ);
        for (int x = minX - 1; x <= maxX + 1; x++) {
            for (int z = minZ - 1; z <= maxZ + 1; z++) {
                boolean inside = x >= minX && x <= maxX && z >= minZ && z <= maxZ;
                if (inside) {
                    // the floor: a cave under the level
                    BlockPos floor = new BlockPos(x, y - 1, z);
                    boolean wetFloor = !level.getFluidState(floor).isEmpty();
                    if ((holes && isOpen(level, floor)) || (fluids && wetFloor)) stackToPlace.push(floor);
                    // fluid sources in the level itself
                    BlockPos cell = new BlockPos(x, y, z);
                    if (fluids && level.getFluidState(cell).isSource()) stackToPlace.push(cell);
                }
                else {
                    // the wall beside the level: a cave opening (open land at the surface stays)
                    BlockPos wall = new BlockPos(x, y, z);
                    if (holes && isOpen(level, wall) && !level.canSeeSky(wall)) stackToPlace.push(wall);
                    else if (fluids && !level.getFluidState(wall).isEmpty()) stackToPlace.push(wall);
                }
            }
        }
    }

    /** Nothing to stand on or to hold a ladder: air, a fluid, grass and the like (no ladder, no torch). */
    private static boolean isOpen(Level level, BlockPos pos) {
        BlockState state = level.getBlockState(pos);
        if (state.is(Blocks.LADDER) || state.is(Blocks.TORCH) || state.is(Blocks.WALL_TORCH)) return false;
        return state.isAir() || !level.getFluidState(pos).isEmpty() || state.canBeReplaced();
    }

    public void scanFloorArea() {
        // Always recompute: facing/size/mode/position can all change at runtime,
        // and a cached box would leave stairs (and custom) scanning the old shape.
        AABB area = this.getArea();
        stackToPlace.clear();

        Level level = this.getCommandSenderWorld();

        // STAIRS: when "close floor" is on, fill only the actual STAIR TREADS that
        // are missing in the world (e.g. where the staircase crosses a cave). A tread
        // is a profile-stone cell with profile-air directly above it (the walkable
        // surface). The ceiling and the deeper stone mass are left alone, and
        // profile-air cells are never filled — so this stays disjoint from the
        // carving in scanBreakArea and no miner places what another mines away.
        if (isStairs()) {
            if (!getCloseFloor()) return;

            BlockPos.betweenClosedStream(area).forEach(pos -> {
                if (isStairsAir(pos)) return;          // profile wants air → never fill
                if (!isStairsAir(pos.above())) return; // not a tread (mass/ceiling) → skip

                BlockState state = level.getBlockState(pos);
                FluidState fluidState = level.getFluidState(pos);
                if (state.isAir() && fluidState.isEmpty()) {
                    stackToPlace.push(pos.immutable());
                }
            });
            return;
        }

        if (isLevels()) {
            sealLevel(level);
            return;
        }

        boolean closeFloor = getCloseFloor() && !isLevels();
        boolean closeFluids = getCloseFluids();
        if (!closeFloor && !closeFluids) return;
        if (isLevels()) area = currentLevelBox();
        final AABB box = area;

        getWallBlocks(box, 1).forEach(pos -> {
            BlockState state = level.getBlockState(pos);
            FluidState fluidState = level.getFluidState(pos);

            // Fluids touching the walls/floor are sealed when "close fluids" is on.
            if (closeFluids && !fluidState.isEmpty()) {
                stackToPlace.push(pos.immutable());
            }

            // Holes in the floor below the area are filled when "close floor" is on.
            if (pos.getY() == box.minY - 1) {
                if (closeFloor && state.isAir()) {
                    stackToPlace.push(pos.immutable());
                }
                else if (closeFluids && !fluidState.isEmpty()) {
                    stackToPlace.push(pos.immutable());
                }
            }
        });

        // Fluid sources inside the area are sealed when "close fluids" is on.
        if (closeFluids) {
            BlockPos.betweenClosedStream(box).forEach(pos -> {
                FluidState fluidState = level.getFluidState(pos);
                if (fluidState.isSource()) {
                    stackToPlace.push(pos.immutable());
                }
            });
        }
    }

    @Override
    public void setDone(boolean b) {
        // a levels mine ends at its depth
        if(this.getKeepOn() && !isLevels()) return;

        super.setDone(b);
    }

    private Stream<BlockPos> getWallBlocks(AABB base, int inflate) {
        AABB expanded = base.inflate(inflate);

        return BlockPos.betweenClosedStream(expanded)
                .filter(pos -> !base.contains(Vec3.atCenterOf(pos)));
    }

    public boolean isWorkerPerfectCandidate(MinerEntity miner) {
        if (miner.getMatchingItem(stack -> stack.getItem() instanceof PickaxeItem) == ItemStack.EMPTY) {
            return false;
        }

        return true;
    }

    public boolean hasAirNeighbor(BlockPos pos, Level level){
        for(Direction direction: Direction.values()){
            BlockState state = level.getBlockState(pos.relative(direction,1));
            if(isAir(state)) return true;
        }
        return false;
    }

    public boolean isOre(BlockState state){
        return state.is(Tags.Blocks.ORES);
    }

    /**
     * A natural block (rock, earth, sand, ore, leaves) that is in the way of the miner's head in a levels mine:
     * it is dug away. Never what was built (a mine building), a ladder or the block it hangs on.
     */
    public boolean isHeadroomBlock(Level level, BlockPos pos) {
        BlockState state = level.getBlockState(pos);
        if (isAir(state) || state.getCollisionShape(level, pos).isEmpty()) return false;
        if (!level.getFluidState(pos).isEmpty() || shouldIgnore(state) || holdsLadder(level, pos)) return false;
        if (state.getDestroySpeed(level, pos) < 0) return false;
        return isNaturalRock(state);
    }

    /** May be dug to free the miner's head here: a natural block at most one beside the area, two above its top. */
    public boolean mayClearForHead(Level level, BlockPos pos) {
        AABB box = this.getArea();
        if (pos.getX() < box.minX - 1 || pos.getX() > box.maxX + 1 || pos.getZ() < box.minZ - 1 || pos.getZ() > box.maxZ + 1) return false;
        if (pos.getY() > box.maxY + 2) return false;
        return isHeadroomBlock(level, pos);
    }

    public static boolean isNaturalRock(BlockState state) {
        return state.is(net.minecraft.tags.BlockTags.BASE_STONE_OVERWORLD) || state.is(net.minecraft.tags.BlockTags.BASE_STONE_NETHER)
                || state.is(net.minecraft.tags.BlockTags.DIRT) || state.is(net.minecraft.tags.BlockTags.SAND)
                || state.is(net.minecraft.tags.BlockTags.TERRACOTTA) || state.is(net.minecraft.tags.BlockTags.LEAVES)
                || state.is(net.minecraft.tags.BlockTags.ICE) || state.is(Tags.Blocks.ORES) || state.is(Tags.Blocks.STONE)
                || state.is(Tags.Blocks.GRAVEL) || state.is(Tags.Blocks.SANDSTONE) || state.is(Blocks.CLAY)
                || state.is(Blocks.CALCITE) || state.is(Blocks.SNOW_BLOCK) || state.is(Blocks.POWDER_SNOW);
    }

    public boolean isAir(BlockState state){
        return state.isAir() || state.is(Blocks.AIR) || state.is(Blocks.CAVE_AIR);
    }

    public enum MiningMode {
        CUSTOM(0),
        STAIRS_DOWN(1),
        STAIRS_UP(2),
        /** Down one row (level) after the other, a ladder for each, at most 16 deep. */
        LEVELS_DOWN(3);

        private final int index;
        MiningMode(int index){
            this.index = index;
        }
        public int getIndex(){
            return this.index;
        }

        public String getTranslationKey(){
            return "gui.workers.mining.mode." + this.name().toLowerCase();
        }

        public static MiningMode fromIndex(int index) {
            for (MiningMode messengerState : MiningMode.values()) {
                if (messengerState.getIndex() == index) {
                    return messengerState;
                }
            }
            throw new IllegalArgumentException("Invalid State index: " + index);
        }


    }
}
package com.talhanation.workers.entities.workarea;

import com.talhanation.workers.WorkersMain;
import com.talhanation.workers.client.WorkersClientManager;
import com.talhanation.workers.entities.AbstractWorkerEntity;
import com.talhanation.workers.network.MessageToClientOpenWorkAreaScreen;
import com.talhanation.workers.world.WorkAreaIndex;
import com.talhanation.workers.world.simulation.WorkersSimulation;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.network.syncher.EntityDataAccessor;
import net.minecraft.network.syncher.EntityDataSerializers;
import net.minecraft.network.syncher.SynchedEntityData;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.CompoundContainer;
import net.minecraft.world.Container;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.damagesource.DamageSource;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.Item;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.ChestBlock;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;
import net.minecraftforge.api.distmarker.Dist;
import net.minecraftforge.api.distmarker.OnlyIn;
import net.minecraftforge.network.PacketDistributor;
import org.jetbrains.annotations.NotNull;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Predicate;

public abstract class AbstractWorkAreaEntity extends Entity {
    public static final EntityDataAccessor<String> PLAYER_NAME = SynchedEntityData.defineId(AbstractWorkAreaEntity.class, EntityDataSerializers.STRING);
    public static final EntityDataAccessor<Optional<UUID>> PLAYER_UUID = SynchedEntityData.defineId(AbstractWorkAreaEntity.class, EntityDataSerializers.OPTIONAL_UUID);
    public static final EntityDataAccessor<Integer> WIDTH = SynchedEntityData.defineId(AbstractWorkAreaEntity.class, EntityDataSerializers.INT);
    public static final EntityDataAccessor<Integer> DEPTH = SynchedEntityData.defineId(AbstractWorkAreaEntity.class, EntityDataSerializers.INT);
    public static final EntityDataAccessor<Integer> HEIGHT = SynchedEntityData.defineId(AbstractWorkAreaEntity.class, EntityDataSerializers.INT);
    public static final EntityDataAccessor<String> TEAM_STRING_ID = SynchedEntityData.defineId(AbstractWorkAreaEntity.class, EntityDataSerializers.STRING);
    public static final EntityDataAccessor<Direction> FACING = SynchedEntityData.defineId(AbstractWorkAreaEntity.class, EntityDataSerializers.DIRECTION);
    public static final EntityDataAccessor<Boolean> TEAM_ACCESS = SynchedEntityData.defineId(AbstractWorkAreaEntity.class, EntityDataSerializers.BOOLEAN);
    public boolean isDone;
    public boolean isBeingWorkedOn;
    public static int DONE_TIME =  20*60;
    public boolean showBox;
    public AABB area;
    public AbstractWorkAreaEntity(EntityType<?> type, Level level) {
        super(type, level);
        this.setNoGravity(true);
        this.setInvulnerable(true);
        this.createArea();
    }

    @Override
    protected void defineSynchedData() {
        this.entityData.define(PLAYER_NAME, "");
        this.entityData.define(PLAYER_UUID, Optional.empty());
        this.entityData.define(WIDTH, 0);
        this.entityData.define(HEIGHT, 0);
        this.entityData.define(DEPTH, 0);
        this.entityData.define(FACING, Direction.SOUTH);
        this.entityData.define(TEAM_STRING_ID, "");
        this.entityData.define(TEAM_ACCESS, true);
    }

    @Override
    public void readAdditionalSaveData(CompoundTag tag) {
        this.isDone = tag.getBoolean("isDone");
        this.time = tag.getInt("time");
        this.isBeingWorkedOn = tag.getBoolean("isBeingWorkedOn");
        this.setPlayerUUID(tag.getUUID("playerUUID"));
        this.setPlayerName(tag.getString("playerName"));
        this.setWidthSize(tag.getInt("width"));
        this.setHeightSize(tag.getInt("height"));
        this.setDepthSize(tag.getInt("depth"));
        this.setFacing(Direction.from3DDataValue(tag.getInt("facing")));
        if(tag.contains("teamStringID")){
            this.setTeamStringID(tag.getString("teamStringID"));
        }
        this.setTeamAccess(tag.getBoolean("teamAccess"));
    }

    @Override
    public void addAdditionalSaveData(CompoundTag tag) {
        tag.putUUID("playerUUID", getPlayerUUID());
        tag.putString("playerName", getPlayerName());
        tag.putBoolean("isDone", isDone);
        tag.putBoolean("isBeingWorkedOn", isBeingWorkedOn);
        tag.putInt("width", getWidthSize());
        tag.putInt("height", getHeightSize());
        tag.putInt("depth", getDepthSize());
        tag.putInt("facing", this.getFacing().get3DDataValue());
        if(!this.getTeamStringID().isEmpty()){
            tag.putString("teamStringID", getTeamStringID());
        }
        tag.putInt("time", time);
        tag.putBoolean("teamAccess", this.getTeamAccess());
    }

    public int time;
    /** Box of the area at the last check, to notice when it is moved, rotated or resized. Server only. */
    private AABB lastArea;
    /** Counts the changes of the box; the work goals start over at the new box when it changes. Server only. */
    private int areaChanges;
    /** Chunk under which this area is listed in the {@link WorkAreaIndex}, server only. */
    private long indexedChunk;
    private boolean indexed;

    private boolean unattended;
    /** Game time of the last check; not Long.MIN_VALUE: now - MIN_VALUE overflows and the check never ran. */
    private long unattendedCheck = -1000L;

    @Override
    public void tick() {
        // no player near: nothing grows here, the offline simulation works for the area as if it were unloaded
        if(!this.level().isClientSide() && WorkersSimulation.isEnabled() && this.level() instanceof net.minecraft.server.level.ServerLevel level){
            long now = level.getGameTime();
            if (now - unattendedCheck >= 20L || now < unattendedCheck) {
                unattendedCheck = now;
                boolean was = unattended;
                unattended = WorkersSimulation.isUnattended(level, this.getX(), this.getZ());
                // the player just left: what is there now is what the simulation starts from
                if (unattended && !was) WorkersSimulation.onAreaLeft(this);
            }
            // what the simulation changed and takes many ticks (Dynamic Trees): already while the player is on his way
            WorkersSimulation.onAreaLoadedTick(this, !unattended);
            if (unattended) return;
        }
        super.tick();
        if(tickCount % 20 == 0) {
            time++;
            if(!this.level().isClientSide()) this.checkAreaChanged();
            // offline simulation: state of this area, changes of the time away
            if(!this.level().isClientSide()) WorkersSimulation.onAreaTick(this);
        }
        // areas can be moved by the player: keep the index entry in the right chunk
        if(indexed){
            long chunk = this.chunkPosition().toLong();
            if(chunk != indexedChunk){
                WorkAreaIndex.move(this, indexedChunk, chunk);
                indexedChunk = chunk;
            }
        }
    }

    /**
     * Notices a moved, rotated or resized box, no matter who changed it (the screens, the Governor, commands).
     * The workers then drop what they planned for the old box and walk to the new one.
     */
    private void checkAreaChanged() {
        AABB box = this.createArea();
        if(lastArea != null && !box.equals(lastArea)){
            areaChanges++;
            // the scans of the areas keep their box in "area": they take the new one
            this.area = null;
            this.onAreaChanged();
        }
        lastArea = box;
    }

    /** The box was moved, rotated or resized: cached work of the old box is dropped. */
    protected void onAreaChanged() {
    }

    public int getAreaChanges() {
        return this.areaChanges;
    }

    @Override
    public void onAddedToWorld() {
        super.onAddedToWorld();
        if(!this.level().isClientSide()){
            indexedChunk = this.chunkPosition().toLong();
            WorkAreaIndex.add(this, indexedChunk);
            indexed = true;
        }
    }

    @Override
    public void onRemovedFromWorld() {
        super.onRemovedFromWorld();
        if(indexed){
            WorkAreaIndex.remove(this, indexedChunk);
            indexed = false;
        }
        // removed for good (not unloaded): no more simulation
        if(!this.level().isClientSide() && this.getRemovalReason() != null && this.getRemovalReason().shouldDestroy()){
            WorkersSimulation.forget(this);
        }
        // unloaded with its chunk: what is there now is what the simulation starts from (already read when it stopped)
        else if(!this.level().isClientSide() && !unattended && (this.getRemovalReason() == RemovalReason.UNLOADED_TO_CHUNK || this.getRemovalReason() == RemovalReason.UNLOADED_WITH_PLAYER)){
            WorkersSimulation.onAreaLeft(this);
        }
    }
    @Override
    public @NotNull InteractionResult interact(Player player, @NotNull InteractionHand hand) {
        if(canPlayerSee(player)){
            if (this.getCommandSenderWorld().isClientSide()) {
                return InteractionResult.SUCCESS;
            }
            else{

                WorkersMain.SIMPLE_CHANNEL.send(PacketDistributor.PLAYER.with(() -> (ServerPlayer) player), new MessageToClientOpenWorkAreaScreen(this.getUUID()));
                return InteractionResult.SUCCESS;
            }
        }
        return super.interact(player, hand);
    }

    /**
     * On the client only the owner, his faction and admins can aim at the area, with an empty hand. Everyone else,
     * and anyone with a block or an item in the hand, clicks through it: blocks are placed, items used.
     */
    @Override
    public boolean isPickable() {
        if (this.level().isClientSide()) return WorkersClientManager.canPick(this);
        return true;
    }

    @Override
    public boolean hurt(DamageSource damageSource, float a) {
        if(damageSource.getEntity() instanceof Player player){
            if(player.isCreative() && player.isCrouching() && player.hasPermissions(2)){
                this.discard();
            }
        }

        return false;
    }

    @Override
    protected boolean canAddPassenger(Entity entity) {
        return false;
    }

    @Override
    protected boolean canRide(Entity entity) {
        return false;
    }

    @Override
    public boolean canBeCollidedWith() {
        return false;
    }

    @Override
    public boolean canBeHitByProjectile() {
        return false;
    }

    @Override
    public boolean canRiderInteract() {
        return false;
    }

    @Override
    public boolean canFreeze() {
        return false;
    }

    public boolean canPlayerSee(Player player){
        boolean owner = player.getUUID().equals(this.getPlayerUUID());
        boolean sameTeam = player.getTeam() != null && player.getTeam().getName().equals(this.getTeamStringID());
        boolean admin = player.isCreative() && player.hasPermissions(2);

        return admin || owner || sameTeam;
    }

    @Override
    public boolean isEffectiveAi() {
        return false;
    }

    public boolean canWorkHere(AbstractWorkerEntity worker) {
        return worker.isOwned() && (worker.getOwnerUUID().equals(this.getPlayerUUID())
                || getTeamAccess() && (worker.getTeam() != null && this.getTeamStringID() != null && this.getTeamStringID().equals(worker.getTeam().getName())));
    }

    public void setDone(boolean b) {
        this.isDone = b;
    }

    public boolean isDone(){
        return this.isDone;
    }

    public void setBeingWorkedOn(boolean b) {
        this.isBeingWorkedOn = b;
    }

    public int getTime(){
        return this.time;
    }

    public void setTime(int time) {
        this.time = time;
    }

    public AABB getArea() {
        return createArea();
    }

    /**
     * The corners of {@link #getArea()} are blocks (inclusive, like BlockPos.betweenClosed walks them): this box
     * covers those blocks whole, for overlap tests with other boxes of whole blocks.
     */
    public AABB getBlockBox() {
        AABB a = getArea();
        return new AABB(a.minX, a.minY, a.minZ, a.maxX + 1, a.maxY + 1, a.maxZ + 1);
    }

    /** The blocks of the area seen from above: minX, minZ, maxX, maxZ, all inclusive. */
    public int[] getFootprint() {
        AABB a = getArea();
        return new int[]{(int) Math.floor(a.minX), (int) Math.floor(a.minZ), (int) Math.floor(a.maxX), (int) Math.floor(a.maxZ)};
    }

    /** Lowest corner of the area. Default: the block below the entity (the floor is part of the area). */
    protected BlockPos getAreaStart() {
        return this.getOnPos();
    }

    public AABB createArea() {
        Direction facing = getFacing();
        int width = getWidthSize() - 1;
        int depth = getDepthSize() - 1;
        int height = getHeightSize();

        BlockPos start = this.getAreaStart();
        BlockPos end;
        switch (facing) {
            case NORTH -> end = start.offset(width, height, -depth);
            case SOUTH -> end = start.offset(-width, height, depth);
            case EAST  -> end = start.offset(depth, height, width);   // depth entlang +X, width entlang +Z
            default    -> end = start.offset(-depth, height, -width); // WEST: depth entlang -X, width entlang -Z
        }
        return new AABB(start, end);
    }
    public static List<AbstractWorkAreaEntity> getNearbyAreas(Level level, BlockPos center, int radius) {
        List<AbstractWorkAreaEntity> nearby = new ArrayList<>();

        for (AbstractWorkAreaEntity area : level.getEntitiesOfClass(AbstractWorkAreaEntity.class, new AABB(center).inflate(radius))) {
            if (!area.getOnPos().equals(center)) {
                nearby.add(area);
            }
        }

        return nearby;
    }

    public static boolean isAreaOverlapping(Level level, AbstractWorkAreaEntity currentArea, AABB targetBox) {
        if (currentArea instanceof BuildArea) return false;
        for (AbstractWorkAreaEntity other : level.getEntitiesOfClass(AbstractWorkAreaEntity.class, targetBox.inflate(64))) {
            if (other == currentArea) continue;
            if (other instanceof BuildArea) continue;  // BuildAreas are excluded
            if (other.getArea().intersects(targetBox)) return true;
        }
        return false;
    }

    public static boolean isSameContainer(Container a, Container b) {
        if (a == b) return true;
        if (a instanceof CompoundContainer ccA && b instanceof CompoundContainer ccB) {
            return (ccA.container1 == ccB.container1 && ccA.container2 == ccB.container2)
                    || (ccA.container1 == ccB.container2 && ccA.container2 == ccB.container1);
        }
        return false;
    }

    public static boolean isAlreadyMapped(java.util.Map<?, Container> map, Container container) {
        for (Container c : map.values()) {
            if (isSameContainer(c, container)) return true;
        }
        return false;
    }

    public Container getContainer(BlockPos chestPos) {
        BlockEntity entity = this.getCommandSenderWorld().getBlockEntity(chestPos);
        BlockState blockState = this.getCommandSenderWorld().getBlockState(chestPos);
        if (blockState.getBlock() instanceof ChestBlock chestBlock) {
            return ChestBlock.getContainer(chestBlock, blockState, this.getCommandSenderWorld(), chestPos, false);
        } else if (entity instanceof Container containerEntity) {
            return containerEntity;
        }
        return null;
    }

    public boolean isBeingWorkedOn(){
        return this.isBeingWorkedOn;
    }
    public void setWidthSize(int size) {
        this.entityData.set(WIDTH, size);
    }
    public void setHeightSize(int height) {
        this.entityData.set(HEIGHT, height);
    }
    public void setDepthSize(int size) {
        this.entityData.set(DEPTH, size);
    }

    public void setFacing(Direction direction) {
        this.entityData.set(FACING, direction);
    }

    public void setPlayerName(String playerName) {
        this.entityData.set(PLAYER_NAME, playerName);
    }

    public void setPlayerUUID(UUID playerUUID) {
        this.entityData.set(PLAYER_UUID, Optional.of(playerUUID));
    }

    public void setTeamStringID(String teamStringID) {
        this.entityData.set(TEAM_STRING_ID, teamStringID);
    }
    public void setTeamAccess(boolean access){
        this.entityData.set(TEAM_ACCESS, access);
    }
    public boolean getTeamAccess() {
        return this.entityData.get(TEAM_ACCESS);
    }
    public int getHeightSize() {
        return this.entityData.get(HEIGHT);
    }

    public int getWidthSize() {
        return this.entityData.get(WIDTH);
    }
    public int getDepthSize() {
        return this.entityData.get(DEPTH);
    }

    public Direction getFacing() {
        return this.entityData.get(FACING);
    }

    public String getTeamStringID(){
        return this.entityData.get(TEAM_STRING_ID);
    }

    public String getPlayerName(){
        return this.entityData.get(PLAYER_NAME);
    }

    public UUID getPlayerUUID(){
        return this.entityData.get(PLAYER_UUID).orElse(null);
    }

    public abstract Item getRenderItem();
    @OnlyIn(Dist.CLIENT)
    public abstract Screen getScreen(Player player);

    public BlockPos getOriginPos() {
        return this.getOnPos();
    }

    @Override
    public boolean isCustomNameVisible() {
        return false;
    }
}
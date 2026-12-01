package com.talhanation.workers.entities;

import com.talhanation.recruits.entities.AbstractRecruitEntity;
import com.talhanation.recruits.pathfinding.AsyncGroundPathNavigation;
import com.talhanation.workers.config.WorkersServerConfig;
import com.talhanation.workers.entities.ai.BuilderWorkGoal;
import com.talhanation.workers.entities.ai.navigation.WorkersGroundPathNavigation;
import com.talhanation.workers.entities.workarea.AbstractWorkAreaEntity;
import com.talhanation.workers.entities.workarea.BuildArea;
import net.minecraft.core.BlockPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.tags.BlockTags;
import net.minecraft.util.RandomSource;
import net.minecraft.world.Containers;
import net.minecraft.world.DifficultyInstance;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.MobSpawnType;
import net.minecraft.world.entity.SpawnGroupData;
import net.minecraft.world.entity.ai.attributes.AttributeSupplier;
import net.minecraft.world.entity.ai.attributes.Attributes;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.item.*;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.ServerLevelAccessor;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraftforge.common.ForgeMod;
import net.minecraftforge.common.TierSortingRegistry;
import net.minecraftforge.registries.ForgeRegistries;

import javax.annotation.Nullable;
import java.util.List;
import java.util.function.Predicate;

public class BuilderEntity extends AbstractWorkerEntity{
    public BuildArea currentBuildArea;
    public BuilderEntity(EntityType<? extends AbstractWorkerEntity> entityType, Level world) {
        super(entityType, world);
    }

    @Override
    protected void registerGoals() {
        super.registerGoals();
        this.goalSelector.addGoal(0, new BuilderWorkGoal(this));
    }

    public static AttributeSupplier.Builder setAttributes() {
        return Mob.createMobAttributes()
                .add(Attributes.MAX_HEALTH, 40.0D)
                .add(Attributes.MOVEMENT_SPEED, 0.3D)
                .add(ForgeMod.SWIM_SPEED.get(), 0.3D)
                .add(Attributes.KNOCKBACK_RESISTANCE, 0.1D)
                .add(Attributes.ATTACK_DAMAGE, 0.5D)
                .add(Attributes.FOLLOW_RANGE, 32.0D)
                .add(ForgeMod.ENTITY_REACH.get(), 0D)
                .add(Attributes.ATTACK_SPEED);

    }

    @Nullable
    public SpawnGroupData finalizeSpawn(ServerLevelAccessor world, DifficultyInstance difficultyInstance, MobSpawnType reason, @Nullable SpawnGroupData data, @Nullable CompoundTag nbt) {
        RandomSource randomsource = world.getRandom();
        SpawnGroupData ilivingentitydata = super.finalizeSpawn(world, difficultyInstance, reason, data, nbt);
        ((WorkersGroundPathNavigation)this.getNavigation()).setCanOpenDoors(true);
        this.populateDefaultEquipmentEnchantments(randomsource, difficultyInstance);

        this.initSpawn();

        return ilivingentitydata;
    }

    protected void defineSynchedData() {
        super.defineSynchedData();
    }

    @Override//not used
    public Predicate<ItemEntity> getAllowedItems() {
        return null;
    }

    @Override
    public void initSpawn() {
        this.setCustomName(Component.literal("Builder"));
        this.setCost(WorkersServerConfig.BuilderCost.get());

        this.setEquipment();
        this.setDropEquipment();
        this.setRandomSpawnBonus();
        this.setPersistenceRequired();


        AbstractRecruitEntity.applySpawnValues(this);
    }

    @Override
    public List<Item> inventoryInputHelp() {
        return null;
    }
    public boolean wantsToKeep(ItemStack itemStack) {
        if (itemStack.getItem() instanceof AxeItem) {
            int items = countMatchingItems(stack -> stack.getItem() instanceof AxeItem);
            return items <= 1;
        }
        if (itemStack.getItem() instanceof PickaxeItem) {
            int items = countMatchingItems(stack -> stack.getItem() instanceof PickaxeItem);
            return items <= 1;
        }
        if (itemStack.getItem() instanceof ShovelItem) {
            int items = countMatchingItems(stack -> stack.getItem() instanceof ShovelItem);
            return items <= 1;
        }
        //Keep base materials the current build still needs (max one stack), so they are not deposited again
        if (currentBuildArea != null && !currentBuildArea.isPaidWithCurrency() && itemStack.getItem() instanceof BlockItem) {
            int remaining = currentBuildArea.getRemainingMaterialCount(itemStack.getItem());
            if (remaining > 0) {
                int items = countMatchingItems(stack -> stack.is(itemStack.getItem()));
                return items <= Math.min(remaining, 64);
            }
            //Finished items (red_carpet) taken from the storage instead of the base material are kept too
            int finished = currentBuildArea.getRemainingFinishedItemCount(itemStack.getItem());
            if (finished > 0) {
                int items = countMatchingItems(stack -> stack.is(itemStack.getItem()));
                return items <= Math.min(finished, 64);
            }
        }

        return super.wantsToKeep(itemStack);
    }
    /**
     * Also when the inventory is full while he carries what he broke: to the storage first, then on with the build.
     * The deposit leaves the materials of the build ({@link #wantsToKeep}) and resets the count.
     */
    @Override
    public boolean needsToDeposit() {
        return super.needsToDeposit() || (this.farmedItems > 0 && !hasFreeSlot());
    }

    private boolean hasFreeSlot() {
        for (int i = 6; i < this.getInventory().getContainerSize(); i++) {
            if (this.getInventory().getItem(i).isEmpty()) return true;
        }
        return false;
    }

    /** The builder picks up every item: what lies around on a building site goes to the storage with his deposit. */
    public boolean wantsToPickUp(ItemStack itemStack) {
        return !itemStack.isEmpty();
    }

    @Override
    public AbstractWorkAreaEntity getCurrentWorkArea() {
        return currentBuildArea;
    }

    /**
     * The builder keeps what he breaks (cleared ground, old paths, hills): it goes into his inventory instead of
     * lying around, he uses it as material or brings it to the storage with the next deposit.
     */
    @Override
    protected void finalizeBlockBreak(BlockPos pos) {
        Level level = this.getCommandSenderWorld();
        if (!(level instanceof ServerLevel serverLevel)) {
            super.finalizeBlockBreak(pos);
            return;
        }
        BlockState state = level.getBlockState(pos);
        BlockEntity blockEntity = level.getBlockEntity(pos);
        List<ItemStack> drops = Block.getDrops(state, serverLevel, pos, blockEntity, this, this.getMainHandItem());
        level.destroyBlock(pos, false, this);
        for (ItemStack drop : drops) {
            ItemStack rest = this.addItem(drop);
            // counted like picked up items, so a full builder goes to the storage; what did not fit too, he picks it up after
            this.farmedItems += drop.getCount();
            if (!rest.isEmpty()) Containers.dropItemStack(level, pos.getX(), pos.getY(), pos.getZ(), rest);
        }
        this.damageMainHandItem();
    }

    public boolean shouldIgnoreBlock(BlockState blockState) {
        ResourceLocation id = ForgeRegistries.BLOCKS.getKey(blockState.getBlock());
        if(id == null) return false;
        return (id.toString().equals("minecraft:air") || id.toString().equals("minecraft:cave_air")) && !canBreakBlock(blockState);
    }

    public boolean canBreakBlock(BlockState state){
        ItemStack tool = this.getMainHandItem();
        if(tool.getItem() instanceof DiggerItem diggerItem){
            return TierSortingRegistry.isCorrectTierForDrops(diggerItem.getTier(), state);
        }
        else
            return false;
    }

    public void changeTool(BlockState blockState) {
        if (blockState != null) {
            if (blockState.is(BlockTags.MINEABLE_WITH_SHOVEL)) {
                switchMainHandItem(itemStack -> itemStack.getItem() instanceof ShovelItem);
            }
            else if (blockState.is(BlockTags.MINEABLE_WITH_PICKAXE)) {
                switchMainHandItem(itemStack -> itemStack.getItem() instanceof PickaxeItem);
            }
            else if (blockState.is(BlockTags.MINEABLE_WITH_AXE)) {
                switchMainHandItem(itemStack -> itemStack.getItem() instanceof AxeItem);
            }
            else
                switchMainHandItem(ItemStack::isEmpty);
        }
    }
}

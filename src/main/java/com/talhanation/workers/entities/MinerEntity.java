package com.talhanation.workers.entities;

import com.talhanation.recruits.entities.AbstractRecruitEntity;
import com.talhanation.recruits.pathfinding.AsyncGroundPathNavigation;
import com.talhanation.workers.config.WorkersServerConfig;
import com.talhanation.workers.entities.ai.MinerWorkGoal;
import com.talhanation.workers.entities.ai.navigation.WorkersGroundPathNavigation;
import com.talhanation.workers.entities.workarea.AbstractWorkAreaEntity;
import com.talhanation.workers.entities.workarea.MiningArea;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.tags.BlockTags;
import net.minecraft.tags.ItemTags;
import net.minecraft.util.RandomSource;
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
import net.minecraft.world.level.block.state.BlockState;
import net.minecraftforge.common.ForgeMod;
import net.minecraftforge.common.Tags;
import net.minecraftforge.common.TierSortingRegistry;
import net.minecraftforge.registries.ForgeRegistries;

import javax.annotation.Nullable;
import java.util.List;
import java.util.function.Predicate;

public class MinerEntity extends AbstractWorkerEntity{
    public MiningArea currentMiningArea;
    public MinerEntity(EntityType<? extends AbstractWorkerEntity> entityType, Level world) {
        super(entityType, world);
    }

    @Override
    protected void registerGoals() {
        super.registerGoals();
        this.goalSelector.addGoal(0, new MinerWorkGoal(this));
        // the miner moves like a recruit: recruits navigation, climb goal and door goal (see createNavigation)
        this.goalSelector.removeAllGoals(g -> g instanceof com.talhanation.workers.entities.ai.navigation.WorkerClimbGoal
                || g instanceof com.talhanation.workers.entities.ai.navigation.WorkerOpenDoorGoal);
        this.goalSelector.addGoal(0, new com.talhanation.recruits.entities.ai.navigation.RecruitClimbGoal(this));
        this.goalSelector.addGoal(6, new com.talhanation.recruits.entities.ai.navigation.RecruitsOpenDoorGoal(this, true) {});
    }

    /**
     * The navigation of the recruits: its node evaluator plans the way over ladders and the recruits climb goal steers
     * on it, so the miner gets down and up the ladder of a levels mine like a recruit does.
     */
    @Override
    protected net.minecraft.world.entity.ai.navigation.PathNavigation createNavigation(Level level) {
        return new com.talhanation.recruits.entities.ai.navigation.RecruitPathNavigation(this, level);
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
        if (this.getNavigation() instanceof AsyncGroundPathNavigation navigation) navigation.setCanOpenDoors(true);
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
        this.setCustomName(Component.literal("Miner"));
        this.setCost(WorkersServerConfig.MinerCost.get());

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
        if (itemStack.getItem() instanceof PickaxeItem) {
            int items = countMatchingItems(stack -> stack.getItem() instanceof PickaxeItem);
            return items <= 1;
        }
        if (itemStack.getItem() instanceof ShovelItem) {
            int items = countMatchingItems(stack -> stack.getItem() instanceof ShovelItem);
            return items <= 1;
        }

        if (itemStack.is(Items.COBBLESTONE)) {
            int items = countMatchingStacks(stack -> stack.is(Items.COBBLESTONE));
            return items <= 1;
        }

        if (itemStack.is(Items.TORCH)) {
            int items = countMatchingStacks(stack -> stack.is(Items.TORCH));
            return items <= 1;
        }

        // ladders for a levels mine: a stack stays in his bag (his way up and down)
        if (itemStack.is(Items.LADDER)) {
            int items = countMatchingStacks(stack -> stack.is(Items.LADDER));
            return items <= 1;
        }

        return super.wantsToKeep(itemStack);
    }
    public boolean wantsToPickUp(ItemStack itemStack) {
        if(isPickup(itemStack)) return true;
        return super.wantsToPickUp(itemStack);
    }

    /** What a miner picks up of his drops, also used by the offline simulation. */
    public static boolean isPickup(ItemStack itemStack) {
        ResourceLocation id = ForgeRegistries.ITEMS.getKey(itemStack.getItem());
        if(id == null) return false;

        if(WorkersServerConfig.MinerPickup.get().contains(id.toString())) return true;

        if(itemStack.getItem() instanceof BlockItem blockItem && blockItem.getBlock().defaultBlockState().is(BlockTags.BASE_STONE_OVERWORLD)) return true;
        if(itemStack.getItem() instanceof BlockItem blockItem && blockItem.getBlock().defaultBlockState().is(Tags.Blocks.STONE)) return true;
        if(itemStack.getItem() instanceof BlockItem blockItem && blockItem.getBlock().defaultBlockState().is(BlockTags.BASE_STONE_NETHER)) return true;
        if(itemStack.is(Tags.Items.RAW_MATERIALS)) return true;
        if(itemStack.is(Tags.Items.SAND)) return true;
        if(itemStack.is(Tags.Items.STONE)) return true;
        if(itemStack.is(ItemTags.STONE_BRICKS)) return true;
        if(itemStack.is(ItemTags.COAL_ORES)) return true;
        if(itemStack.is(ItemTags.IRON_ORES)) return true;
        if(itemStack.is(ItemTags.COPPER_ORES)) return true;
        if(itemStack.is(ItemTags.DIAMOND_ORES)) return true;
        if(itemStack.is(ItemTags.EMERALD_ORES)) return true;
        if(itemStack.is(ItemTags.GOLD_ORES)) return true;
        if(itemStack.is(ItemTags.LAPIS_ORES)) return true;
        if(itemStack.is(ItemTags.LAPIS_ORES)) return true;

        if(itemStack.is(ItemTags.DIRT)) return true;
        if(itemStack.getItem() instanceof BlockItem blockItem && blockItem.getBlock().defaultBlockState().is(BlockTags.BASE_STONE_OVERWORLD)) return true;
        return false;
    }

    @Override
    public AbstractWorkAreaEntity getCurrentWorkArea() {
        return currentMiningArea;
    }

    public boolean shouldIgnoreBlock(BlockState blockState) {
        ResourceLocation id = ForgeRegistries.BLOCKS.getKey(blockState.getBlock());
        if(id == null) return false;
        // ladders are never dug away (the way down a levels mine)
        if(blockState.is(net.minecraft.world.level.block.Blocks.LADDER)) return true;
        return (WorkersServerConfig.MinerIgnore.get().contains(id.toString()) || !canBreakBlock(blockState));
    }

    /**
     * True if the miner can break the block with a tool he carries. Not only the main hand counts: it can hold a
     * torch or nothing for a moment (placing a torch, a block without tool), and then every block would be skipped.
     */
    public boolean canBreakBlock(BlockState state){
        if (!state.requiresCorrectToolForDrops()) return true;
        if (this.getMainHandItem().isCorrectToolForDrops(state)) return true;
        return this.getInventory().hasAnyMatching(stack -> stack.isCorrectToolForDrops(state));
    }


    public void changeTool(BlockState blockState) {
        if (blockState != null) {
            if (blockState.is(BlockTags.MINEABLE_WITH_SHOVEL)) {
                switchMainHandItem(itemStack -> itemStack.getItem() instanceof ShovelItem);
            }
            else if (blockState.is(BlockTags.MINEABLE_WITH_PICKAXE)) {
                switchMainHandItem(itemStack -> itemStack.getItem() instanceof PickaxeItem);
            }
            else
                switchMainHandItem(ItemStack::isEmpty);
        }
    }
}

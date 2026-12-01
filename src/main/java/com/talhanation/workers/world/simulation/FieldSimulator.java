package com.talhanation.workers.world.simulation;

import com.talhanation.workers.entities.workarea.AbstractWorkAreaEntity;
import com.talhanation.workers.entities.workarea.CropArea;
import com.talhanation.workers.world.simulation.SimulationData.WorkerEntry;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtUtils;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.RandomSource;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.StemBlock;
import net.minecraft.world.level.block.SweetBerryBushBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.IntegerProperty;
import net.minecraft.world.phys.AABB;

import javax.annotation.Nullable;
import java.util.*;

/**
 * Fields: plants x time / growing time is what the field gives, the farmers harvest and replant as far as their
 * time goes. The growing time is read from the plants in the world ({@link Growth}), also for plants of mods.
 * When the field ticks again every plant gets the random ticks of the time away; of the ripe ones the farmers
 * harvested their share (that harvest is in the storage), those start again, the others stand ripe.
 */
public class FieldSimulator implements AreaSimulator {
    /** Ticks of a farmer for one plant: walking, harvesting, planting again. */
    private static final double TICKS_PER_PLANT = 40D;
    /** Plants asked how fast they grow. */
    private static final int SAMPLES = 8;
    /** Share of the free spots next to a melon or pumpkin stem. */
    private static final double FRUIT_SPOT = 0.5D;
    /** Sweet berries per pick (2 to 3 at the last stage). */
    private static final double BERRIES_PER_PICK = 2.5D;

    @Override
    public String id() {
        return "field";
    }

    @Override
    public boolean handles(AbstractWorkAreaEntity area) {
        return area instanceof CropArea;
    }

    @Override
    @Nullable
    public CompoundTag snapshot(AbstractWorkAreaEntity area, ServerLevel level) {
        CropArea field = (CropArea) area;
        if (field.fieldType == null) return null;
        AABB box = field.getArea();

        int cells = 0;
        Map<Block, Integer> plants = new HashMap<>();
        List<BlockPos> samples = new ArrayList<>();
        for (BlockPos pos : (Iterable<BlockPos>) BlockPos.betweenClosedStream(box)::iterator) {
            if (!level.isLoaded(pos)) continue;
            BlockState state = level.getBlockState(pos);
            boolean plant = isPlant(state);
            if (!isCell(field, level, pos, state, plant)) continue;
            cells++;
            if (plant) {
                plants.merge(state.getBlock(), 1, Integer::sum);
                if (samples.size() < SAMPLES) samples.add(pos.immutable());
            }
        }
        if (cells == 0) return null;

        Block block = plants.entrySet().stream().max(Map.Entry.comparingByValue()).map(Map.Entry::getKey).orElse(null);
        if (block == null) block = seedBlock(field.getSeedStack());
        if (block == null) return null;

        BlockState mature = Growth.mature(block.defaultBlockState());
        BlockState harvested = mature;
        int stages = Growth.maxAge(mature);
        double chance;
        if (block instanceof SweetBerryBushBlock) {
            chance = 0.2D;
            stages = Math.max(1, stages - 1); // picking puts it back to the first stage with berries
        }
        else {
            float speed = 0F;
            for (BlockPos pos : samples) speed += Growth.speed(block, level, pos);
            speed = samples.isEmpty() ? 1F : speed / samples.size();
            chance = Growth.cropChance(speed);
        }
        // light: crops only grow in daylight strength 9 or more
        if (!samples.isEmpty() && level.getRawBrightness(samples.get(0), 0) < 9) chance = 0D;
        chance = Growth.withEvent(level, samples, chance);

        double growTicks;
        if (block instanceof StemBlock stem) {
            // the stems grow up once, then every successful random tick may set a fruit next to them
            growTicks = Growth.ticksFor(level, 1, chance * FRUIT_SPOT);
            harvested = stem.getFruit().defaultBlockState();
        }
        else {
            growTicks = Growth.ticksFor(level, stages, chance);
        }
        if (growTicks <= 0D) return null;

        CompoundTag tag = new CompoundTag();
        tag.putString("Type", field.fieldType.name());
        tag.putInt("Cells", cells);
        tag.putDouble("GrowTicks", growTicks);
        tag.put("Harvest", NbtUtils.writeBlockState(harvested));
        tag.putBoolean("Replant", field.fieldType == CropArea.FieldType.CROP || field.fieldType == CropArea.FieldType.RICE);
        tag.putBoolean("Berries", block instanceof SweetBerryBushBlock);
        Item seed = block.asItem();
        if (seed != Items.AIR) tag.putString("Seed", SimulationStep.id(seed));
        return tag;
    }

    private static boolean isPlant(BlockState state) {
        return Growth.ageProperty(state) != null || state.getBlock() instanceof StemBlock;
    }

    /** A spot of the field: a stem, rice, or farmland (or tillable ground) with a plant or nothing on it. */
    private static boolean isCell(CropArea field, ServerLevel level, BlockPos pos, BlockState state, boolean plant) {
        return switch (field.fieldType) {
            case STEM -> field.isStem(state);
            case RICE -> field.isRiceCrop(state);
            default -> {
                BlockState below = level.getBlockState(pos.below());
                yield (field.isFarmland(below) || field.isTillAble(below)) && (state.isAir() || plant);
            }
        };
    }

    @Nullable
    private static Block seedBlock(ItemStack seed) {
        if (seed.getItem() instanceof net.minecraft.world.item.BlockItem blockItem) return blockItem.getBlock();
        return null;
    }

    @Override
    public void step(SimulationStep step) {
        List<WorkerEntry> farmers = step.workers("farmer");
        if (farmers.isEmpty()) return;
        CompoundTag state = step.area.state;

        double supply = state.getInt("Cells") * step.ticks / state.getDouble("GrowTicks");
        double capacity = 0D;
        for (WorkerEntry farmer : farmers) capacity += step.workTicks(farmer) / TICKS_PER_PLANT;
        int harvests = step.round(Math.min(supply, capacity) * step.efficiency);
        // for the world when the field ticks again: how long it grew and how many of the ripe plants were harvested
        CompoundTag pending = step.area.pending;
        pending.putLong("Grow", pending.getLong("Grow") + step.ticks);
        pending.putDouble("Ripe", pending.getDouble("Ripe") + supply);
        pending.putInt("Harvested", pending.getInt("Harvested") + harvests);
        step.note("plants", state.getInt("Cells"));
        step.note("growTicks", (int) state.getDouble("GrowTicks"));
        step.note("ripe", String.format(java.util.Locale.ROOT, "%.1f", supply));
        step.note("farmerCan", String.format(java.util.Locale.ROOT, "%.1f", capacity));
        step.note("harvests", harvests);
        if (harvests <= 0) return;

        WorkerEntry farmer = farmers.get(0);
        Map<Item, Integer> drops;
        if (state.getBoolean("Berries")) {
            drops = new HashMap<>();
            drops.put(Items.SWEET_BERRIES, step.round(harvests * BERRIES_PER_PICK));
        }
        else {
            BlockState harvest = NbtUtils.readBlockState(BuiltInRegistries.BLOCK.asLookup(), state.getCompound("Harvest"));
            BlockPos pos = step.area.pos.above();
            drops = step.roll(harvests, () -> Block.getDrops(harvest, step.level, pos, null));
        }

        if (state.getBoolean("Replant") && state.contains("Seed")) {
            Item seed = SimulationStep.item(state.getString("Seed"));
            if (seed != null) {
                // one seed per plant again, from the harvest first
                int missing = harvests - SimulationStep.takeFrom(drops, seed, harvests);
                if (missing > 0) step.take(farmer, seed, missing);
            }
        }
        step.storeAll(farmer, drops);
    }

    /**
     * The time away in the field: every plant gets its random ticks (its own block decides, mods and their growth
     * rules too). A plant that gets ripe was harvested with the share the farmers harvested of all ripe plants,
     * then it starts again (crops from 0, berries from 1); else it stands ripe for the farmer. Stems only grow up,
     * their fruits were harvested.
     */
    @Override
    public boolean apply(AbstractWorkAreaEntity area, CompoundTag pending, ServerLevel level) {
        CropArea field = (CropArea) area;
        long grow = pending.getLong("Grow");
        if (grow <= 0L || field.fieldType == null) return true;
        double ripe = pending.getDouble("Ripe");
        double share = ripe > 0D ? Math.min(1D, pending.getInt("Harvested") / ripe) : 0D;
        boolean replant = field.fieldType == CropArea.FieldType.CROP || field.fieldType == CropArea.FieldType.RICE;
        RandomSource random = level.getRandom();

        int plants = 0, stages = 0, harvested = 0, ripeNow = 0;
        for (BlockPos pos : (Iterable<BlockPos>) BlockPos.betweenClosedStream(field.getArea())::iterator) {
            if (!level.isLoaded(pos)) continue;
            BlockState state = level.getBlockState(pos);
            if (!isPlant(state) || !isCell(field, level, pos, state, true)) continue;
            BlockPos at = pos.immutable();
            Block block = state.getBlock();
            IntegerProperty age = Growth.ageProperty(state);
            plants++;

            int ticks = Growth.randomTicks(level, grow, random);
            for (int i = 0; i < ticks; i++) {
                if (age != null && state.getValue(age) >= Growth.maxAge(state)) {
                    // ripe: a stem would set a fruit, the others were harvested with the share of the farmers
                    if (block instanceof StemBlock || random.nextDouble() >= share) break;
                    if (block instanceof SweetBerryBushBlock) state = state.setValue(age, 1);
                    else if (replant) state = state.setValue(age, 0);
                    else break;
                    level.setBlock(at, state, 2);
                    harvested++;
                    continue;
                }
                state.randomTick(level, at, random);
                BlockState after = level.getBlockState(at);
                // turned into something else (a plant of a mod): it goes on by itself
                if (after.getBlock() != block) break;
                if (after != state) stages++;
                state = after;
            }
            if (age != null && state.getBlock() == block && state.getValue(age) >= Growth.maxAge(state)) ripeNow++;
        }
        SimulationLog.info("field {}: {} ticks of growth for {} plants, {} stages grown, {} harvested and planted again (share {}), {} ripe now",
                area.getUUID(), grow, plants, stages, harvested, String.format(java.util.Locale.ROOT, "%.2f", share), ripeNow);
        return true;
    }
}

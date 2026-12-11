package com.talhanation.workers.world.simulation;

import com.talhanation.workers.entities.workarea.AbstractWorkAreaEntity;
import com.talhanation.workers.entities.workarea.CropArea;
import com.talhanation.workers.world.simulation.SimulationData.WorkerEntry;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.NbtUtils;
import net.minecraft.nbt.Tag;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.tags.BlockTags;
import net.minecraft.util.RandomSource;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.HoeItem;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.*;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;

import javax.annotation.Nullable;
import java.util.*;

/**
 * Fields, plant by plant. When the field stops (its chunk stops ticking, or no player near) every spot of it is read
 * (see {@link WorkersSimulation#onAreaLeft}): which plant
 * stands there and how old it is, or that it is empty farmland. While it is away every plant gets its random ticks
 * and grows with the chance read from the world (vanilla formula, mods through {@link Growth}). A plant that gets
 * ripe is harvested by the farmers as far as their time goes: the loot goes into the storage or to the farmer, the
 * plant starts again (crops from 0 with a seed, berries from 1, stems lose their fruit) and grows on for the rest of
 * the time. Without a farmer the plants only grow. When the field ticks again every spot is set to the age it has in
 * the simulation; ripe ones that the farmers had no time for stand ripe. With the SimulationLog on, the owner gets a
 * report in the chat (time, harvests, what was stored).
 */
public class FieldSimulator implements AreaSimulator {
    /** Ticks of a farmer for one plant: walking, harvesting, planting again. */
    private static final double TICKS_PER_PLANT = 40D;
    /** Plants of one kind asked how fast they grow. */
    private static final int SAMPLES = 4;
    /** Share of the random ticks of a ripe stem that set a fruit (a free side next to it). */
    private static final double FRUIT_SPOT = 0.5D;
    /** Sweet berries per pick (2 to 3 at the last stage). */
    private static final double BERRIES_PER_PICK = 2.5D;
    /** Age of a spot without a plant (farmland to plant on). */
    private static final int EMPTY = -1;
    /** Age of a spot on soil that is not farmland yet: the farmer tills it with his hoe, then plants. */
    private static final int TILL = -2;
    /** Ticks of a farmer to till one block, like {@code FarmerWorkGoal.plowBlocks}. */
    private static final double TICKS_PER_PLOW = 20D;
    /** Ticks of a farmer to make the water spot in the middle (dig it out, pour the bucket). */
    private static final double TICKS_FOR_WATER = 100D;
    /** Growth speed (vanilla) in a full field of the same crop on moist and on dry farmland, for spots without a plant. */
    private static final float MOIST_FIELD_SPEED = 5F;
    private static final float DRY_FIELD_SPEED = 2F;
    /** Water spot: there is water in the middle, the farmer still has to make it, he made it in the simulation. */
    private static final int WATER_THERE = 0;
    private static final int WATER_NEEDED = 1;
    private static final int WATER_MADE = 2;

    private static final String CROP = "crop";
    private static final String BERRY = "berry";
    private static final String BUSH = "bush";
    private static final String STEM = "stem";
    private static final String RICE = "rice";

    @Override
    public String id() {
        return "field";
    }

    @Override
    public boolean handles(AbstractWorkAreaEntity area) {
        return area instanceof CropArea;
    }

    /** Plants grow without a farmer too, only harvesting and planting need him. */
    @Override
    public boolean worksWithoutWorkers() {
        return true;
    }

    /** Every block of the field and the sides of the stems are loaded: only then it is read or changed. */
    @Override
    public boolean ready(AbstractWorkAreaEntity area) {
        AABB box = area.getArea().inflate(1D, 0D, 1D);
        return area.level().hasChunksAt(BlockPos.containing(box.minX, box.minY, box.minZ), BlockPos.containing(box.maxX, box.maxY, box.maxZ));
    }

    // ------------------------------------------------------------------ snapshot

    @Override
    @Nullable
    public CompoundTag snapshot(AbstractWorkAreaEntity area, ServerLevel level) {
        CropArea field = (CropArea) area;
        if (field.fieldType == null) return null;

        List<Block> palette = new ArrayList<>();
        Map<Block, List<BlockPos>> samples = new HashMap<>();
        Block seedBlock = plantableSeed(field);
        // the water spot in the middle (not for rice): the farmer digs it out and pours water there, no plant on it
        BlockPos waterPos = field.fieldType == CropArea.FieldType.RICE ? null : field.getWaterPosCenter();
        BlockPos origin = field.getOnPos();

        List<Long> cells = new ArrayList<>();
        List<Integer> plants = new ArrayList<>();
        List<Integer> ages = new ArrayList<>();
        List<Byte> fruits = new ArrayList<>();
        for (BlockPos pos : (Iterable<BlockPos>) BlockPos.betweenClosedStream(field.getArea())::iterator) {
            BlockState state = level.getBlockState(pos);
            Block plant = null;
            int age = EMPTY;
            boolean fruit = false;
            switch (field.fieldType) {
                case STEM -> {
                    if (state.getBlock() instanceof StemBlock) {
                        plant = state.getBlock();
                        age = Growth.age(state);
                    }
                    else if (state.getBlock() instanceof AttachedStemBlock) {
                        // a ripe stem with its fruit next to it
                        BlockState grown = level.getBlockState(pos.relative(state.getValue(AttachedStemBlock.FACING)));
                        if (!(grown.getBlock() instanceof StemGrownBlock fruitBlock)) continue;
                        plant = fruitBlock.getStem();
                        age = Growth.maxAge(plant.defaultBlockState());
                        fruit = true;
                    }
                    // the stem rows (columns 2, 3, 7, 8 like CropArea.scanPlantArea): farmland to plant, soil to till
                    else if (seedBlock != null && state.isAir() && isStemColumn(field, origin, pos) && !pos.below().equals(waterPos)) {
                        BlockState below = level.getBlockState(pos.below());
                        if (field.isFarmland(below)) age = EMPTY;
                        else if (field.isTillAble(below)) age = TILL;
                        else continue;
                    }
                    else continue;
                }
                case RICE -> {
                    if (!field.isRiceCrop(state) || Growth.ageProperty(state) == null) continue;
                    plant = state.getBlock();
                    age = Growth.age(state);
                }
                default -> {
                    BlockState below = level.getBlockState(pos.below());
                    if (Growth.ageProperty(state) != null && (field.isFarmland(below) || field.isTillAble(below))) {
                        plant = state.getBlock();
                        age = Growth.age(state);
                    }
                    // empty farmland: the farmer plants the seed of the field there; soil: he tills it first
                    else if (state.isAir() && seedBlock != null && !pos.below().equals(waterPos)) {
                        if (field.isFarmland(below)) age = EMPTY;
                        else if (field.isTillAble(below)) age = TILL;
                        else continue;
                    }
                    else continue;
                }
            }
            Block block = plant != null ? plant : seedBlock;
            int index = palette.indexOf(block);
            if (index < 0) {
                index = palette.size();
                palette.add(block);
            }
            List<BlockPos> list = samples.computeIfAbsent(block, b -> new ArrayList<>());
            if (plant != null && list.size() < SAMPLES) list.add(pos.immutable());

            cells.add(pos.asLong());
            plants.add(index);
            ages.add(age);
            fruits.add((byte) (fruit ? 1 : 0));
        }
        if (cells.isEmpty()) return null;

        ListTag paletteTag = new ListTag();
        for (Block block : palette) {
            List<BlockPos> list = samples.getOrDefault(block, List.of());
            if (list.isEmpty()) {
                // only empty spots of this plant: how fast it would grow on the first of them
                for (int i = 0; i < cells.size() && list.isEmpty(); i++) {
                    if (palette.get(plants.get(i)) == block) list = List.of(BlockPos.of(cells.get(i)));
                }
                CompoundTag plantTag = plantTag(field, level, block, list, false);
                // no plant of it stands yet (a new field): it grows like in a full field once it is planted, on
                // moist or on dry farmland (the soil under the air there says nothing about that)
                if (plantTag.getDouble("Chance") > 0D && !plantTag.getString("Kind").equals(BERRY)) {
                    plantTag.putDouble("MoistChance", Growth.cropChance(MOIST_FIELD_SPEED));
                    plantTag.putDouble("DryChance", Growth.cropChance(DRY_FIELD_SPEED));
                }
                paletteTag.add(plantTag);
            }
            else paletteTag.add(plantTag(field, level, block, list, true));
        }

        CompoundTag tag = new CompoundTag();
        tag.putString("Type", field.fieldType.name());
        tag.put("Palette", paletteTag);
        tag.putLongArray("Cells", cells.stream().mapToLong(Long::longValue).toArray());
        tag.putIntArray("Plants", plants.stream().mapToInt(Integer::intValue).toArray());
        tag.putIntArray("Ages", ages.stream().mapToInt(Integer::intValue).toArray());
        byte[] fruitArray = new byte[fruits.size()];
        for (int i = 0; i < fruitArray.length; i++) fruitArray[i] = fruits.get(i);
        tag.putByteArray("Fruits", fruitArray);
        // spots the simulation harvested or planted since this read: the world takes their age as it is
        tag.putByteArray("Picked", new byte[cells.size()]);
        // spots the simulation tilled: farmland under them when it ticks again
        tag.putByteArray("Tilled", new byte[cells.size()]);
        if (waterPos != null) {
            tag.putLong("WaterPos", waterPos.asLong());
            tag.putInt("Water", level.getFluidState(waterPos).isSource() && level.getFluidState(waterPos).is(net.minecraft.tags.FluidTags.WATER) ? WATER_THERE : WATER_NEEDED);
        }
        else tag.putInt("Water", WATER_THERE);
        tag.putBoolean("Moist", hasWaterNear(level, field.getArea()));
        return tag;
    }

    /** The block of the seed of the field if the farmer plants it on empty farmland, else null. */
    @Nullable
    private static Block plantableSeed(CropArea field) {
        ItemStack seed = field.getSeedStack();
        if (!(seed.getItem() instanceof BlockItem blockItem)) return null;
        Block block = blockItem.getBlock();
        if (field.fieldType == CropArea.FieldType.STEM) return block instanceof StemBlock ? block : null;
        if (field.fieldType != CropArea.FieldType.CROP && field.fieldType != CropArea.FieldType.BUSH) return null;
        if (block instanceof StemBlock || Growth.ageProperty(block.defaultBlockState()) == null) return null;
        return block;
    }

    /** The rows of a stem field the farmer tills and plants, like {@code CropArea.getColumnIndex}: 2, 3, 7 and 8. */
    private static boolean isStemColumn(CropArea field, BlockPos origin, BlockPos pos) {
        int dx = Math.abs(pos.getX() - origin.getX());
        int dz = Math.abs(pos.getZ() - origin.getZ());
        int col = switch (field.getFacing()) {
            case NORTH -> dx + 1;
            case SOUTH -> (8 - dx) + 1;
            case WEST -> dz + 1;
            case EAST -> (8 - dz) + 1;
            default -> 0;
        };
        return col == 2 || col == 3 || col == 7 || col == 8;
    }

    /** Water near the soil of the field that keeps farmland moist (vanilla: 4 blocks to the side, its level or one up). */
    private static boolean hasWaterNear(ServerLevel level, AABB box) {
        int y = (int) Math.floor(box.minY);
        for (BlockPos pos : BlockPos.betweenClosed((int) Math.floor(box.minX) - 4, y, (int) Math.floor(box.minZ) - 4,
                (int) Math.floor(box.maxX) + 4, y + 1, (int) Math.floor(box.maxZ) + 4)) {
            if (level.isLoaded(pos) && level.getFluidState(pos).is(net.minecraft.tags.FluidTags.WATER)) return true;
        }
        return false;
    }

    /** How a kind of plant grows and what its harvest gives, read from the plants in the world. */
    private static CompoundTag plantTag(CropArea field, ServerLevel level, Block block, List<BlockPos> samples, boolean standing) {
        String kind = kindOf(field, block);
        BlockState mature = Growth.mature(block.defaultBlockState());

        double chance;
        if (block instanceof SweetBerryBushBlock) chance = 0.2D;
        else {
            float speed = 0F;
            for (BlockPos pos : samples) speed += Growth.speed(block, level, pos);
            speed = samples.isEmpty() ? 1F : speed / samples.size();
            chance = Growth.cropChance(speed);
        }
        // light: plants only grow in daylight strength 9 or more
        if (!samples.isEmpty() && level.getRawBrightness(samples.get(0), 0) < 9) chance = 0D;
        if (standing) chance = Growth.withEvent(level, samples, chance);

        CompoundTag tag = new CompoundTag();
        tag.putString("Block", BuiltInRegistries.BLOCK.getKey(block).toString());
        tag.putString("Kind", kind);
        tag.putInt("Max", Growth.maxAge(mature));
        tag.putDouble("Chance", chance);
        tag.putInt("Reset", kind.equals(BERRY) ? 1 : 0);
        if (block instanceof StemBlock stem) tag.put("Harvest", NbtUtils.writeBlockState(stem.getFruit().defaultBlockState()));
        else if (!kind.equals(BERRY) && !kind.equals(RICE)) tag.put("Harvest", NbtUtils.writeBlockState(mature));
        Item seed = block.asItem();
        if (seed != Items.AIR) tag.putString("Seed", SimulationStep.id(seed));
        return tag;
    }

    private static String kindOf(CropArea field, Block block) {
        if (block instanceof SweetBerryBushBlock) return BERRY;
        if (block instanceof StemBlock) return STEM;
        if (field.fieldType == CropArea.FieldType.RICE) return RICE;
        if (field.fieldType == CropArea.FieldType.BUSH) return BUSH;
        return CROP;
    }

    /** A kind of plant of the field as the simulation uses it. */
    private static class Plant {
        @Nullable Block block;
        String kind = CROP;
        int max;
        double chance;
        int reset;
        @Nullable BlockState harvest;
        @Nullable Item seed;
        /** Growth of a new field (no plant of it stood yet) on moist and dry farmland, -1 = the chance is read. */
        double moistChance = -1D;
        double dryChance = -1D;

        boolean replant() {
            return kind.equals(CROP) && seed != null;
        }

        /** Stems are ripe with a fruit, rice is harvested by the farmer online only (the panicles). */
        boolean isRipe(int age, byte fruit) {
            if (kind.equals(STEM)) return fruit != 0;
            if (kind.equals(RICE)) return false;
            return age >= max;
        }
    }

    private static List<Plant> readPalette(CompoundTag state) {
        List<Plant> palette = new ArrayList<>();
        for (Tag t : state.getList("Palette", Tag.TAG_COMPOUND)) {
            CompoundTag tag = (CompoundTag) t;
            Plant plant = new Plant();
            Block block = BuiltInRegistries.BLOCK.get(new ResourceLocation(tag.getString("Block")));
            plant.block = block == Blocks.AIR ? null : block;
            plant.kind = tag.getString("Kind");
            plant.max = tag.getInt("Max");
            plant.chance = tag.getDouble("Chance");
            plant.reset = tag.getInt("Reset");
            if (tag.contains("Harvest")) plant.harvest = NbtUtils.readBlockState(BuiltInRegistries.BLOCK.asLookup(), tag.getCompound("Harvest"));
            if (tag.contains("Seed")) plant.seed = SimulationStep.item(tag.getString("Seed"));
            if (tag.contains("MoistChance")) {
                plant.moistChance = tag.getDouble("MoistChance");
                plant.dryChance = tag.getDouble("DryChance");
            }
            palette.add(plant);
        }
        return palette;
    }

    // ------------------------------------------------------------------ step

    @Override
    public void step(SimulationStep step) {
        List<WorkerEntry> farmers = step.workers("farmer");
        CompoundTag state = step.area.state;
        List<Plant> palette = readPalette(state);
        long[] cells = state.getLongArray("Cells");
        int[] plants = state.getIntArray("Plants");
        int[] ages = state.getIntArray("Ages");
        byte[] fruits = state.getByteArray("Fruits");
        byte[] picked = state.getByteArray("Picked");
        int size = cells.length;
        if (palette.isEmpty() || plants.length != size || ages.length != size || fruits.length != size || picked.length != size) return;
        byte[] tilled = state.getByteArray("Tilled");
        if (tilled.length != size) tilled = new byte[size];

        // the farmers one after the other, each with his time (40 ticks a plant), his seeds and his storage;
        // without a farmer it only grows
        SimulationStep.Crew crew = step.crew(farmers, 1D);
        double capacity = crew.left() / TICKS_PER_PLANT;

        RandomSource random = step.random;
        // random ticks of this step with the randomTickSpeed of each of its ticks
        double randomTicks = step.randomTicksPerBlock();
        // per farmer: his harvests per plant kind, the spots he needs a seed for (planted again or new), per seed
        Map<WorkerEntry, int[]> harvests = new LinkedHashMap<>();
        Map<WorkerEntry, Map<Item, List<Integer>>> needSeed = new LinkedHashMap<>();
        int grown = 0, planted = 0, ripeLeft = 0, plowed = 0;
        Set<String> waits = new TreeSet<>();

        // the water spot in the middle first, like online: with a water bucket, or an empty one he fills at a water
        if (state.getInt("Water") == WATER_NEEDED && !crew.isEmpty()) {
            WorkerEntry farmer = crew.take(TICKS_FOR_WATER);
            if (farmer != null) {
                if (step.take(farmer, Items.WATER_BUCKET, 1) > 0) {
                    step.addToWorker(farmer, new ItemStack(Items.BUCKET));
                    state.putInt("Water", WATER_MADE);
                }
                else if (step.available(farmer, Items.BUCKET) > 0) state.putInt("Water", WATER_MADE);
                else {
                    crew.refund(farmer, TICKS_FOR_WATER);
                    waits.add("a bucket");
                }
            }
        }
        // new fields grow like on moist farmland when there is water near or he made the water spot
        boolean moist = state.getBoolean("Moist") || state.getInt("Water") == WATER_MADE;
        for (Plant plant : palette) if (plant.moistChance >= 0D) plant.chance = moist ? plant.moistChance : plant.dryChance;

        for (int i = 0; i < size; i++) {
            if (plants[i] < 0 || plants[i] >= palette.size()) continue;
            Plant plant = palette.get(plants[i]);
            if (plant.block == null) continue;

            if (ages[i] == TILL) {
                // soil: he tills it with his hoe (one use each), then it is farmland to plant on
                WorkerEntry next = crew.peek();
                if (next == null) continue;
                if (step.toolOrFetch(next, stack -> stack.getItem() instanceof HoeItem) == null) {
                    waits.add("a hoe");
                    continue;
                }
                WorkerEntry farmer = crew.take(TICKS_PER_PLOW);
                if (farmer == null) continue;
                if (step.useTool(farmer, stack -> stack.getItem() instanceof HoeItem, 1) <= 0) {
                    crew.refund(farmer, TICKS_PER_PLOW);
                    waits.add("a hoe");
                    continue;
                }
                ages[i] = EMPTY;
                tilled[i] = 1;
                plowed++;
            }

            if (ages[i] == EMPTY) {
                // empty farmland: the farmer plants it if he has the time and a seed
                if (plant.seed == null) continue;
                WorkerEntry farmer = crew.take(TICKS_PER_PLANT);
                if (farmer == null) continue;
                ages[i] = 0;
                fruits[i] = 0;
                picked[i] = 1;
                needSeed.computeIfAbsent(farmer, f -> new LinkedHashMap<>()).computeIfAbsent(plant.seed, item -> new ArrayList<>()).add(i);
                planted++;
            }

            int ticks = Growth.randomTicks(randomTicks, random);
            for (int t = 0; ; t++) {
                if (plant.isRipe(ages[i], fruits[i])) {
                    // no time left: it stands ripe until the farmer comes
                    WorkerEntry farmer = crew.take(TICKS_PER_PLANT);
                    if (farmer == null) break;
                    harvests.computeIfAbsent(farmer, f -> new int[palette.size()])[plants[i]]++;
                    picked[i] = 1;
                    if (plant.kind.equals(STEM)) fruits[i] = 0;
                    else ages[i] = plant.reset;
                    if (plant.replant()) needSeed.computeIfAbsent(farmer, f -> new LinkedHashMap<>()).computeIfAbsent(plant.seed, item -> new ArrayList<>()).add(i);
                }
                if (t >= ticks) break;
                if (grow(plant, i, ages, fruits, random)) grown++;
            }
            if (plant.isRipe(ages[i], fruits[i])) ripeLeft++;
        }

        // per farmer: the loot of his harvests, his seeds for planting again come out of it first, then from him
        // and his storage; of what is left the share of the offline efficiency reaches his storage
        BlockPos at = step.area.pos.above();
        int noSeed = 0;
        Set<WorkerEntry> workedHere = new LinkedHashSet<>(harvests.keySet());
        workedHere.addAll(needSeed.keySet());
        for (WorkerEntry farmer : workedHere) {
            Map<Item, Integer> drops = new HashMap<>();
            int[] his = harvests.getOrDefault(farmer, new int[palette.size()]);
            for (int p = 0; p < palette.size(); p++) {
                if (his[p] <= 0) continue;
                Plant plant = palette.get(p);
                if (plant.kind.equals(BERRY)) {
                    drops.merge(Items.SWEET_BERRIES, step.round(his[p] * BERRIES_PER_PICK), Integer::sum);
                }
                else if (plant.harvest != null) {
                    BlockState harvest = plant.harvest;
                    step.roll(his[p], () -> Block.getDrops(harvest, step.level, at, null)).forEach((item, amount) -> drops.merge(item, amount, Integer::sum));
                }
            }
            for (Map.Entry<Item, List<Integer>> need : needSeed.getOrDefault(farmer, Map.of()).entrySet()) {
                List<Integer> spots = need.getValue();
                int got = SimulationStep.takeFrom(drops, need.getKey(), spots.size());
                if (got < spots.size()) got += step.take(farmer, need.getKey(), spots.size() - got);
                // no seed for the rest: those spots stay empty
                for (int k = spots.size() - 1; k >= got; k--) {
                    ages[spots.get(k)] = EMPTY;
                    fruits[spots.get(k)] = 0;
                    noSeed++;
                }
            }
            Map<Item, Integer> stored = new HashMap<>();
            for (Map.Entry<Item, Integer> drop : drops.entrySet()) {
                int amount = step.round(drop.getValue() * step.efficiency);
                if (amount > 0) stored.put(drop.getKey(), amount);
            }
            if (!stored.isEmpty()) step.storeAll(farmer, stored);
        }
        // the time the farmers did not need goes to their other fields
        crew.giveBack();

        state.putIntArray("Ages", ages);
        state.putByteArray("Fruits", fruits);
        state.putByteArray("Picked", picked);
        state.putByteArray("Tilled", tilled);

        int harvested = 0;
        for (int[] his : harvests.values()) harvested += Arrays.stream(his).sum();
        CompoundTag pending = step.area.pending;
        // the field as it is now, put into the world when it ticks again
        if (grown > 0 || harvested > 0 || planted > 0 || plowed > 0 || state.getInt("Water") == WATER_MADE) pending.put("Field", state.copy());
        // for the report when it ticks again
        SimulationLog.track(step, farmers, randomTicks);
        pending.putInt("Harvested", pending.getInt("Harvested") + harvested);
        pending.putInt("Planted", pending.getInt("Planted") + planted);
        pending.putInt("NoSeed", pending.getInt("NoSeed") + noSeed);
        pending.putInt("Plowed", pending.getInt("Plowed") + plowed);
        if (!waits.isEmpty()) pending.putString("Waits", String.join(", ", waits));
        else pending.remove("Waits");

        step.note("spots", size);
        step.note("randomTicks", String.format(Locale.ROOT, "%.1f", randomTicks));
        step.note("farmerCan", String.format(Locale.ROOT, "%.1f", capacity));
        step.note("stagesGrown", grown);
        step.note("harvests", harvested);
        step.note("planted", planted);
        step.note("noSeed", noSeed);
        step.note("plowed", plowed);
        step.note("water", state.getInt("Water"));
        step.note("ripeLeft", ripeLeft);
        step.note("waits", waits.isEmpty() ? "-" : String.join(", ", waits));
    }

    /** One random tick of the plant: a stage more, or a fruit next to a ripe stem. */
    private static boolean grow(Plant plant, int i, int[] ages, byte[] fruits, RandomSource random) {
        if (ages[i] < plant.max) {
            if (random.nextDouble() >= plant.chance) return false;
            ages[i]++;
            return true;
        }
        if (plant.kind.equals(STEM) && fruits[i] == 0 && random.nextDouble() < plant.chance * FRUIT_SPOT) {
            fruits[i] = 1;
            return true;
        }
        return false;
    }

    // ------------------------------------------------------------------ apply

    /**
     * Every spot gets the age it has in the simulation. A spot the simulation did not harvest keeps a higher age of
     * the world (it grew on its own); harvested ones without a seed are cleared, new ones are planted. Stems: the
     * fruits the farmers harvested are taken away, new fruits are set next to them.
     */
    @Override
    public boolean apply(AbstractWorkAreaEntity area, CompoundTag pending, ServerLevel level) {
        int[] result = pending.contains("Field") ? applyField((CropArea) area, pending.getCompound("Field"), level) : new int[6];
        SimulationLog.info("field {}: {} ticks of growth, {} harvests, {} planted | world: {} spots set to their age, {} planted, {} cleared (no seed), fruits {} taken {} set, {} ripe now",
                area.getUUID(), pending.getLong("Time"), pending.getInt("Harvested"), pending.getInt("Planted"),
                result[0], result[1], result[2], result[3], result[4], result[5]);
        SimulationLog.report(area, pending, level, "field", String.format(Locale.ROOT, "harvested %d, tilled %d, planted %d, no seed %d, ripe now %d",
                pending.getInt("Harvested"), pending.getInt("Plowed"), pending.getInt("Planted"), pending.getInt("NoSeed"), result[5]),
                pending.contains("Waits") ? "stopped, waits for " + pending.getString("Waits") : "no stop");
        return true;
    }

    /** Puts the field of the simulation into the world. @return changed, planted, cleared, fruits taken, fruits set, ripe now */
    private static int[] applyField(CropArea field, CompoundTag state, ServerLevel level) {
        List<Plant> palette = readPalette(state);
        long[] cells = state.getLongArray("Cells");
        int[] plants = state.getIntArray("Plants");
        int[] ages = state.getIntArray("Ages");
        byte[] fruits = state.getByteArray("Fruits");
        byte[] picked = state.getByteArray("Picked");
        int size = cells.length;
        if (palette.isEmpty() || plants.length != size || ages.length != size || fruits.length != size || picked.length != size) return new int[6];
        RandomSource random = level.getRandom();
        byte[] tilled = state.getByteArray("Tilled");
        if (tilled.length != size) tilled = new byte[size];

        // the water spot he made: dug out and filled (what was there is his, like online)
        if (state.getInt("Water") == WATER_MADE && state.contains("WaterPos")) {
            BlockPos waterPos = BlockPos.of(state.getLong("WaterPos"));
            if (level.isLoaded(waterPos) && !level.dimensionType().ultraWarm() && !level.getFluidState(waterPos).is(net.minecraft.tags.FluidTags.WATER)) {
                level.setBlock(waterPos, Blocks.WATER.defaultBlockState(), Block.UPDATE_ALL);
            }
        }

        int changed = 0, planted = 0, cleared = 0, fruitsSet = 0, fruitsTaken = 0, ripeNow = 0;
        for (int i = 0; i < size; i++) {
            if (plants[i] < 0 || plants[i] >= palette.size()) continue;
            Plant plant = palette.get(plants[i]);
            if (plant.block == null) continue;
            BlockPos pos = BlockPos.of(cells[i]);
            if (!level.isLoaded(pos)) continue;
            // tilled in the simulation: farmland under the spot (moist when there is water near)
            if (tilled[i] != 0 && level.isLoaded(pos.below()) && field.isTillAble(level.getBlockState(pos.below())) && level.getBlockState(pos).isAir()) {
                level.setBlock(pos.below(), Blocks.FARMLAND.defaultBlockState(), Block.UPDATE_ALL);
            }
            BlockState world = level.getBlockState(pos);
            boolean wasPicked = picked[i] != 0;

            if (ages[i] == EMPTY) {
                // harvested without a seed to plant again
                if (wasPicked && world.is(plant.block)) {
                    level.setBlock(pos, Blocks.AIR.defaultBlockState(), Block.UPDATE_ALL);
                    cleared++;
                }
                continue;
            }

            if (plant.kind.equals(STEM) && plant.block instanceof StemBlock stem) {
                if (world.getBlock() instanceof AttachedStemBlock) {
                    // the fruit is there: the farmers harvested it, the stem turns back by itself
                    if (fruits[i] == 0) {
                        BlockPos fruitPos = pos.relative(world.getValue(AttachedStemBlock.FACING));
                        if (level.getBlockState(fruitPos).is(stem.getFruit())) {
                            level.setBlock(fruitPos, Blocks.AIR.defaultBlockState(), Block.UPDATE_ALL);
                            fruitsTaken++;
                        }
                    }
                    else ripeNow++;
                    continue;
                }
                if (!world.is(stem)) continue;
                int now = Growth.age(world);
                int target = Math.max(ages[i], now);
                if (target != now) {
                    level.setBlock(pos, Growth.withAge(world, target), Block.UPDATE_CLIENTS);
                    changed++;
                }
                if (fruits[i] != 0 && target >= plant.max) {
                    if (placeFruit(level, pos, stem, random)) fruitsSet++;
                    ripeNow++;
                }
                continue;
            }

            if (world.is(plant.block)) {
                int now = Growth.age(world);
                // harvested in the simulation: its age; else it may have grown more in the world
                int target = wasPicked ? ages[i] : Math.max(ages[i], now);
                if (target != now) {
                    level.setBlock(pos, Growth.withAge(world, target), Block.UPDATE_CLIENTS);
                    changed++;
                }
                if (target >= plant.max) ripeNow++;
            }
            else if (wasPicked && world.isAir() && field.isFarmland(level.getBlockState(pos.below()))) {
                // planted in the simulation
                BlockState plantState = Growth.withAge(plant.block.defaultBlockState(), ages[i]);
                if (plantState.canSurvive(level, pos)) {
                    level.setBlock(pos, plantState, Block.UPDATE_ALL);
                    planted++;
                    if (ages[i] >= plant.max) ripeNow++;
                }
            }
        }
        return new int[]{changed, planted, cleared, fruitsTaken, fruitsSet, ripeNow};
    }

    /** Sets a fruit next to the ripe stem like vanilla does it: a free side with farmland or dirt below. */
    private static boolean placeFruit(ServerLevel level, BlockPos pos, StemBlock stem, RandomSource random) {
        int start = random.nextInt(4);
        for (int k = 0; k < 4; k++) {
            Direction side = Direction.from2DDataValue((start + k) & 3);
            BlockPos fruitPos = pos.relative(side);
            BlockState soil = level.getBlockState(fruitPos.below());
            if (!level.isEmptyBlock(fruitPos) || !(soil.getBlock() instanceof FarmBlock || soil.is(BlockTags.DIRT))) continue;
            StemGrownBlock fruit = stem.getFruit();
            level.setBlockAndUpdate(fruitPos, fruit.defaultBlockState());
            level.setBlockAndUpdate(pos, fruit.getAttachedStem().defaultBlockState().setValue(AttachedStemBlock.FACING, side));
            return true;
        }
        return false;
    }
}

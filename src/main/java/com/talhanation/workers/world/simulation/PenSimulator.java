package com.talhanation.workers.world.simulation;

import com.talhanation.workers.entities.workarea.AbstractWorkAreaEntity;
import com.talhanation.workers.entities.workarea.AnimalPenArea;
import com.talhanation.workers.world.simulation.SimulationData.WorkerEntry;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.animal.Animal;
import net.minecraft.world.entity.animal.Sheep;
import net.minecraft.world.item.*;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.storage.loot.LootParams;
import net.minecraft.world.level.storage.loot.LootTable;
import net.minecraft.world.level.storage.loot.parameters.LootContextParamSets;
import net.minecraft.world.level.storage.loot.parameters.LootContextParams;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;

import javax.annotation.Nullable;
import java.util.*;

/**
 * Animal pen: the animals are counted out of the world. Babies grow up after 24000 ticks, pairs of adults get a
 * baby every {@link #BREED_TICKS} with two of the breed item from the storage, what is above the maximum is
 * slaughtered, eggs, milk and wool are collected. When the pen ticks again, babies are put in and slaughtered
 * animals taken out, so the pen has as many animals as were counted.
 */
public class PenSimulator implements AreaSimulator {
    /** Vanilla love cooldown of an animal after breeding. */
    private static final long BREED_TICKS = 6000L;
    private static final int BABY_AGE = -24000;
    /** Ticks of the animal farmer for breeding a pair, slaughtering, milking or shearing an animal. */
    private static final double ACTION_TICKS = 60D;
    /** A chicken lays an egg every 6000 to 12000 ticks. */
    private static final double EGG_TICKS = 9000D;
    /** A cow can be milked whenever the farmer comes, he comes about this often. */
    private static final double MILK_TICKS = 6000D;
    /** A sheep eats grass and grows its wool again in about this time. */
    private static final double WOOL_TICKS = 2400D;
    private static final double WOOL_PER_SHEAR = 2D;
    /** Animals put into the pen per tick of the area at most. */
    private static final int SPAWN_PER_CALL = 16;

    @Override
    public String id() {
        return "pen";
    }

    @Override
    public boolean handles(AbstractWorkAreaEntity area) {
        return area instanceof AnimalPenArea;
    }

    @Override
    @Nullable
    public CompoundTag snapshot(AbstractWorkAreaEntity area, ServerLevel level) {
        AnimalPenArea pen = (AnimalPenArea) area;
        List<Animal> animals = level.getEntitiesOfClass(Animal.class, pen.getArea(), pen::isCorrectAnimal);
        Map<EntityType<?>, Integer> types = new HashMap<>();
        int adults = 0;
        List<Integer> babies = new ArrayList<>();
        Map<String, Integer> colors = new HashMap<>();
        for (Animal animal : animals) {
            types.merge(animal.getType(), 1, Integer::sum);
            if (animal.isBaby()) babies.add(Math.min(-1, animal.getAge()));
            else adults++;
            if (animal instanceof Sheep sheep) colors.merge(sheep.getColor().getName(), 1, Integer::sum);
        }
        EntityType<?> type = types.entrySet().stream().max(Map.Entry.comparingByValue()).map(Map.Entry::getKey).orElse(null);
        if (type == null) return null;

        CompoundTag tag = new CompoundTag();
        tag.putString("Entity", BuiltInRegistries.ENTITY_TYPE.getKey(type).toString());
        tag.putString("Kind", pen.getAnimalType().name());
        tag.putInt("Adults", adults);
        tag.putIntArray("Babies", babies.stream().mapToInt(Integer::intValue).toArray());
        tag.putInt("Max", pen.getMaxAnimals());
        tag.putBoolean("Breed", pen.getBreed());
        tag.putBoolean("Slaughter", pen.getSlaughter());
        tag.putBoolean("Special", pen.getSpecial());
        tag.putString("BreedItem", SimulationStep.id(pen.getAnimalType().getBreedItem()));
        colors.entrySet().stream().max(Map.Entry.comparingByValue()).ifPresent(color -> tag.putString("Color", color.getKey()));
        return tag;
    }

    @Override
    public void step(SimulationStep step) {
        List<WorkerEntry> farmers = step.workers("animalfarmer");
        if (farmers.isEmpty()) return;
        CompoundTag state = step.area.state;
        WorkerEntry farmer = farmers.get(0);
        long ticks = step.ticks;

        double actions = 0D;
        for (WorkerEntry worker : farmers) actions += step.workTicks(worker) / ACTION_TICKS;
        actions *= step.efficiency;

        // the babies grow up
        int adults = state.getInt("Adults");
        step.note("before", adults + " adults/" + state.getIntArray("Babies").length + " babies");
        List<Integer> babies = new ArrayList<>();
        for (int age : state.getIntArray("Babies")) {
            long grown = age + ticks;
            if (grown >= 0) adults++;
            else babies.add((int) grown);
        }

        // breeding: a baby per pair and cooldown, two breed items each
        int max = state.getInt("Max");
        if (state.getBoolean("Breed") && adults >= 2) {
            int births = step.round((adults / 2) * (double) ticks / BREED_TICKS * step.efficiency);
            if (!state.getBoolean("Slaughter")) births = Math.min(births, Math.max(0, max - adults - babies.size()));
            births = (int) Math.min(births, actions);
            Item breedItem = SimulationStep.item(state.getString("BreedItem"));
            if (breedItem != null && births > 0) births = step.take(farmer, breedItem, births * 2) / 2;
            actions -= births;
            step.note("births", births);
            for (int i = 0; i < births; i++) {
                // born somewhen in this step
                long age = BABY_AGE + (long) (step.random.nextDouble() * ticks);
                if (age >= 0) adults++;
                else babies.add((int) age);
            }
        }

        // slaughter what is above the maximum
        if (state.getBoolean("Slaughter") && adults + babies.size() > max && adults > 0) {
            int kill = (int) Math.min(Math.min(adults, adults + babies.size() - max), Math.max(0D, actions));
            step.note("slaughtered", kill);
            if (kill > 0) {
                adults -= kill;
                actions -= kill;
                if (step.tool(farmer, stack -> stack.getItem() instanceof SwordItem || stack.getItem() instanceof AxeItem) != null) {
                    step.useTool(farmer, stack -> stack.getItem() instanceof SwordItem || stack.getItem() instanceof AxeItem, kill);
                }
                Entity body = createAnimal(step.level, state.getString("Entity"));
                if (body != null) {
                    body.moveTo(Vec3.atCenterOf(step.area.pos));
                    LootTable table = step.server.getLootData().getLootTable(((Animal) body).getLootTable());
                    step.storeAll(farmer, step.roll(kill, () -> table.getRandomItems(new LootParams.Builder(step.level)
                            .withParameter(LootContextParams.THIS_ENTITY, body)
                            .withParameter(LootContextParams.ORIGIN, body.position())
                            .withParameter(LootContextParams.DAMAGE_SOURCE, step.level.damageSources().generic())
                            .create(LootContextParamSets.ENTITY))));
                }
            }
        }

        // eggs, milk, wool
        if (state.getBoolean("Special") && adults > 0 && actions > 0) special(step, farmer, state, adults, actions);

        state.putInt("Adults", adults);
        state.putIntArray("Babies", babies.stream().mapToInt(Integer::intValue).toArray());
        step.note("after", adults + " adults/" + babies.size() + " babies");
        CompoundTag pending = step.area.pending;
        pending.putInt("Adults", adults);
        pending.putIntArray("Babies", babies.stream().mapToInt(Integer::intValue).toArray());
        pending.putString("Entity", state.getString("Entity"));
    }

    private static void special(SimulationStep step, WorkerEntry farmer, CompoundTag state, int adults, double actions) {
        switch (state.getString("Kind")) {
            case "CHICKEN" -> {
                int eggs = step.round(adults * step.ticks / EGG_TICKS * step.efficiency);
                step.store(farmer, new ItemStack(Items.EGG, Math.min(eggs, 64 * 16)));
            }
            case "COW" -> {
                int milk = (int) Math.min(step.round(adults * step.ticks / MILK_TICKS * step.efficiency), actions);
                milk = step.take(farmer, Items.BUCKET, milk);
                for (int i = 0; i < milk; i++) step.store(farmer, new ItemStack(Items.MILK_BUCKET));
            }
            case "SHEEP" -> {
                int shears = (int) Math.min(step.round(adults * step.ticks / WOOL_TICKS * step.efficiency), actions);
                if (step.tool(farmer, stack -> stack.getItem() instanceof ShearsItem) == null) return;
                shears = step.useTool(farmer, stack -> stack.getItem() instanceof ShearsItem, shears);
                Item wool = BuiltInRegistries.ITEM.get(new ResourceLocation("minecraft", state.getString("Color").isEmpty() ? "white_wool" : state.getString("Color") + "_wool"));
                if (wool != Items.AIR) step.storeAll(farmer, Map.of(wool, step.round(shears * WOOL_PER_SHEAR)));
            }
            default -> {
            }
        }
    }

    @Nullable
    private static Entity createAnimal(ServerLevel level, String id) {
        EntityType<?> type = BuiltInRegistries.ENTITY_TYPE.get(new ResourceLocation(id));
        Entity entity = type.create(level);
        return entity instanceof Animal ? entity : null;
    }

    @Override
    public boolean apply(AbstractWorkAreaEntity area, CompoundTag pending, ServerLevel level) {
        AnimalPenArea pen = (AnimalPenArea) area;
        int removedLog = 0;
        AABB box = pen.getArea();
        List<Animal> animals = level.getEntitiesOfClass(Animal.class, box, pen::isCorrectAnimal);
        List<Animal> adults = new ArrayList<>();
        List<Animal> babies = new ArrayList<>();
        for (Animal animal : animals) (animal.isBaby() ? babies : adults).add(animal);

        int wantAdults = pending.getInt("Adults");
        int[] wantBabies = pending.getIntArray("Babies");
        int spawned = 0;

        // babies: the ages of the count, the ones that grew up are adults now
        for (int i = 0; i < babies.size(); i++) {
            if (i < wantBabies.length) babies.get(i).setAge(wantBabies[i]);
            else babies.get(i).setAge(0);
        }
        int adultsNow = adults.size() + Math.max(0, babies.size() - wantBabies.length);
        // slaughtered: out of the pen (the drops are in the storage already)
        for (int i = 0; i < adults.size() && adultsNow > wantAdults; i++) {
            adults.get(i).discard();
            adultsNow--;
            removedLog++;
        }
        for (int i = babies.size(); i < wantBabies.length && spawned < SPAWN_PER_CALL; i++, spawned++) {
            spawn(level, box, pending.getString("Entity"), wantBabies[i]);
        }
        for (; adultsNow < wantAdults && spawned < SPAWN_PER_CALL; adultsNow++, spawned++) {
            spawn(level, box, pending.getString("Entity"), 0);
        }
        SimulationLog.info("pen {}: had {} adults/{} babies, wanted {}/{}: removed {}, spawned {}", area.getUUID(), adults.size(), babies.size(),
                wantAdults, wantBabies.length, removedLog, spawned);
        // more to put in: on the next tick, with the new count
        if (spawned >= SPAWN_PER_CALL) return false;
        return true;
    }

    private static void spawn(ServerLevel level, AABB box, String id, int age) {
        Entity entity = createAnimal(level, id);
        if (!(entity instanceof Animal animal)) return;
        double x = box.minX + 1 + level.getRandom().nextDouble() * Math.max(0D, box.getXsize() - 2);
        double z = box.minZ + 1 + level.getRandom().nextDouble() * Math.max(0D, box.getZsize() - 2);
        BlockPos ground = level.getHeightmapPos(Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, BlockPos.containing(x, box.minY, z));
        animal.moveTo(x, Math.min(ground.getY(), box.maxY), z, level.getRandom().nextFloat() * 360F, 0F);
        animal.setAge(age);
        level.addFreshEntity(animal);
    }
}

package com.talhanation.workers.world.simulation;

import com.talhanation.workers.entities.AnimalFarmerEntity;
import com.talhanation.workers.entities.workarea.AbstractWorkAreaEntity;
import com.talhanation.workers.entities.workarea.AnimalPenArea;
import com.talhanation.workers.world.simulation.SimulationData.WorkerEntry;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.Tag;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.RandomSource;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.animal.Animal;
import net.minecraft.world.entity.animal.Sheep;
import net.minecraft.world.item.*;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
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
 * Animal pen, animal by animal. When the pen stops (its chunk stops ticking, or no player near) every animal of the
 * pen is read: its age (baby or breeding cooldown), a sheep its colour and if it is shorn. While away the animals
 * grow up, chickens lay eggs, sheep on grass grow their wool again; that happens without the animal farmer too. He
 * works in rounds like online: when the pen may breed again he feeds the adults (two breed items a baby), then the
 * special task (milk the cows with buckets, shear the sheep with shears, throw eggs into the pen for chicks), then
 * he slaughters the adults above the maximum with his axe. What he picks up of it goes into his storage. When the
 * pen ticks again every animal gets its age and wool, slaughtered ones go (no drops, they are in the storage), new
 * ones are put into the pen.
 */
public class PenSimulator implements AreaSimulator {
    private static final int BABY_AGE = -24000;
    /** Vanilla: a parent can breed again after this many ticks. */
    private static final int PARENT_AGE = 6000;
    /** {@code AnimalFarmerWorkGoal}: the pen waits this long after a breeding. */
    private static final int BREED_COOLDOWN = 2000;
    /** A round of the animal farmer at the pen. */
    private static final long ROUND = 2000L;
    /** Ticks of the animal farmer to feed, milk, shear or slaughter one animal. */
    private static final double ACTION_TICKS = 60D;
    private static final double EGG_THROW_TICKS = 20D;
    /** A chicken lays an egg every 6000 to 12000 ticks. */
    private static final double EGG_TICKS = 9000D;
    /** Vanilla {@code EatBlockGoal}: an adult sheep eats grass with 1/1000 per tick, a lamb with 1/50. */
    private static final double EAT_ADULT = 1D / 1000D;
    private static final double EAT_BABY = 1D / 50D;
    /** No more breeding beyond this many animals in a pen (online there is no limit, offline it would grow without end). */
    private static final int SAFETY_MAX = 128;
    private static final int MAX_ANIMALS = 256;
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

    /** Animals grow up without the animal farmer too, only his work needs him. */
    @Override
    public boolean worksWithoutWorkers() {
        return true;
    }

    /** The pen is loaded with its animals: only then it is read or changed. */
    @Override
    public boolean ready(AbstractWorkAreaEntity area) {
        AABB box = area.getArea();
        return area.level().hasChunksAt(BlockPos.containing(box.minX, box.minY, box.minZ), BlockPos.containing(box.maxX, box.maxY, box.maxZ))
                && area.level() instanceof ServerLevel level && level.areEntitiesLoaded(area.chunkPosition().toLong());
    }

    // ------------------------------------------------------------------ snapshot

    @Override
    @Nullable
    public CompoundTag snapshot(AbstractWorkAreaEntity area, ServerLevel level) {
        AnimalPenArea pen = (AnimalPenArea) area;
        List<Animal> found = level.getEntitiesOfClass(Animal.class, pen.getArea(), pen::isCorrectAnimal);
        Map<EntityType<?>, Integer> types = new HashMap<>();
        for (Animal animal : found) types.merge(animal.getType(), 1, Integer::sum);
        EntityType<?> type = types.entrySet().stream().max(Map.Entry.comparingByValue()).map(Map.Entry::getKey).orElse(null);
        if (type == null) return null;

        ListTag animals = new ListTag();
        for (Animal animal : found) {
            if (animal.getType() != type || animals.size() >= MAX_ANIMALS) continue;
            CompoundTag entry = new CompoundTag();
            entry.putUUID("Id", animal.getUUID());
            entry.putInt("Age", animal.getAge());
            if (animal instanceof Sheep sheep) {
                entry.putInt("Color", sheep.getColor().getId());
                entry.putBoolean("Sheared", sheep.isSheared());
            }
            animals.add(entry);
        }

        // grass in the pen: sheep eat it and grow their wool again
        boolean grass = false;
        for (BlockPos pos : (Iterable<BlockPos>) BlockPos.betweenClosedStream(pen.getArea())::iterator) {
            BlockState state = level.getBlockState(pos);
            if (state.is(Blocks.GRASS_BLOCK) || state.is(Blocks.GRASS)) {
                grass = true;
                break;
            }
        }

        CompoundTag tag = new CompoundTag();
        tag.putString("Entity", BuiltInRegistries.ENTITY_TYPE.getKey(type).toString());
        tag.putString("Kind", pen.getAnimalType().name());
        tag.put("Animals", animals);
        tag.putInt("Max", pen.getMaxAnimals());
        tag.putBoolean("Breed", pen.getBreed());
        tag.putBoolean("Slaughter", pen.getSlaughter());
        tag.putBoolean("Special", pen.getSpecial());
        tag.putString("BreedItem", SimulationStep.id(pen.getAnimalType().getBreedItem()));
        tag.putInt("BreedTime", pen.getBreedTime());
        tag.putBoolean("Grass", grass);
        tag.putLong("Clock", 0L);
        return tag;
    }

    // ------------------------------------------------------------------ step

    @Override
    public void step(SimulationStep step) {
        List<WorkerEntry> farmers = step.workers("animalfarmer");
        // the animal farmers one after the other, each with his time, his feed, buckets, shears, axe and storage
        SimulationStep.Crew crew = step.crew(farmers, 1D);
        CompoundTag state = step.area.state;
        ListTag animals = state.getList("Animals", Tag.TAG_COMPOUND);
        RandomSource random = step.random;
        String kind = state.getString("Kind");
        long ticks = step.ticks;
        int adultsBefore = adults(animals).size(), babiesBefore = alive(animals).size() - adultsBefore;

        // the animals live on: they grow up, breed again, lay eggs, grow their wool on grass
        int laid = 0, regrown = 0;
        boolean grass = state.getBoolean("Grass");
        for (int i = 0; i < animals.size(); i++) {
            CompoundTag animal = animals.getCompound(i);
            if (animal.getBoolean("Dead")) continue;
            int age = animal.getInt("Age");
            boolean baby = age < 0;
            if (kind.equals("SHEEP") && grass && animal.getBoolean("Sheared")) {
                double chance = 1D - Math.pow(1D - (baby ? EAT_BABY : EAT_ADULT), ticks);
                if (random.nextDouble() < chance) {
                    animal.putBoolean("Sheared", false);
                    animal.putBoolean("Changed", true);
                    regrown++;
                }
            }
            if (kind.equals("CHICKEN") && !baby) laid += step.round(ticks / EGG_TICKS);
            animal.putInt("Age", age < 0 ? (int) Math.min(0L, age + ticks) : (int) Math.max(0L, age - ticks));
            animal.putBoolean("Changed", true);
        }

        // his rounds: breed, special task, slaughter, as far as his time goes
        int breedTime = state.getInt("BreedTime");
        long clock = state.getLong("Clock") + ticks;
        Map<WorkerEntry, Map<Item, Integer>> products = new LinkedHashMap<>();
        int births = 0, milked = 0, shorn = 0, thrown = 0, chicks = 0, slaughtered = 0;
        String waits = null;
        while (clock >= ROUND) {
            clock -= ROUND;
            breedTime = (int) Math.max(0L, breedTime - ROUND);
            if (crew.isEmpty()) continue;

            // breed: he feeds all adults (that resets their cooldown), a pair gets a baby
            if (state.getBoolean("Breed") && breedTime <= 0 && alive(animals).size() < SAFETY_MAX) {
                List<CompoundTag> adults = adults(animals);
                Item breedItem = SimulationStep.item(state.getString("BreedItem"));
                Collections.shuffle(adults, new Random(random.nextLong()));
                int fed = 0;
                // a pair at a time, with the feed of the one whose turn it is
                for (int p = 0; breedItem != null && p + 1 < adults.size(); p += 2) {
                    WorkerEntry farmer = crew.take(2 * ACTION_TICKS);
                    if (farmer == null) break;
                    if (step.available(farmer, breedItem) < 2) {
                        crew.refund(farmer, 2 * ACTION_TICKS);
                        waits = SimulationStep.id(breedItem);
                        break;
                    }
                    step.take(farmer, breedItem, 2);
                    CompoundTag mother = adults.get(p), father = adults.get(p + 1);
                    mother.putInt("Age", PARENT_AGE);
                    father.putInt("Age", PARENT_AGE);
                    animals.add(newAnimal(BABY_AGE, random.nextBoolean() ? mother : father));
                    births++;
                    fed++;
                }
                if (fed > 0) breedTime = BREED_COOLDOWN;
            }

            // the special task of the kind
            if (state.getBoolean("Special")) {
                switch (kind) {
                    case "COW" -> {
                        // milk leaves the world for good: the offline efficiency is the share of the cows he milks,
                        // so no bucket is used for milk that is not stored
                        int limit = step.round(adults(animals).size() * step.efficiency);
                        for (int c = 0; c < limit; c++) {
                            WorkerEntry farmer = crew.take(ACTION_TICKS);
                            if (farmer == null) break;
                            if (step.take(farmer, Items.BUCKET, 1) <= 0) {
                                crew.refund(farmer, ACTION_TICKS);
                                waits = "buckets";
                                break;
                            }
                            products.computeIfAbsent(farmer, f -> new HashMap<>()).merge(Items.MILK_BUCKET, 1, Integer::sum);
                            milked++;
                        }
                    }
                    case "SHEEP" -> {
                        for (CompoundTag sheep : adults(animals)) {
                            if (sheep.getBoolean("Sheared")) continue;
                            WorkerEntry farmer = crew.take(ACTION_TICKS);
                            if (farmer == null) break;
                            if (step.useTool(farmer, stack -> stack.getItem() instanceof ShearsItem, 1) <= 0) {
                                crew.refund(farmer, ACTION_TICKS);
                                waits = "shears";
                                break;
                            }
                            sheep.putBoolean("Sheared", true);
                            // vanilla: 1 to 3 wool of its colour
                            Item wool = wool(sheep.getInt("Color"));
                            if (wool != Items.AIR) products.computeIfAbsent(farmer, f -> new HashMap<>()).merge(wool, 1 + random.nextInt(3), Integer::sum);
                            shorn++;
                        }
                    }
                    case "CHICKEN" -> {
                        // he throws his eggs into the pen: vanilla 1/8 a chick, 1/32 of those four
                        while (alive(animals).size() < SAFETY_MAX) {
                            WorkerEntry farmer = crew.take(EGG_THROW_TICKS);
                            if (farmer == null) break;
                            if (step.take(farmer, Items.EGG, 1) <= 0) {
                                crew.refund(farmer, EGG_THROW_TICKS);
                                break;
                            }
                            thrown++;
                            if (random.nextInt(8) != 0) continue;
                            int count = random.nextInt(32) == 0 ? 4 : 1;
                            for (int c = 0; c < count; c++) animals.add(newAnimal(BABY_AGE, null));
                            chicks += count;
                        }
                    }
                    default -> {
                    }
                }
            }

            // slaughter the adults above the maximum (babies do not count), with his axe
            if (state.getBoolean("Slaughter")) {
                List<CompoundTag> adults = adults(animals);
                int kill = adults.size() - state.getInt("Max");
                Collections.shuffle(adults, new Random(random.nextLong()));
                // first the ones that were harvested already (sheared sheep), like online
                adults.sort(Comparator.comparing((CompoundTag animal) -> !animal.getBoolean("Sheared")));
                for (int k = 0; k < kill; k++) {
                    WorkerEntry farmer = crew.take(ACTION_TICKS);
                    if (farmer == null) break;
                    if (step.useTool(farmer, stack -> stack.getItem() instanceof AxeItem, 1) <= 0) {
                        crew.refund(farmer, ACTION_TICKS);
                        waits = "an axe";
                        break;
                    }
                    CompoundTag victim = adults.get(k);
                    victim.putBoolean("Dead", true);
                    Map<Item, Integer> his = products.computeIfAbsent(farmer, f -> new HashMap<>());
                    loot(step, state.getString("Entity"), victim).forEach((item, amount) -> his.merge(item, amount, Integer::sum));
                    slaughtered++;
                }
            }
        }
        // the laid eggs: the first farmer picks them up
        WorkerEntry first = farmers.isEmpty() ? null : farmers.get(0);
        if (first != null && laid > 0 && AnimalFarmerEntity.isPickup(new ItemStack(Items.EGG))) products.computeIfAbsent(first, f -> new HashMap<>()).merge(Items.EGG, laid, Integer::sum);

        // what each picks up reaches his storage with the share of the offline efficiency (milk: see above)
        for (Map.Entry<WorkerEntry, Map<Item, Integer>> his : products.entrySet()) {
            Map<Item, Integer> stored = new HashMap<>();
            for (Map.Entry<Item, Integer> product : his.getValue().entrySet()) {
                boolean milk = product.getKey() == Items.MILK_BUCKET;
                if (!milk && !AnimalFarmerEntity.isPickup(new ItemStack(product.getKey()))) continue;
                int amount = milk ? product.getValue() : step.round(product.getValue() * step.efficiency);
                if (amount > 0) stored.put(product.getKey(), amount);
            }
            if (!stored.isEmpty()) step.storeAll(his.getKey(), stored);
        }
        // the time they did not need goes to their other pens
        crew.giveBack();

        state.putInt("BreedTime", breedTime);
        state.putLong("Clock", clock);
        CompoundTag pending = step.area.pending;
        pending.put("Pen", state.copy());
        SimulationLog.track(step, farmers, 0D);
        pending.putInt("Births", pending.getInt("Births") + births + chicks);
        pending.putInt("Slaughtered", pending.getInt("Slaughtered") + slaughtered);
        pending.putInt("Milked", pending.getInt("Milked") + milked);
        pending.putInt("Shorn", pending.getInt("Shorn") + shorn);
        pending.putInt("Regrown", pending.getInt("Regrown") + regrown);
        if (waits != null) pending.putString("Waits", waits);
        else pending.remove("Waits");

        int adultsAfter = adults(animals).size();
        step.note("before", adultsBefore + " adults/" + babiesBefore + " babies");
        step.note("births", births);
        step.note("eggsThrown", thrown);
        step.note("chicks", chicks);
        step.note("milked", milked);
        step.note("shorn", shorn);
        step.note("woolRegrown", regrown);
        step.note("eggsLaid", laid);
        step.note("slaughtered", slaughtered);
        step.note("after", adultsAfter + " adults/" + (alive(animals).size() - adultsAfter) + " babies");
        step.note("waits", waits == null ? "-" : waits);
    }

    private static List<CompoundTag> alive(ListTag animals) {
        List<CompoundTag> list = new ArrayList<>();
        for (int i = 0; i < animals.size(); i++) if (!animals.getCompound(i).getBoolean("Dead")) list.add(animals.getCompound(i));
        return list;
    }

    private static List<CompoundTag> adults(ListTag animals) {
        List<CompoundTag> list = alive(animals);
        list.removeIf(animal -> animal.getInt("Age") < 0);
        return list;
    }

    /** A new animal of the pen (a baby), a lamb with the colour of a parent. */
    private static CompoundTag newAnimal(int age, @Nullable CompoundTag parent) {
        CompoundTag animal = new CompoundTag();
        animal.putInt("Age", age);
        if (parent != null && parent.contains("Color")) {
            animal.putInt("Color", parent.getInt("Color"));
            animal.putBoolean("Sheared", false);
        }
        animal.putBoolean("Changed", true);
        return animal;
    }

    private static Item wool(int color) {
        String name = DyeColor.byId(color).getName();
        return BuiltInRegistries.ITEM.get(new ResourceLocation("minecraft", name + "_wool"));
    }

    /** The drops of a slaughtered animal (its loot table, a sheep with its colour and wool) that he picks up. */
    private static Map<Item, Integer> loot(SimulationStep step, String id, CompoundTag animal) {
        Map<Item, Integer> drops = new HashMap<>();
        Entity body = createAnimal(step.level, id);
        if (!(body instanceof Animal living)) return drops;
        body.moveTo(Vec3.atCenterOf(step.area.pos));
        if (living instanceof Sheep sheep && animal.contains("Color")) {
            sheep.setColor(DyeColor.byId(animal.getInt("Color")));
            sheep.setSheared(animal.getBoolean("Sheared"));
        }
        LootTable table = step.server.getLootData().getLootTable(living.getLootTable());
        for (ItemStack stack : table.getRandomItems(new LootParams.Builder(step.level)
                .withParameter(LootContextParams.THIS_ENTITY, body)
                .withParameter(LootContextParams.ORIGIN, body.position())
                .withParameter(LootContextParams.DAMAGE_SOURCE, step.level.damageSources().generic())
                .create(LootContextParamSets.ENTITY))) {
            if (!stack.isEmpty() && AnimalFarmerEntity.isPickup(stack)) drops.merge(stack.getItem(), stack.getCount(), Integer::sum);
        }
        return drops;
    }

    @Nullable
    private static Entity createAnimal(ServerLevel level, String id) {
        EntityType<?> type = BuiltInRegistries.ENTITY_TYPE.get(new ResourceLocation(id));
        Entity entity = type.create(level);
        return entity instanceof Animal ? entity : null;
    }

    // ------------------------------------------------------------------ apply

    /**
     * Every animal of the pen as the simulation has it: its age, its wool; slaughtered ones go (their drops are in
     * the storage), new ones come into the pen ({@link #SPAWN_PER_CALL} per call, the rest next time).
     */
    @Override
    public boolean apply(AbstractWorkAreaEntity area, CompoundTag pending, ServerLevel level) {
        AnimalPenArea pen = (AnimalPenArea) area;
        if (pending.contains("Pen")) {
            CompoundTag state = pending.getCompound("Pen");
            ListTag animals = state.getList("Animals", Tag.TAG_COMPOUND);
            String id = state.getString("Entity");
            AABB box = pen.getArea();
            int set = 0, removed = 0, spawned = 0, missing = 0;
            for (int i = 0; i < animals.size(); i++) {
                CompoundTag animal = animals.getCompound(i);
                if (!animal.getBoolean("Changed")) continue;
                if (animal.hasUUID("Id")) {
                    Entity entity = level.getEntity(animal.getUUID("Id"));
                    if (!(entity instanceof Animal living) || !living.isAlive()) {
                        missing++;
                        animal.putBoolean("Changed", false);
                        continue;
                    }
                    if (animal.getBoolean("Dead")) {
                        living.discard();
                        removed++;
                    }
                    else {
                        living.setAge(animal.getInt("Age"));
                        if (living instanceof Sheep sheep && animal.contains("Sheared")) sheep.setSheared(animal.getBoolean("Sheared"));
                        set++;
                    }
                    animal.putBoolean("Changed", false);
                    continue;
                }
                // born in the simulation (slaughtered again: nothing to do)
                if (!animal.getBoolean("Dead")) {
                    if (spawned >= SPAWN_PER_CALL) continue;
                    Animal born = spawn(level, box, id, animal);
                    if (born != null) {
                        animal.putUUID("Id", born.getUUID());
                        spawned++;
                    }
                }
                animal.putBoolean("Changed", false);
            }
            state.put("Animals", animals);
            pending.put("Pen", state);
            SimulationLog.info("pen {}: {} animals set to their age, {} slaughtered taken out, {} born put in, {} not found", area.getUUID(), set, removed, spawned, missing);
            // more to put in: on the next tick
            if (spawned >= SPAWN_PER_CALL) {
                for (int i = 0; i < animals.size(); i++) if (animals.getCompound(i).getBoolean("Changed")) return false;
            }
            pen.setBreedTime(state.getInt("BreedTime"));
        }
        SimulationLog.report(area, pending, level, "pen",
                String.format(Locale.ROOT, "born %d, slaughtered %d, milked %d, shorn %d, wool grown again %d",
                        pending.getInt("Births"), pending.getInt("Slaughtered"), pending.getInt("Milked"), pending.getInt("Shorn"), pending.getInt("Regrown")),
                pending.contains("Waits") ? "stopped, waits for " + pending.getString("Waits") : "no stop");
        return true;
    }

    @Nullable
    private static Animal spawn(ServerLevel level, AABB box, String id, CompoundTag data) {
        Entity entity = createAnimal(level, id);
        if (!(entity instanceof Animal animal)) return null;
        double x = box.minX + 1 + level.getRandom().nextDouble() * Math.max(0D, box.getXsize() - 2);
        double z = box.minZ + 1 + level.getRandom().nextDouble() * Math.max(0D, box.getZsize() - 2);
        BlockPos ground = level.getHeightmapPos(Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, BlockPos.containing(x, box.minY, z));
        animal.moveTo(x, Math.min(ground.getY(), box.maxY), z, level.getRandom().nextFloat() * 360F, 0F);
        animal.setAge(data.getInt("Age"));
        if (animal instanceof Sheep sheep && data.contains("Color")) sheep.setColor(DyeColor.byId(data.getInt("Color")));
        animal.setPersistenceRequired();
        level.addFreshEntity(animal);
        return animal;
    }
}

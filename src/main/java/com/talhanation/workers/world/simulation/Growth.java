package com.talhanation.workers.world.simulation;

import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.Mth;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.GameRules;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.CropBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.IntegerProperty;
import net.minecraft.world.level.block.state.properties.Property;
import net.minecraftforge.common.ForgeHooks;

import javax.annotation.Nullable;
import java.util.List;

/**
 * How fast plants grow, read from the loaded world. Vanilla: a plant gets {@code randomTickSpeed} random ticks per
 * 4096 blocks and tick, and a crop grows one stage with the chance 1 / (floor(25 / f) + 1) per random tick, f from
 * {@link CropBlock#getGrowthSpeed}. Mods that change the growth (e.g. per biome) do it there with a Mixin, then
 * the value read here is theirs, or with the {@code CropGrowEvent.Pre}: that event is asked a few times here and
 * the share it lets through is kept as a factor.
 */
public final class Growth extends CropBlock {
    private static final int EVENT_ASKS = 8;
    /** Most random ticks one block gets when the time away is put into the world (a high randomTickSpeed). */
    public static final int MAX_CATCH_UP_TICKS = 512;

    private Growth() {
        super(Properties.of());
    }

    /** The growth factor f of vanilla at the position (moist farmland, rows). */
    public static float speed(Block block, BlockGetter level, BlockPos pos) {
        return getGrowthSpeed(block, level, pos);
    }

    /** Vanilla chance of a crop to grow one stage per random tick. */
    public static double cropChance(float speed) {
        if (speed <= 0F) return 0D;
        return 1D / ((int) (25.0F / speed) + 1);
    }

    /**
     * Chance per random tick with the rule of the mods: the event is asked with "grows" and with "does not grow",
     * the share it lets through in each case is mixed by the vanilla chance.
     */
    public static double withEvent(ServerLevel level, List<BlockPos> plants, double chance) {
        if (plants.isEmpty()) return chance;
        int allowedYes = 0, allowedNo = 0, asked = 0;
        for (BlockPos pos : plants) {
            BlockState state = level.getBlockState(pos);
            for (int i = 0; i < EVENT_ASKS; i++) {
                if (ForgeHooks.onCropsGrowPre(level, pos, state, true)) allowedYes++;
                if (ForgeHooks.onCropsGrowPre(level, pos, state, false)) allowedNo++;
                asked++;
            }
        }
        double yes = (double) allowedYes / asked;
        double no = (double) allowedNo / asked;
        return yes * chance + no * (1D - chance);
    }

    /** Random ticks per block and tick. */
    public static double randomTicksPerTick(ServerLevel level) {
        return level.getGameRules().getInt(GameRules.RULE_RANDOMTICKING) / 4096D;
    }

    /**
     * Random ticks one block got in the given ticks, as vanilla gives them: Poisson around the mean, at most
     * {@link #MAX_CATCH_UP_TICKS}.
     */
    public static int randomTicks(ServerLevel level, long ticks, RandomSource random) {
        return randomTicks(ticks * randomTicksPerTick(level), random);
    }

    /** Random ticks one block got with the given mean: Poisson around it, at most {@link #MAX_CATCH_UP_TICKS}. */
    public static int randomTicks(double mean, RandomSource random) {
        if (mean <= 0D) return 0;
        int n;
        if (mean < 30D) {
            double limit = Math.exp(-mean);
            double p = 1D;
            n = -1;
            do {
                n++;
                p *= random.nextDouble();
            } while (p > limit);
        }
        else {
            n = (int) Math.round(mean + Math.sqrt(mean) * random.nextGaussian());
        }
        return Mth.clamp(n, 0, MAX_CATCH_UP_TICKS);
    }

    /** Ticks for the given stages with the chance per random tick, -1 = it does not grow. */
    public static double ticksFor(ServerLevel level, int stages, double chance) {
        double perTick = randomTicksPerTick(level);
        if (chance <= 0D || perTick <= 0D || stages <= 0) return -1D;
        return stages / chance / perTick;
    }

    @Nullable
    public static IntegerProperty ageProperty(BlockState state) {
        for (Property<?> property : state.getProperties()) {
            if (property instanceof IntegerProperty integer && property.getName().equals("age")) return integer;
        }
        return null;
    }

    public static int maxAge(BlockState state) {
        IntegerProperty age = ageProperty(state);
        if (age == null) return 0;
        int max = 0;
        for (int value : age.getPossibleValues()) max = Math.max(max, value);
        return max;
    }

    /** The age of the plant, 0 without age. */
    public static int age(BlockState state) {
        IntegerProperty age = ageProperty(state);
        return age == null ? 0 : state.getValue(age);
    }

    /** The plant at the given age (within its ages), the state itself without age. */
    public static BlockState withAge(BlockState state, int value) {
        IntegerProperty age = ageProperty(state);
        if (age == null) return state;
        int min = Integer.MAX_VALUE, max = 0;
        for (int possible : age.getPossibleValues()) {
            min = Math.min(min, possible);
            max = Math.max(max, possible);
        }
        return state.setValue(age, Mth.clamp(value, min, max));
    }

    /** The state at its highest age, the state itself without age. */
    public static BlockState mature(BlockState state) {
        if (state.getBlock() instanceof CropBlock crop) return crop.getStateForAge(crop.getMaxAge());
        IntegerProperty age = ageProperty(state);
        return age == null ? state : state.setValue(age, maxAge(state));
    }
}

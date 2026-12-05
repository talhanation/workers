package com.talhanation.workers.entities.ai;

import com.talhanation.recruits.entities.AbstractRecruitEntity;
import com.talhanation.workers.entities.AbstractWorkerEntity;
import com.talhanation.workers.entities.workarea.KitchenArea;
import net.minecraft.core.BlockPos;
import net.minecraft.world.Container;
import net.minecraft.world.entity.ai.goal.Goal;
import net.minecraft.world.food.FoodProperties;
import net.minecraft.world.item.ItemStack;

import javax.annotation.Nullable;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;

/**
 * A hungry recruit or worker without food fetches some from a kitchen nearby, if the kitchen allows it
 * ("feed recruits" / "feed workers"). No upkeep needed: this is separate from the upkeep chest or entity.
 * <p>
 * Only kitchens of his owner, or of his faction when the kitchen allows team access. Not in a fight, not while he
 * follows or protects someone, and not when his upkeep is about to feed him anyway.
 */
public class KitchenFeedGoal extends Goal {

    /** How far a kitchen may be (blocks). */
    private static final double RANGE = 48.0D;
    /** How often a recruit that does not need food looks again (ticks). */
    private static final int CHECK_INTERVAL = 40;
    /** Food taken per visit. */
    private static final int FOOD_TAKE = 3;
    private static final double REACH_SQR = 9.0D;
    /** Gives up when he does not get there. */
    private static final int MAX_TICKS = 600;

    private final AbstractRecruitEntity recruit;
    @Nullable
    private KitchenArea kitchen;
    @Nullable
    private BlockPos chestPos;
    private int ticks;
    private int moveTimer;

    public KitchenFeedGoal(AbstractRecruitEntity recruit) {
        this.recruit = recruit;
        this.setFlags(EnumSet.of(Flag.MOVE, Flag.LOOK));
    }

    @Override
    public boolean canUse() {
        if ((recruit.tickCount + recruit.getId()) % CHECK_INTERVAL != 0) return false;
        if (!isHungryWithoutFood()) return false;
        // the upkeep feeds him: leave it to the upkeep goal
        if (recruit.needsToGetFood()) return false;
        this.kitchen = findKitchen();
        if (kitchen == null) return false;
        this.chestPos = findFoodChest(kitchen);
        return chestPos != null;
    }

    @Override
    public boolean canContinueToUse() {
        return kitchen != null && kitchen.isAlive() && chestPos != null && ticks < MAX_TICKS
                && recruit.getTarget() == null && isHungryWithoutFood();
    }

    @Override
    public void start() {
        ticks = 0;
        moveTimer = 0;
    }

    @Override
    public void stop() {
        kitchen = null;
        chestPos = null;
        recruit.getNavigation().stop();
    }

    @Override
    public boolean requiresUpdateEveryTick() {
        return true;
    }

    @Override
    public void tick() {
        if (kitchen == null || chestPos == null) return;
        ticks++;
        double distance = chestPos.getCenter().distanceToSqr(recruit.position());
        if (distance > REACH_SQR) {
            if (--moveTimer <= 0) {
                moveTimer = 10;
                recruit.getNavigation().moveTo(chestPos.getX() + 0.5D, chestPos.getY(), chestPos.getZ() + 0.5D, 1.0D);
            }
            if (recruit.horizontalCollision) recruit.getJumpControl().jump();
            return;
        }
        recruit.getNavigation().stop();
        recruit.getLookControl().setLookAt(chestPos.getX() + 0.5D, chestPos.getY() + 0.5D, chestPos.getZ() + 0.5D);

        Container container = kitchen.containerMap.get(chestPos);
        if (container != null) takeFood(container);
        // done (or the chest is gone): the goal ends, he eats on his own
        chestPos = null;
    }

    private boolean isHungryWithoutFood() {
        if (!recruit.isAlive() || recruit.getTarget() != null || !recruit.getIsOwned()) return false;
        // following, holding the player's position, protecting: he stays where he is
        int follow = recruit.getFollowState();
        if (follow == 1 || follow == 4 || follow == 5) return false;
        return recruit.needsToEat() && !recruit.hasFoodInInv();
    }

    /** The nearest kitchen that feeds him, belongs to his owner (or his faction with team access) and has food for him. */
    @Nullable
    private KitchenArea findKitchen() {
        boolean worker = recruit instanceof AbstractWorkerEntity;
        List<KitchenArea> kitchens = recruit.getCommandSenderWorld().getEntitiesOfClass(KitchenArea.class,
                recruit.getBoundingBox().inflate(RANGE),
                kitchen -> kitchen.isAlive() && (worker ? kitchen.getFeedWorkers() : kitchen.getFeedRecruits()) && mayUse(kitchen));
        KitchenArea best = null;
        double bestDistance = Double.MAX_VALUE;
        for (KitchenArea kitchen : kitchens) {
            double distance = kitchen.distanceToSqr(recruit);
            if (distance < bestDistance && findFoodChest(kitchen) != null) {
                bestDistance = distance;
                best = kitchen;
            }
        }
        return best;
    }

    private boolean mayUse(KitchenArea kitchen) {
        if (recruit.getOwnerUUID() != null && recruit.getOwnerUUID().equals(kitchen.getPlayerUUID())) return true;
        return kitchen.getTeamAccess() && recruit.getTeam() != null && kitchen.getTeamStringID() != null
                && kitchen.getTeamStringID().equals(recruit.getTeam().getName());
    }

    /** The chest of the kitchen with food he eats, nearest to him. */
    @Nullable
    private BlockPos findFoodChest(KitchenArea kitchen) {
        if (kitchen.containerMap.isEmpty()) kitchen.scanArea();
        kitchen.pruneRemovedContainers();
        BlockPos best = null;
        double bestDistance = Double.MAX_VALUE;
        for (Map.Entry<BlockPos, Container> entry : kitchen.containerMap.entrySet()) {
            if (findFoodSlot(entry.getValue()) < 0) continue;
            double distance = entry.getKey().distSqr(recruit.blockPosition());
            if (distance < bestDistance) {
                bestDistance = distance;
                best = entry.getKey();
            }
        }
        return best;
    }

    /** The slot with the most nourishing food he eats, -1 if none. */
    private int findFoodSlot(Container container) {
        int best = -1;
        int bestNutrition = -1;
        for (int i = 0; i < container.getContainerSize(); i++) {
            ItemStack stack = container.getItem(i);
            if (stack.isEmpty() || !recruit.canEatItemStack(stack)) continue;
            FoodProperties food = stack.getFoodProperties(recruit);
            int nutrition = food == null ? 0 : food.getNutrition();
            if (nutrition > bestNutrition) {
                bestNutrition = nutrition;
                best = i;
            }
        }
        return best;
    }

    private void takeFood(Container container) {
        int taken = 0;
        while (taken < FOOD_TAKE) {
            int slot = findFoodSlot(container);
            if (slot < 0) break;
            ItemStack inChest = container.getItem(slot);
            ItemStack food = inChest.copy();
            food.setCount(1);
            ItemStack rest = recruit.getInventory().addItem(food);
            if (!rest.isEmpty()) break;
            inChest.shrink(1);
            taken++;
        }
        if (taken > 0) container.setChanged();
    }
}

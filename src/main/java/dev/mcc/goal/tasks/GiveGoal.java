package dev.mcc.goal.tasks;

import dev.mcc.config.CompanionConfig;
import dev.mcc.entity.CompanionEntity;
import dev.mcc.goal.GoalSpec;
import dev.mcc.goal.GoalTask;
import dev.mcc.goal.TaskStatus;
import dev.mcc.world.BlockScanner;
import dev.mcc.world.ItemResolver;
import java.util.List;
import java.util.Optional;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.Container;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.ChestBlock;
import net.minecraft.world.level.block.entity.HopperBlockEntity;
import net.minecraft.world.level.block.state.BlockState;

/**
 * Give N of an item to the owner (drop ItemEntities at their feet) or to the
 * nearest chest within range. Partially delivers if we hold fewer; fails,
 * saying how much went in, if the chest cannot take it all.
 */
public final class GiveGoal implements GoalTask {
	private final GoalSpec spec;
	private final Item targetItem;
	private final int count;
	private final boolean toChest;
	private BlockPos chestTarget;
	private String failure = "";

	public GiveGoal(GoalSpec spec, CompanionEntity entity) {
		this.spec = spec;
		this.targetItem = ItemResolver.item(spec.strParam("item", "")).orElse(null);
		this.count = Math.max(1, spec.intParam("count", 1));
		this.toChest = spec.strParam("target", "player").equals("chest");
	}

	@Override public void start(CompanionEntity e) {}

	@Override public TaskStatus tick(CompanionEntity e) {
		if (targetItem == null) return failed("I don't know what '" + spec.strParam("item", "") + "' is");
		ServerLevel level = (ServerLevel) e.level();
		int have = e.inventory().count(targetItem);
		if (have <= 0) return failed("I don't have any " + itemKey().replace("minecraft:", "").replace('_', ' '));
		int give = Math.min(count, have);

		if (toChest) {
			if (chestTarget == null) {
				Optional<BlockPos> found = findChest(level, e.blockPosition(), CompanionConfig.get().items.chestRadius);
				if (found.isEmpty()) return failed("no chest nearby");
				chestTarget = found.get();
			}
			double d = dist(level, chestTarget, e);
			if (d > 3) {
				e.navigator().goTo(chestTarget, 2.0, false);
				if (e.navigator().status() == dev.mcc.nav.Navigator.NavStatus.NO_PATH) return failed("I can't get to the chest");
				return TaskStatus.RUNNING;
			}
			int stored = store(level, e, give);
			dev.mcc.MccMod.LOGGER.info("[MCC][give] put {} x{} in chest at {}", itemKey(), stored, chestTarget);
			if (stored < give) return failed("the chest is full or blocked, I put " + stored + " of " + give + " in it");
			return TaskStatus.DONE;
		}

		// owner delivery
		Optional<net.minecraft.world.entity.Entity> ownerEntity = e.owner().flatMap(o -> o.player())
			.map(p -> (net.minecraft.world.entity.Entity) p);
		if (ownerEntity.isPresent()) {
			double d = e.position().distanceTo(ownerEntity.get().position());
			if (d > CompanionConfig.get().items.dropDistance + 1) {
				e.navigator().follow(ownerEntity.get(), CompanionConfig.get().items.dropDistance);
				if (e.navigator().status() == dev.mcc.nav.Navigator.NavStatus.NO_PATH) return failed("I can't get to you");
				return TaskStatus.RUNNING;
			}
			e.navigator().stop();
		} else if (e.owner().filter(o -> o instanceof dev.mcc.owner.PlayerOwner).isPresent()) {
			return failed("you're not around to take it");
		}

		net.minecraft.world.phys.Vec3 at = ownerEntity.map(net.minecraft.world.entity.Entity::position).orElse(e.position());
		List<ItemStack> stacks = e.inventory().remove(targetItem, give);
		for (ItemStack stack : stacks) {
			net.minecraft.world.entity.item.ItemEntity ie = new net.minecraft.world.entity.item.ItemEntity(
				level, at.x(), at.y() + 0.5, at.z(), stack.copy());
			ie.setPickUpDelay(10);
			ie.setThrower(e); // ItemPickup skips our own drops, so a gift isn't scooped back up
			level.addFreshEntity(ie);
			dev.mcc.MccMod.LOGGER.info("[MCC][give] dropped {} x{} at {},{}", itemKey(), stack.getCount(), (int) at.x(), (int) at.z());
		}
		return TaskStatus.DONE;
	}

	private Optional<BlockPos> findChest(ServerLevel level, BlockPos center, double radius) {
		int r = (int) Math.ceil(radius);
		List<BlockPos> chests = BlockScanner.findBlocks(level, center, r, r, Blocks.CHEST, 1);
		return chests.stream().findFirst();
	}

	private double dist(ServerLevel level, BlockPos p, CompanionEntity e) {
		return e.position().distanceTo(new net.minecraft.world.phys.Vec3(p.getX() + 0.5, p.getY(), p.getZ() + 0.5));
	}

	/** Move up to n into the chest (both halves of a double one); what doesn't fit stays with us. Returns how many went in. */
	private int store(ServerLevel level, CompanionEntity e, int n) {
		BlockState state = level.getBlockState(chestTarget);
		if (!(state.getBlock() instanceof ChestBlock block)) return 0;
		Container chest = ChestBlock.getContainer(block, state, level, chestTarget, false);
		if (chest == null) return 0; // something on top keeps it shut
		int stored = 0;
		for (ItemStack stack : e.inventory().remove(targetItem, n)) {
			int size = stack.getCount();
			ItemStack rest = HopperBlockEntity.addItem(null, chest, stack, null);
			stored += size - rest.getCount();
			if (!rest.isEmpty()) e.inventory().add(rest);
		}
		return stored;
	}

	@Override public void stop(CompanionEntity e) { e.navigator().stop(); }
	@Override public String progress() { return "GIVE " + itemKey() + " x" + count; }
	@Override public GoalSpec spec() { return spec; }
	private String itemKey() { return targetItem != null ? ItemResolver.idOf(targetItem) : "(unknown)"; }
	@Override public String failure() { return failure.isEmpty() ? progress() : failure; }
	private TaskStatus failed(String reason) {
		failure = reason;
		dev.mcc.MccMod.LOGGER.info("[MCC][give] FAILED reason={}", reason);
		return TaskStatus.FAILED;
	}
}
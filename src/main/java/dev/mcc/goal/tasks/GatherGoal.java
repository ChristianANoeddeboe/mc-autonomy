package dev.mcc.goal.tasks;

import dev.mcc.config.CompanionConfig;
import dev.mcc.entity.CompanionEntity;
import dev.mcc.goal.GoalSpec;
import dev.mcc.goal.GoalTask;
import dev.mcc.goal.TaskStatus;
import dev.mcc.nav.Navigator.NavStatus;
import dev.mcc.world.BlockScanner;
import dev.mcc.world.ItemResolver;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.component.SwingAnimation;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.Vec3;

/**
 * Break `count` blocks of the requested kind and keep what they drop.
 *
 * Per block: SEEK the nearest one, APPROACH until it is within arm's reach,
 * BREAK it at vanilla mining speed for the held tool. Blocks that cannot be
 * reached are skipped. The goal counts blocks broken (stone drops cobblestone,
 * ore drops raw metal — the drop need not be the block). Fails honestly when
 * there is nothing (left) to mine or the right tool is missing.
 */
public final class GatherGoal implements GoalTask {
	private enum Phase { SEEK, APPROACH, BREAK }

	private final GoalSpec spec;
	private final Block targetBlock;
	private final int wantCount;
	private final Set<BlockPos> unreachable = new HashSet<>();
	private Phase phase = Phase.SEEK;
	private BlockPos current;
	private int broken;
	private int breakTicks;
	private String failure = "";

	public GatherGoal(GoalSpec spec, CompanionEntity entity) {
		this.spec = spec;
		this.targetBlock = ItemResolver.block(refName()).orElse(null);
		this.wantCount = Math.max(1, spec.intParam("count", 1));
	}

	@Override public void start(CompanionEntity e) {
		phase = Phase.SEEK;
	}

	@Override public TaskStatus tick(CompanionEntity e) {
		if (targetBlock == null) return failed("I don't know what '" + refName() + "' is");
		ServerLevel level = (ServerLevel) e.level();
		CompanionConfig.MineGroup mine = CompanionConfig.get().mine;

		switch (phase) {
			case SEEK -> {
				List<BlockPos> found = BlockScanner.findBlocks(level, e.blockPosition(),
					mine.scanRadius, mine.scanRadiusY, targetBlock, mine.maxTargetsPerGoal);
				found.removeIf(unreachable::contains);
				if (found.isEmpty()) {
					return failed(unreachable.isEmpty()
						? "there's no " + shortName() + " nearby" + gotSoFar()
						: "I can't reach any more " + shortName() + gotSoFar());
				}
				current = found.get(0);
				BlockState state = level.getBlockState(current);
				if (state.getDestroySpeed(level, current) < 0) return failed(shortName() + " can't be broken");
				e.equipBestTool(state);
				if (state.requiresCorrectToolForDrops() && !e.getMainHandItem().isCorrectToolForDrops(state)) {
					return failed("I need the right tool to mine " + shortName());
				}
				e.navigator().goTo(current, 1.5, false);
				phase = Phase.APPROACH;
			}
			case APPROACH -> {
				if (!level.getBlockState(current).is(targetBlock)) { phase = Phase.SEEK; break; }
				if (withinReach(e, current, mine.reachDist)) {
					e.navigator().stop();
					breakTicks = 0;
					phase = Phase.BREAK;
				} else if (e.navigator().status() != NavStatus.MOVING) {
					// as close as we can get, and it is still out of reach
					unreachable.add(current);
					phase = Phase.SEEK;
				}
			}
			case BREAK -> {
				BlockState state = level.getBlockState(current);
				if (!state.is(targetBlock)) { clearCracks(e, level); phase = Phase.SEEK; break; }
				if (!withinReach(e, current, mine.reachDist)) {
					clearCracks(e, level);
					e.navigator().goTo(current, 1.5, false);
					phase = Phase.APPROACH;
					break;
				}
				e.getLookControl().setLookAt(Vec3.atCenterOf(current));
				if (breakTicks % 5 == 0) e.swing(InteractionHand.MAIN_HAND, SwingAnimation.DEFAULT);
				int needed = breakTicksFor(e, level, current, state, mine);
				breakTicks++;
				level.destroyBlockProgress(e.getId(), current, Math.min(9, breakTicks * 10 / needed));
				if (breakTicks >= needed) {
					breakBlock(level, current, e);
					broken++;
					if (broken >= wantCount) {
						dev.mcc.MccMod.LOGGER.info("[MCC][mine] gathered {}/{} {} — DONE", broken, wantCount, refName());
						return TaskStatus.DONE;
					}
					phase = Phase.SEEK;
				}
			}
		}
		return TaskStatus.RUNNING;
	}

	private static boolean withinReach(CompanionEntity e, BlockPos pos, double reach) {
		return e.getEyePosition().distanceTo(Vec3.atCenterOf(pos)) <= reach;
	}

	/** Vanilla mining time: hardness * (30 with a usable tool, else 100) / tool speed, in ticks. */
	private static int breakTicksFor(CompanionEntity e, ServerLevel level, BlockPos pos, BlockState state, CompanionConfig.MineGroup mine) {
		ItemStack tool = e.getMainHandItem();
		float hardness = state.getDestroySpeed(level, pos);
		boolean harvestable = !state.requiresCorrectToolForDrops() || tool.isCorrectToolForDrops(state);
		float speed = Math.max(1f, tool.getDestroySpeed(state));
		int ticks = (int) Math.ceil(hardness * (harvestable ? 30 : 100) / speed * mine.speedMultiplier);
		return Math.max(mine.minBreakTicks, Math.min(mine.maxBreakTicks, ticks));
	}

	private void breakBlock(ServerLevel level, BlockPos pos, CompanionEntity e) {
		BlockState state = level.getBlockState(pos);
		ItemStack tool = e.getMainHandItem();
		List<ItemStack> drops = Block.getDrops(state, level, pos, level.getBlockEntity(pos), e, tool);
		level.destroyBlock(pos, false, e);
		level.destroyBlockProgress(e.getId(), pos, -1);
		tool.hurtAndBreak(1, e, EquipmentSlot.MAINHAND);
		for (ItemStack drop : drops) {
			ItemStack rem = e.inventory().add(drop.copy());
			if (!rem.isEmpty()) {
				ItemEntity ie = new ItemEntity(level, pos.getX() + 0.5, pos.getY() + 0.5, pos.getZ() + 0.5, rem);
				ie.setPickUpDelay(40);
				level.addFreshEntity(ie);
			}
		}
		dev.mcc.MccMod.LOGGER.info("[MCC][mine] broke {} at {} ({}/{})", refName(), pos.toShortString(), broken + 1, wantCount);
	}

	private void clearCracks(CompanionEntity e, ServerLevel level) {
		if (current != null) level.destroyBlockProgress(e.getId(), current, -1);
		breakTicks = 0;
	}

	private TaskStatus failed(String reason) {
		failure = reason;
		dev.mcc.MccMod.LOGGER.info("[MCC][mine] FAILED reason={}", reason);
		return TaskStatus.FAILED;
	}

	private String gotSoFar() { return broken > 0 ? " (got " + broken + " of " + wantCount + ")" : ""; }
	private String refName() { return spec.strParam("block", spec.strParam("item", "")); }
	private String shortName() { return refName().replace("minecraft:", "").replace('_', ' '); }

	@Override public void stop(CompanionEntity e) {
		e.navigator().stop();
		if (phase == Phase.BREAK) clearCracks(e, (ServerLevel) e.level());
		phase = Phase.SEEK; // a resumed goal starts over at the nearest block
	}

	@Override public String progress() { return "GATHER " + broken + "/" + wantCount + " " + refName(); }
	@Override public String failure() { return failure.isEmpty() ? progress() : failure; }
	@Override public GoalSpec spec() { return spec; }
}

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
import net.minecraft.core.Direction;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.tags.BlockTags;
import net.minecraft.tags.FluidTags;
import net.minecraft.tags.TagKey;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.component.SwingAnimation;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.material.FluidState;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;

/**
 * Break `count` blocks of the requested kind and keep what they drop.
 *
 * Per block: SEEK one (next to what was already broken if possible, so a trunk
 * or vein is finished before moving on), APPROACH until it is in arm's reach
 * and in view, BREAK it at vanilla mining speed for the held tool. When there
 * is no way to walk there, natural blocks in the way (soil, stone, leaves) are
 * dug out; anything else is left alone. Blocks that cannot be reached are
 * skipped. The goal counts blocks broken (stone drops cobblestone,
 * ore drops raw metal — the drop need not be the block). Fails honestly when
 * there is nothing (left) to mine or the right tool is missing.
 */
public final class GatherGoal implements GoalTask {
	private enum Phase { SEEK, APPROACH, BREAK }

	private final GoalSpec spec;
	private final Block targetBlock;
	private final int wantCount;
	private static final List<TagKey<Block>> DIGGABLE = List.of(BlockTags.SUBSTRATE_OVERWORLD, BlockTags.SAND,
		BlockTags.BASE_STONE_OVERWORLD, BlockTags.BASE_STONE_NETHER, BlockTags.LEAVES);
	/** Blocks cleared for one target before giving up on it. */
	private static final int MAX_DIGS = 24;

	private final Set<BlockPos> unreachable = new HashSet<>();
	private final Set<BlockPos> gathered = new HashSet<>();
	private Phase phase = Phase.SEEK;
	private BlockPos current;
	/** The block being broken: `current`, or something in the way of it. */
	private BlockPos breaking;
	private int digs;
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
				current = found.stream().filter(this::touchesGathered).findFirst().orElse(found.get(0));
				digs = 0;
				BlockState state = level.getBlockState(current);
				if (state.getDestroySpeed(level, current) < 0) return failed(shortName() + " can't be broken");
				e.equipBestTool(state);
				if (state.requiresCorrectToolForDrops() && !e.getMainHandItem().isCorrectToolForDrops(state)) {
					return failed("I need the right tool to mine " + shortName());
				}
				approach(e);
			}
			case APPROACH -> {
				if (!level.getBlockState(current).is(targetBlock)) { phase = Phase.SEEK; break; }
				BlockPos inTheWay = obstruction(e, level, current);
				if (withinReach(e, current, mine.reachDist) && inTheWay == null) {
					if (safeToBreak(e, level, current)) startBreaking(e, level, current);
					else skipCurrent();
				} else if (e.navigator().status() != NavStatus.MOVING) {
					// as close as we can walk: dig the rest of the way, or give up on this one
					if (inTheWay != null && level.getBlockState(inTheWay).is(targetBlock)) {
						current = inTheWay; // more of the same is in front of it: take that first
					}
					if (inTheWay != null && withinReach(e, inTheWay, mine.reachDist) && safeToBreak(e, level, inTheWay)
							&& (inTheWay.equals(current) || (diggable(level, inTheWay) && digs++ < MAX_DIGS))) {
						startBreaking(e, level, inTheWay);
					} else {
						skipCurrent();
					}
				}
			}
			case BREAK -> {
				BlockState state = level.getBlockState(breaking);
				if (state.isAir()) { clearCracks(e, level); phase = Phase.SEEK; break; }
				if (!withinReach(e, breaking, mine.reachDist)) {
					clearCracks(e, level);
					approach(e);
					break;
				}
				e.getLookControl().setLookAt(Vec3.atCenterOf(breaking));
				if (breakTicks % 5 == 0) e.swing(InteractionHand.MAIN_HAND, SwingAnimation.DEFAULT);
				int needed = breakTicksFor(e, level, breaking, state, mine);
				breakTicks++;
				level.destroyBlockProgress(e.getId(), breaking, Math.min(9, breakTicks * 10 / needed));
				if (breakTicks >= needed) {
					breakBlock(level, breaking, e);
					if (!breaking.equals(current)) { // that was only in the way
						approach(e);
						break;
					}
					gathered.add(current);
					broken++;
					dev.mcc.MccMod.LOGGER.info("[MCC][mine] broke {} at {} ({}/{})", refName(), current.toShortString(), broken, wantCount);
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

	private void approach(CompanionEntity e) {
		e.navigator().goTo(current, 1.5, false);
		phase = Phase.APPROACH;
	}

	private void startBreaking(CompanionEntity e, ServerLevel level, BlockPos pos) {
		e.navigator().stop();
		e.equipBestTool(level.getBlockState(pos));
		breaking = pos;
		breakTicks = 0;
		phase = Phase.BREAK;
	}

	private void skipCurrent() {
		unreachable.add(current);
		phase = Phase.SEEK;
	}

	private boolean touchesGathered(BlockPos pos) {
		for (BlockPos p : BlockPos.betweenClosed(pos.offset(-1, -1, -1), pos.offset(1, 1, 1))) {
			if (gathered.contains(p)) return true;
		}
		return false;
	}

	/** The first block between the eyes and `pos`, or null if its centre or any face is in plain view. */
	private static BlockPos obstruction(CompanionEntity e, ServerLevel level, BlockPos pos) {
		Vec3 centre = Vec3.atCenterOf(pos);
		BlockPos first = firstHit(e, level, centre, pos);
		if (first == null) return null;
		for (Direction side : Direction.values()) {
			if (firstHit(e, level, centre.add(side.getStepX() * 0.49, side.getStepY() * 0.49, side.getStepZ() * 0.49), pos) == null) return null;
		}
		return first;
	}

	private static BlockPos firstHit(CompanionEntity e, ServerLevel level, Vec3 to, BlockPos target) {
		BlockHitResult hit = level.clip(new ClipContext(e.getEyePosition(), to, ClipContext.Block.COLLIDER, ClipContext.Fluid.NONE, e));
		return hit.getType() == HitResult.Type.MISS || hit.getBlockPos().equals(target) ? null : hit.getBlockPos();
	}

	/** Natural terrain it may clear to get somewhere. Never anything a player might have built with on purpose. */
	private static boolean diggable(ServerLevel level, BlockPos pos) {
		BlockState st = level.getBlockState(pos);
		return DIGGABLE.stream().anyMatch(st::is) || st.is(Blocks.GRAVEL);
	}

	/** Not next to lava or (when digging) any fluid, and not the floor above a deep drop. */
	private boolean safeToBreak(CompanionEntity e, ServerLevel level, BlockPos pos) {
		for (Direction side : Direction.values()) {
			FluidState fluid = level.getFluidState(pos.relative(side));
			if (fluid.is(FluidTags.LAVA) || (!fluid.isEmpty() && !pos.equals(current))) return false;
		}
		if (!pos.equals(e.getOnPos())) return true;
		for (int i = 1; i <= e.getMaxFallDistance(); i++) {
			if (!level.getBlockState(pos.below(i)).getCollisionShape(level, pos.below(i)).isEmpty()) return true;
		}
		return false;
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
	}

	private void clearCracks(CompanionEntity e, ServerLevel level) {
		if (breaking != null) level.destroyBlockProgress(e.getId(), breaking, -1);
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

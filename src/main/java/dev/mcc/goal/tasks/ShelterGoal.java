package dev.mcc.goal.tasks;

import dev.mcc.config.CompanionConfig;
import dev.mcc.entity.CompanionEntity;
import dev.mcc.goal.GoalSpec;
import dev.mcc.goal.GoalTask;
import dev.mcc.goal.TaskStatus;
import dev.mcc.nav.Navigator.NavStatus;
import dev.mcc.world.BlockScanner;
import dev.mcc.world.WorldTime;
import java.util.HashSet;
import java.util.Set;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.BedBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BedPart;
import net.minecraft.world.phys.Vec3;

/**
 * Spend the night: sleep in the nearest free bed it can reach until morning,
 * going back to bed when woken; without a bed, wait where it is. Never fails.
 */
public final class ShelterGoal implements GoalTask {
	/** Pause between looking for a bed, so it doesn't drop straight back to sleep after being woken. */
	private static final int RETRY_TICKS = 60;

	private final GoalSpec spec;
	private final Set<BlockPos> unreachable = new HashSet<>();
	/** The head half of the bed it is heading for or lying in. */
	private BlockPos bed;
	private int wait;

	public ShelterGoal(GoalSpec spec, CompanionEntity entity) {
		this.spec = spec;
	}

	@Override public void start(CompanionEntity e) {}

	@Override public TaskStatus tick(CompanionEntity e) {
		Level level = e.level();
		if (!WorldTime.isNight(level)) {
			dev.mcc.MccMod.LOGGER.info("[MCC][shelter] day reached — DONE");
			return TaskStatus.DONE; // stop() gets it out of bed
		}
		if (e.isSleeping()) {
			wait = RETRY_TICKS;
			return TaskStatus.RUNNING;
		}
		if (wait > 0) {
			wait--;
			return TaskStatus.RUNNING;
		}
		if (bed == null || !isFreeBed(level.getBlockState(bed))) {
			bed = findBed(e);
			if (bed == null) {
				e.navigator().stop();
				wait = RETRY_TICKS;
				return TaskStatus.RUNNING;
			}
		}
		if (e.position().distanceTo(Vec3.atBottomCenterOf(bed)) <= 3) {
			e.navigator().stop();
			e.startSleeping(bed);
			dev.mcc.MccMod.LOGGER.info("[MCC][shelter] sleeping at {}", bed);
		} else if (e.navigator().status() == NavStatus.NO_PATH) {
			unreachable.add(bed);
			bed = null;
			e.navigator().stop();
		} else {
			e.navigator().goTo(bed, 2.0, false);
		}
		return TaskStatus.RUNNING;
	}

	private BlockPos findBed(CompanionEntity e) {
		int r = (int) Math.ceil(CompanionConfig.get().sleep.bedRadius);
		return BlockScanner.find(e.level(), e.blockPosition(), r, 3, ShelterGoal::isFreeBed).stream()
			.filter(p -> !unreachable.contains(p)).findFirst().orElse(null);
	}

	private static boolean isFreeBed(BlockState st) {
		return st.getBlock() instanceof BedBlock && st.getValue(BedBlock.PART) == BedPart.HEAD && !st.getValue(BedBlock.OCCUPIED);
	}

	@Override public void stop(CompanionEntity e) {
		e.navigator().stop();
		if (e.isSleeping()) e.stopSleeping(); // never leave the companion lying in bed with a new job
	}

	@Override public String progress() { return "SHELTER bed=" + (bed == null ? "none" : bed.toShortString()); }
	@Override public GoalSpec spec() { return spec; }
}

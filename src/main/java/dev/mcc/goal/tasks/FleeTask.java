package dev.mcc.goal.tasks;

import dev.mcc.entity.CompanionEntity;
import dev.mcc.goal.GoalSpec;
import dev.mcc.goal.GoalTask;
import dev.mcc.goal.GoalType;
import dev.mcc.goal.TaskStatus;
import dev.mcc.nav.Navigator.NavStatus;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.ai.util.DefaultRandomPos;
import net.minecraft.world.entity.monster.Monster;
import net.minecraft.world.phys.Vec3;

/**
 * Reflexive flee: keep running away from the nearest hostile until none is
 * within 16 blocks, or none has been seen for two seconds.
 */
public final class FleeTask implements GoalTask {
	private final GoalSpec spec = new GoalSpec(GoalType.FLEE, java.util.Map.of(), "reflex");
	private int safeTicks;

	@Override public void start(CompanionEntity e) {
		runFrom(e, nearestHostile(e));
	}

	@Override public TaskStatus tick(CompanionEntity e) {
		Vec3 hostile = nearestHostile(e);
		if (hostile == null) {
			return ++safeTicks > 40 ? TaskStatus.DONE : TaskStatus.RUNNING;
		}
		safeTicks = 0;
		if (e.position().distanceTo(hostile) > 16) return TaskStatus.DONE;
		// reached the last escape point (or it was unreachable) and still not safe: pick another
		if (e.navigator().status() != NavStatus.MOVING) runFrom(e, hostile);
		return TaskStatus.RUNNING;
	}

	private void runFrom(CompanionEntity e, Vec3 hostile) {
		if (hostile == null) return;
		Vec3 away = DefaultRandomPos.getPosAway(e, 12, 7, hostile);
		if (away != null) {
			e.navigator().goTo(BlockPos.containing(away), 1.5, false);
		}
	}

	@Override public void stop(CompanionEntity e) { e.navigator().stop(); }
	@Override public String progress() { return "FLEE"; }
	@Override public GoalSpec spec() { return spec; }

	private Vec3 nearestHostile(CompanionEntity e) {
		ServerLevel level = (ServerLevel) e.level();
		return level.getEntitiesOfClass(Monster.class, e.getBoundingBox().inflate(24), m -> m.isAlive() && !m.isRemoved())
			.stream().min(java.util.Comparator.comparingDouble(m -> e.position().distanceToSqr(m.position())))
			.map(net.minecraft.world.entity.Entity::position).orElse(null);
	}
}

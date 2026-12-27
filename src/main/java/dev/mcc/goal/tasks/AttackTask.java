package dev.mcc.goal.tasks;

import dev.mcc.config.CompanionConfig;
import dev.mcc.entity.CompanionEntity;
import dev.mcc.goal.GoalSpec;
import dev.mcc.goal.GoalTask;
import dev.mcc.goal.GoalType;
import dev.mcc.goal.TaskStatus;
import java.util.Comparator;
import java.util.Set;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.monster.Monster;
import net.minecraft.world.item.component.SwingAnimation;

/**
 * Reflexive melee: close in on the nearest hostile within the threat radius
 * and hit it on a cooldown, until nothing is left to fight, health drops to
 * the flee threshold (the flee reflex then takes over), or it has gone on too
 * long. Mob types in combat.avoidTypes are never engaged.
 */
public final class AttackTask implements GoalTask {
	private final GoalSpec spec = new GoalSpec(GoalType.ATTACK, java.util.Map.of(), "reflex-fight");
	private int cooldown;
	private int engagedTicks;

	@Override public void start(CompanionEntity e) {
		e.equipWeapon();
	}

	@Override public TaskStatus tick(CompanionEntity e) {
		CompanionConfig.CombatGroup c = CompanionConfig.get().combat;
		if (e.getHealth() < c.fleeHealthBelow || ++engagedTicks > c.maxEngageTicks) return TaskStatus.DONE;
		Monster target = nearestTarget(e, c);
		if (target == null) return TaskStatus.DONE;

		e.getLookControl().setLookAt(target, 30f, 30f);
		if (cooldown > 0) cooldown--;
		if (e.isWithinMeleeAttackRange(target)) {
			e.navigator().stop();
			if (cooldown <= 0) {
				e.swing(InteractionHand.MAIN_HAND, SwingAnimation.DEFAULT);
				e.doHurtTarget((ServerLevel) e.level(), target);
				cooldown = c.attackCooldownTicks;
			}
		} else {
			e.navigator().follow(target, 1.0);
		}
		return TaskStatus.RUNNING;
	}

	/** Nearest living hostile inside the threat radius that we are willing to fight. */
	public static Monster nearestTarget(CompanionEntity e, CompanionConfig.CombatGroup c) {
		Set<String> avoid = Set.of(c.avoidTypes);
		return e.level().getEntitiesOfClass(Monster.class, e.getBoundingBox().inflate(c.threatRadius),
				m -> m.isAlive() && !m.isRemoved()
					&& !avoid.contains(BuiltInRegistries.ENTITY_TYPE.getKey(m.getType()).toString()))
			.stream().min(Comparator.comparingDouble(m -> e.distanceToSqr(m))).orElse(null);
	}

	@Override public void stop(CompanionEntity e) { e.navigator().stop(); }
	@Override public String progress() { return "ATTACK"; }
	@Override public GoalSpec spec() { return spec; }
}

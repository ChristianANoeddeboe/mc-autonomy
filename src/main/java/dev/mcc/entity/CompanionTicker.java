package dev.mcc.entity;

import dev.mcc.config.CompanionConfig;
import dev.mcc.entity.HungerTracker.TickResult;
import dev.mcc.nav.Navigator;
import java.util.Set;
import net.minecraft.core.BlockPos;
import net.minecraft.core.component.DataComponents;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.food.FoodProperties;
import net.minecraft.world.phys.Vec3;

/**
 * Per-tick companion logic, run from the server tick hook. Order:
 * item pickup, hunger, survival reflex (may preempt the current goal),
 * navigation, goal executor, idle mode behaviour (follow/stay/guard), brain.
 */
public final class CompanionTicker {
	private CompanionTicker() {}

	public static void tick(CompanionEntity e) {
		CompanionConfig cfg = CompanionConfig.get();
		if (!e.isAlive() || e.level().isClientSide()) return;

		ServerLevel level = (ServerLevel) e.level();

		ItemPickup.tick(e);

		boolean hasFood = e.inventory().bestFood().isPresent();
		TickResult h = e.hunger().tick(e.tickCount, hasFood);
		switch (h) {
			case STARVE_DAMAGE -> e.hurtServer(level, e.damageSources().starve(), (float) cfg.hunger.starveDamage);
			case HEAL -> e.heal(1f);
			case WANT_EAT -> eat(e);
			default -> {}
		}

		dev.mcc.survival.SurvivalReflexApplier.tick(e);

		e.navigator().tick();
		e.executor().tick();

		if (!modeBehaviour(e)) return; // moved to another dimension: this instance is gone

		e.brain().tick(e);
	}

	private static void eat(CompanionEntity e) {
		e.inventory().bestFood().ifPresent(food -> {
			FoodProperties fp = food.get(DataComponents.FOOD);
			int nutrition = fp != null ? fp.nutrition() : 1;
			e.inventory().remove(food.getItem(), 1);
			e.hunger().feed(nutrition);
			e.heal(nutrition * 0.1f);
			dev.mcc.MccMod.LOGGER.info("[MCC][eat] {} hunger={}", food.getItem(), e.hunger().get());
		});
	}

	/**
	 * What the companion does when it has no goal: keep up with the owner
	 * (FOLLOW) or hold its anchor (STAY/GUARD). Returns false if the entity was
	 * replaced by a cross-dimension teleport.
	 */
	private static boolean modeBehaviour(CompanionEntity e) {
		if (e.executor().busy()) return true;
		CompanionConfig.NavGroup n = CompanionConfig.get().nav;
		BehaviourMode mode = e.mode();

		if (mode == BehaviourMode.FOLLOW) {
			ServerPlayer p = e.owner().flatMap(o -> o.player()).orElse(null);
			if (p == null || !p.isAlive() || p.isSpectator()) return true;
			boolean sameLevel = p.level() == e.level();
			double d = sameLevel ? e.position().distanceTo(p.position()) : Double.MAX_VALUE;
			if (d > n.leashDist) {
				return leashTo(e, p);
			}
			if (d > n.followMaxDist) {
				e.navigator().follow(p, n.followMinDist);
			}
		} else if (e.anchor().isPresent()) {
			BlockPos anchor = e.anchor().get();
			double d = e.position().distanceTo(new Vec3(anchor.getX() + 0.5, anchor.getY(), anchor.getZ() + 0.5));
			if (d > 2.0) {
				e.navigator().goTo(anchor, 1.0);
			}
		}
		return true;
	}

	/** Too far behind (or in another dimension): rejoin the owner like a tamed wolf does. */
	private static boolean leashTo(CompanionEntity e, ServerPlayer p) {
		if (!p.onGround() && !p.isInWater()) return true; // wait until the owner is standing somewhere
		ServerLevel dest = p.level();
		BlockPos spot = Navigator.safeSpotNear(p, p.blockPosition());
		if (spot == null) return true;
		e.navigator().stop();
		boolean crossDimension = dest != e.level();
		e.teleportTo(dest, spot.getX() + 0.5, spot.getY(), spot.getZ() + 0.5, Set.of(), e.getYRot(), e.getXRot(), false);
		dev.mcc.MccMod.LOGGER.info("[MCC][nav] leash teleport to owner at {}{}", spot, crossDimension ? " (changed dimension)" : "");
		return !crossDimension;
	}
}

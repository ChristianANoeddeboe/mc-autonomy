package dev.mcc.nav;

import dev.mcc.config.CompanionConfig;
import dev.mcc.entity.CompanionEntity;
import net.minecraft.core.BlockPos;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.ai.navigation.PathNavigation;
import net.minecraft.world.level.Level;
import net.minecraft.world.phys.Vec3;

/**
 * The one place that drives the entity's PathNavigation.
 *
 * Callers set a destination with goTo()/follow() — both are idempotent, so a
 * goal may call them every tick — and read status(). tick() is called exactly
 * once per server tick (CompanionTicker) and advances the state machine:
 * arrival, no-progress detection with re-pathing, and a last-resort teleport
 * to a safe standing spot near the destination.
 */
public final class Navigator {
	public enum NavStatus { IDLE, MOVING, ARRIVED, NO_PATH }

	/** Speed modifier for PathNavigation: a multiplier on the MOVEMENT_SPEED attribute, not a speed. */
	private static final double SPEED_MODIFIER = 1.0;
	/** How often a moving target is re-pathed, and a finished-but-not-arrived path retried. */
	private static final int FOLLOW_REPATH_TICKS = 10;

	private final CompanionEntity entity;
	private final PathNavigation nav;
	private final CompanionConfig.NavGroup cfg;

	private NavStatus status = NavStatus.IDLE;
	private BlockPos target;
	private Entity followTarget;
	private double reachDist;
	private boolean teleportAllowed;
	private int repaths;
	private int ageTicks;
	private BlockPos lastPos;
	private int noProgressTicks;
	/** Where the last finished-but-not-arrived path ended. */
	private BlockPos deadEnd;

	public Navigator(CompanionEntity entity) {
		this.entity = entity;
		this.nav = entity.getNavigation();
		this.cfg = CompanionConfig.get().nav;
	}

	public NavStatus status() { return status; }

	public void goTo(BlockPos target, double reachDist) {
		goTo(target, reachDist, cfg.allowTeleport);
	}

	/** Walk to a block position. No-op if already heading there. */
	public void goTo(BlockPos target, double reachDist, boolean allowTeleport) {
		if (status == NavStatus.MOVING && followTarget == null && target.equals(this.target)) return;
		begin(reachDist, allowTeleport);
		this.target = target.immutable();
		this.followTarget = null;
		nav.moveTo(target.getX() + 0.5, target.getY(), target.getZ() + 0.5, SPEED_MODIFIER);
	}

	/** Walk to a (possibly moving) entity. No-op if already following it. */
	public void follow(Entity target, double reachDist) {
		if (status == NavStatus.MOVING && followTarget == target) return;
		begin(reachDist, cfg.allowTeleport);
		this.target = null;
		this.followTarget = target;
		nav.moveTo(target, SPEED_MODIFIER);
	}

	private void begin(double reachDist, boolean allowTeleport) {
		this.reachDist = reachDist;
		this.teleportAllowed = allowTeleport;
		this.repaths = 0;
		this.ageTicks = 0;
		this.noProgressTicks = 0;
		this.deadEnd = null;
		this.lastPos = entity.blockPosition();
		this.status = NavStatus.MOVING;
	}

	public void stop() {
		nav.stop();
		target = null;
		followTarget = null;
		status = NavStatus.IDLE;
	}

	/** Advance one server tick. Called once per tick by CompanionTicker. */
	public NavStatus tick() {
		if (status != NavStatus.MOVING) return status;
		if (followTarget != null && (followTarget.isRemoved() || followTarget.level() != entity.level())) {
			return finish(NavStatus.NO_PATH);
		}

		Vec3 goal = goal();
		if (entity.position().distanceTo(goal) <= reachDist) {
			return finish(NavStatus.ARRIVED);
		}

		ageTicks++;
		if (ageTicks > cfg.goalTimeoutTicks) {
			return teleportFallback(goal);
		}

		BlockPos here = entity.blockPosition();
		if (here.equals(lastPos)) {
			noProgressTicks++;
		} else {
			noProgressTicks = 0;
			lastPos = here;
		}
		if (noProgressTicks >= cfg.stuckTicks) {
			noProgressTicks = 0;
			if (++repaths > cfg.maxRepaths) {
				return teleportFallback(goal);
			}
			repath(true);
		} else if (ageTicks % FOLLOW_REPATH_TICKS == 0 && (followTarget != null || nav.isDone())) {
			if (followTarget == null) {
				// a fresh path that ends where the last one did: this is as close as walking gets
				if (!teleportAllowed && here.equals(deadEnd)) return finish(NavStatus.NO_PATH);
				deadEnd = here;
			}
			repath(false);
		}
		return status;
	}

	private void repath(boolean jitter) {
		if (followTarget != null) {
			nav.moveTo(followTarget, SPEED_MODIFIER);
		} else {
			int dx = jitter ? entity.getRandom().nextInt(3) - 1 : 0;
			int dz = jitter ? entity.getRandom().nextInt(3) - 1 : 0;
			nav.moveTo(target.getX() + dx + 0.5, target.getY(), target.getZ() + dz + 0.5, SPEED_MODIFIER);
		}
	}

	private Vec3 goal() {
		return followTarget != null ? followTarget.position()
			: new Vec3(target.getX() + 0.5, target.getY(), target.getZ() + 0.5);
	}

	private NavStatus finish(NavStatus result) {
		nav.stop();
		status = result;
		return status;
	}

	private NavStatus teleportFallback(Vec3 goal) {
		if (teleportAllowed && entity.position().distanceTo(goal) <= cfg.teleportMaxDist) {
			BlockPos spot = safeSpotNear(entity, BlockPos.containing(goal));
			if (spot != null) {
				entity.teleportTo(spot.getX() + 0.5, spot.getY(), spot.getZ() + 0.5);
				dev.mcc.MccMod.LOGGER.info("[MCC][nav] teleport-fallback to {}", spot);
				return finish(NavStatus.ARRIVED);
			}
		}
		return finish(NavStatus.NO_PATH);
	}

	/**
	 * Nearest position around `center` where the entity can stand: something to
	 * stand on below and no collision for its body. Null if there is none close by.
	 */
	public static BlockPos safeSpotNear(Entity entity, BlockPos center) {
		Level level = entity.level();
		BlockPos best = null;
		double bestDist = Double.MAX_VALUE;
		for (BlockPos p : BlockPos.betweenClosed(center.offset(-2, -2, -2), center.offset(2, 2, 2))) {
			if (level.getBlockState(p.below()).getCollisionShape(level, p.below()).isEmpty()) continue;
			Vec3 feet = new Vec3(p.getX() + 0.5, p.getY(), p.getZ() + 0.5);
			if (!level.noCollision(entity, entity.getBoundingBox().move(feet.subtract(entity.position())))) continue;
			double d = p.distSqr(center);
			if (d < bestDist) {
				bestDist = d;
				best = p.immutable();
			}
		}
		return best;
	}
}

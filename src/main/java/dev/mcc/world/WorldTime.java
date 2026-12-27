package dev.mcc.world;

import dev.mcc.config.CompanionConfig;
import net.minecraft.world.level.Level;

/**
 * Single place that answers "is it night?". 26.x replaced Level.getDayTime()
 * with per-dimension world clocks; the day/night cycle is still 24000 ticks.
 */
public final class WorldTime {
	public static final long DAY_LENGTH = 24000L;

	private WorldTime() {}

	/** Time of day in [0, 24000) on the level's default clock. */
	public static long timeOfDay(Level level) {
		return Math.floorMod(level.getDefaultClockTime(), DAY_LENGTH);
	}

	public static boolean isNight(Level level) {
		CompanionConfig.SleepGroup s = CompanionConfig.get().sleep;
		return isNight(timeOfDay(level), s.nightStart, s.nightEnd);
	}

	/** Pure check: night is the window [nightStart, nightEnd], wrapping past midnight if start > end. */
	public static boolean isNight(long timeOfDay, int nightStart, int nightEnd) {
		if (nightStart <= nightEnd) {
			return timeOfDay >= nightStart && timeOfDay <= nightEnd;
		}
		return timeOfDay >= nightStart || timeOfDay <= nightEnd;
	}
}

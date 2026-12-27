package dev.mcc.world;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class WorldTimeTest {
	@Test
	void defaultWindowIsNightBetween13000And23000() {
		assertFalse(WorldTime.isNight(0, 13000, 23000));      // sunrise
		assertFalse(WorldTime.isNight(6000, 13000, 23000));   // noon
		assertFalse(WorldTime.isNight(12999, 13000, 23000));
		assertTrue(WorldTime.isNight(13000, 13000, 23000));
		assertTrue(WorldTime.isNight(18000, 13000, 23000));   // midnight
		assertTrue(WorldTime.isNight(23000, 13000, 23000));
		assertFalse(WorldTime.isNight(23001, 13000, 23000));
	}

	@Test
	void windowMayWrapPastMidnight() {
		assertTrue(WorldTime.isNight(23500, 22000, 1000));
		assertTrue(WorldTime.isNight(500, 22000, 1000));
		assertFalse(WorldTime.isNight(12000, 22000, 1000));
	}
}

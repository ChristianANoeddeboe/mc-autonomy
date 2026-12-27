package dev.mcc;

import dev.mcc.entity.CompanionEntity;
import dev.mcc.entity.CompanionTicker;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerEntityEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;

/**
 * Server-side wiring: keeps the CompanionManager index in step with entities
 * entering/leaving the world, and drives the per-tick companion logic.
 *
 * The tick runs from END_SERVER_TICK rather than Entity.tick() because that
 * hook fires even on a headless server with no players online.
 */
public final class ServerHooks {
	private ServerHooks() {}

	public static void register() {
		ServerEntityEvents.ENTITY_LOAD.register((entity, level) -> {
			if (entity instanceof CompanionEntity c) CompanionManager.onLoad(c);
		});
		ServerEntityEvents.ENTITY_UNLOAD.register((entity, level) -> {
			if (entity instanceof CompanionEntity c) CompanionManager.onUnload(c);
		});
		ServerLifecycleEvents.SERVER_STOPPED.register(server -> CompanionManager.clear());
		ServerTickEvents.END_SERVER_TICK.register(server -> CompanionManager.forEachCompanion(CompanionTicker::tick));
	}
}

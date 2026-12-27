package dev.mcc.client;

import dev.mcc.CompanionRegistry;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.rendering.v1.EntityRendererRegistry;

/** Client entrypoint (fabric.mod.json "client"): registers the companion renderer. */
public final class MccClient implements ClientModInitializer {
	@Override
	public void onInitializeClient() {
		EntityRendererRegistry.register(CompanionRegistry.TYPE, CompanionRenderer::new);
	}
}

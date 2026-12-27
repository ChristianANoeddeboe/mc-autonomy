package dev.mcc;

import dev.mcc.chat.ChatParser;
import dev.mcc.owner.PlayerOwner;
import net.fabricmc.fabric.api.message.v1.ServerMessageEvents;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;

/**
 * Routes chat addressed to the companion ("companion: ...", see
 * config chat.prefixes) into the sender's companion's brain. The message is
 * still broadcast as normal chat. The `mc-companion say` command drives the
 * same brain entry point for the console.
 */
public final class ChatListener {
	private ChatListener() {}

	public static void register() {
		ServerMessageEvents.ALLOW_CHAT_MESSAGE.register((message, sender, params) -> {
			String raw = message.signedContent();
			if (ChatParser.isAddressed(raw)) {
				String stripped = ChatParser.strip(raw);
				MinecraftServer server = sender.level().getServer();
				// Brain and executor are server-thread only.
				server.execute(() -> deliver(sender, stripped));
			}
			return true;
		});
	}

	private static void deliver(ServerPlayer sender, String text) {
		CompanionManager.forOwner(sender.getUUID()).ifPresentOrElse(c -> {
			MccMod.LOGGER.info("[MCC][hear] {}: {} (intent={})",
				sender.getGameProfile().name(), text, ChatParser.parse(text).type());
			PlayerOwner owner = new PlayerOwner(sender);
			c.setOwner(owner);
			c.brain().onPlayerMessage(owner, text);
		}, () -> MccMod.LOGGER.info("[MCC][hear] {} has no companion; ignoring '{}'",
			sender.getGameProfile().name(), text));
	}
}

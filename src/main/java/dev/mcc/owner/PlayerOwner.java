package dev.mcc.owner;

import java.util.Optional;
import java.util.UUID;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.phys.Vec3;

/**
 * A real player, tracked by UUID. The ServerPlayer is looked up on every call
 * because the instance is replaced on respawn and gone after a logout — holding
 * the object would leave the companion following a dead reference.
 */
public final class PlayerOwner implements Owner {
	private final MinecraftServer server;
	private final UUID id;
	private final String name;
	private Vec3 lastPos;

	public PlayerOwner(ServerPlayer player) {
		this(player.level().getServer(), player.getUUID(), player.getGameProfile().name(), player.position());
	}

	/** For an owner restored from save data, who may be offline right now. */
	public PlayerOwner(MinecraftServer server, UUID id, String name, Vec3 lastKnownPos) {
		this.server = server;
		this.id = id;
		this.name = name;
		this.lastPos = lastKnownPos;
	}

	@Override public UUID id() { return id; }
	@Override public String name() { return name; }

	/** Current position, or the last known one while the player is offline. */
	@Override public Vec3 pos() {
		player().ifPresent(p -> lastPos = p.position());
		return lastPos;
	}

	@Override public void sendMessage(String text) {
		player().ifPresent(p -> p.sendSystemMessage(Component.literal(text)));
	}

	@Override public Optional<ServerPlayer> player() {
		return Optional.ofNullable(server.getPlayerList().getPlayer(id));
	}
}

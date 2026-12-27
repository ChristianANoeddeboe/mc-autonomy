package dev.mcc;

import dev.mcc.entity.CompanionEntity;
import dev.mcc.owner.ConsoleOwner;
import dev.mcc.owner.Owner;
import dev.mcc.owner.PlayerOwner;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.phys.Vec3;

/**
 * Index of the companions currently loaded on the server, by owner UUID.
 *
 * The index is driven by entity load/unload events (see ServerHooks), not by
 * the spawn command, so a companion that comes back from disk — after a server
 * restart or a chunk reload, in any dimension — is tracked and ticked again.
 * The owner is stored on the entity itself (CompanionEntity save data).
 */
public final class CompanionManager {
	/** Stable identity for the server console source (commands without a player). */
	public static final UUID CONSOLE_ID = UUID.fromString("00000000-0000-0000-0000-000000000042");
	private static final Map<UUID, CompanionEntity> BY_OWNER = new ConcurrentHashMap<>();
	/** Duplicates found during entity load; removed from the tick hook, never mid-load. */
	private static final List<CompanionEntity> DUPLICATES = new ArrayList<>();

	private CompanionManager() {}

	/** Rebuild an Owner from saved data. */
	public static Owner ownerFor(MinecraftServer server, UUID id, String name, Vec3 pos) {
		return CONSOLE_ID.equals(id)
			? new ConsoleOwner(server, id, "console", pos)
			: new PlayerOwner(server, id, name, pos);
	}

	public static boolean spawn(ServerLevel level, Owner owner, double x, double y, double z) {
		if (forOwner(owner.id()).isPresent()) {
			MccMod.LOGGER.info("[MCC][spawn] owner already has a companion, refusing second");
			return false;
		}
		CompanionEntity e = new CompanionEntity(CompanionRegistry.TYPE, level);
		e.setPos(x, y, z);
		e.setOwner(owner);
		e.setCustomName(net.minecraft.network.chat.Component.literal(dev.mcc.config.CompanionConfig.get().chat.name));
		e.setCustomNameVisible(true);
		level.addFreshEntity(e); // fires the load event -> onLoad registers it
		BY_OWNER.put(owner.id(), e);
		MccMod.LOGGER.info("[MCC][spawn] id={} at {},{} {} owner={}", e.getUUID(), (int) x, (int) y, (int) z, owner.name());
		return true;
	}

	/** A companion entered the world (fresh spawn, chunk load, or dimension change). */
	public static void onLoad(CompanionEntity e) {
		Optional<Owner> owner = e.owner();
		if (owner.isEmpty()) {
			MccMod.LOGGER.info("[MCC][load] companion {} has no owner; it will stay idle", e.getUUID());
			return;
		}
		UUID ownerId = owner.get().id();
		CompanionEntity existing = BY_OWNER.get(ownerId);
		if (existing != null && existing != e && existing.isAlive() && !existing.getUUID().equals(e.getUUID())) {
			// The owner spawned a new companion while this one was unloaded. One per owner:
			// the returning one is retired and leaves its belongings behind.
			MccMod.LOGGER.info("[MCC][load] owner {} already has companion {}; retiring duplicate {}",
				owner.get().name(), existing.getUUID(), e.getUUID());
			DUPLICATES.add(e);
			return;
		}
		BY_OWNER.put(ownerId, e);
		MccMod.LOGGER.info("[MCC][load] companion {} owner={}", e.getUUID(), owner.get().name());
	}

	/** A companion left the world for any reason (death, despawn, chunk unload). */
	public static void onUnload(CompanionEntity e) {
		e.owner().ifPresent(o -> BY_OWNER.remove(o.id(), e));
	}

	/** Server stopped: the next world starts with an empty index. */
	public static void clear() {
		BY_OWNER.clear();
		DUPLICATES.clear();
	}

	public static Optional<CompanionEntity> forOwner(UUID ownerId) {
		CompanionEntity e = BY_OWNER.get(ownerId);
		if (e == null) return Optional.empty();
		if (e.isAlive() && !e.isRemoved()) return Optional.of(e);
		BY_OWNER.remove(ownerId, e);
		return Optional.empty();
	}

	public static boolean despawn(UUID ownerId) {
		CompanionEntity e = BY_OWNER.remove(ownerId);
		if (e == null) return false;
		e.discard();
		MccMod.LOGGER.info("[MCC][despawn] id={} owner={}", e.getUUID(), ownerId);
		return true;
	}

	public static Set<UUID> byOwnerIds() {
		return Set.copyOf(BY_OWNER.keySet());
	}

	/** Server tick hook: retire duplicates, then run every live companion in any dimension. */
	public static void forEachCompanion(Consumer<CompanionEntity> action) {
		if (!DUPLICATES.isEmpty()) {
			for (CompanionEntity dup : DUPLICATES) {
				if (dup.isRemoved()) continue;
				if (dup.level() instanceof ServerLevel sl) dup.dropInventory(sl);
				dup.discard();
			}
			DUPLICATES.clear();
		}
		for (CompanionEntity e : List.copyOf(BY_OWNER.values())) {
			if (e.isAlive() && !e.isRemoved()) action.accept(e);
		}
	}
}

package dev.mcc.entity;

import dev.mcc.config.CompanionConfig;
import dev.mcc.goal.GoalExecutor;
import dev.mcc.llm.CompanionBrain;
import dev.mcc.nav.Navigator;
import dev.mcc.owner.Owner;
import java.util.Optional;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.damagesource.DamageSource;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.PathfinderMob;
import net.minecraft.world.entity.ai.attributes.AttributeSupplier;
import net.minecraft.world.entity.ai.attributes.Attributes;
import net.minecraft.world.entity.ai.goal.FloatGoal;
import net.minecraft.world.entity.ai.goal.LookAtPlayerGoal;
import net.minecraft.world.entity.ai.goal.RandomLookAroundGoal;
import net.minecraft.world.entity.ai.navigation.GroundPathNavigation;
import net.minecraft.world.entity.ai.navigation.PathNavigation;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.level.Level;

/**
 * The companion mob. Extends PathfinderMob so we inherit GroundPathNavigation,
 * GoalSelector, FloatGoal (drowning) for free. Navigation is NOT driven by
 * registerGoals here — the deterministic GoalExecutor owns movement via
 * Navigator. This class exposes the sub-systems and the behaviour mode.
 */
public final class CompanionEntity extends PathfinderMob {
	private final CompanionInventory inventory;
	private final HungerTracker hunger;
	private final Navigator navigator;
	private final GoalExecutor executor;
	private final CompanionBrain brain;
	private final dev.mcc.llm.ConversationMemory memory;

	private Owner owner;
	private BehaviourMode mode = BehaviourMode.FOLLOW;
	private net.minecraft.core.BlockPos anchor;
	private long lastHurtTick = Integer.MIN_VALUE;

	public CompanionEntity(EntityType<? extends PathfinderMob> type, Level level) {
		super(type, level);
		this.setPersistenceRequired();
		this.inventory = new CompanionInventory(CompanionConfig.get().items.inventorySize);
		this.hunger = new HungerTracker();
		this.navigator = new Navigator(this);
		this.executor = new GoalExecutor(this);
		this.brain = new CompanionBrain(this);
		this.memory = new dev.mcc.llm.ConversationMemory(CompanionConfig.get().llm.memoryLines);
		if (level instanceof ServerLevel) {
			this.registerGoals();
		}
		if (level instanceof ServerLevel) {
			// A plan goal that fails is reported to the owner in words; reflexes stay silent.
			this.executor.setListener(r -> {
				boolean reflex = switch (r.spec().type()) { case FLEE, EAT, ATTACK -> true; default -> false; };
				if (r.status() == dev.mcc.goal.TaskStatus.FAILED && !reflex) say("I couldn't do that: " + r.reason() + ".");
			});
		}
		// Whatever is in the hand was moved out of the inventory (equipBestTool); never lose it on death.
		this.setGuaranteedDrop(net.minecraft.world.entity.EquipmentSlot.MAINHAND);
	}

	public static AttributeSupplier.Builder createAttributes() {
		CompanionConfig.EntityGroup cfg = CompanionConfig.get().entity;
		return PathfinderMob.createMobAttributes()
			.add(Attributes.MAX_HEALTH, cfg.maxHealth)
			.add(Attributes.MOVEMENT_SPEED, cfg.moveSpeed)
			.add(Attributes.FOLLOW_RANGE, cfg.followRange)
			.add(Attributes.ATTACK_DAMAGE, 3.0);
	}

	@Override
	protected PathNavigation createNavigation(Level level) {
		GroundPathNavigation nav = new GroundPathNavigation(this, level);
		nav.setCanOpenDoors(true);
		nav.setCanFloat(true);
		return nav;
	}

	@Override
	protected void registerGoals() {
		this.goalSelector.addGoal(0, new FloatGoal(this));
		this.goalSelector.addGoal(8, new LookAtPlayerGoal(this, Player.class, 8f));
		this.goalSelector.addGoal(9, new RandomLookAroundGoal(this));
	}

	@Override
	public int getMaxFallDistance() {
		return (int) CompanionConfig.get().entity.maxFallDistance;
	}

	@Override
	public boolean removeWhenFarAway(double distance) {
		return false;
	}

	@Override
	public boolean isAlwaysTicking() {
		// Keep ticking in a headless server with no players — otherwise the
		// world pauses and the companion's tick() never runs (headless gate).
		return true;
	}

	@Override
	public void tick() {
		super.tick();
		// Deterministic logic (hunger/goals/hunger tick) is driven from
		// ServerHooks via ServerTickEvents.END_SERVER_TICK, NOT here — that
		// hook fires even in a headless empty world, and avoids double-ticking
		// when a real player is present.
	}

	// ---- persistence --------------------------------------------------------

	@Override
	protected void addAdditionalSaveData(net.minecraft.world.level.storage.ValueOutput out) {
		super.addAdditionalSaveData(out);
		net.minecraft.world.level.storage.ValueOutput c = out.child("mcc");
		net.minecraft.world.ContainerHelper.saveAllItems(c, inventory.raw().getItems());
		c.putInt("hunger", hunger.get());
		c.putString("mode", mode.name());
		if (anchor != null) c.store("anchor", net.minecraft.core.BlockPos.CODEC, anchor);
		var savedMemory = c.list("memory", com.mojang.serialization.Codec.STRING);
		memory.encode().forEach(savedMemory::add);
		if (owner != null) {
			c.store("owner", net.minecraft.core.UUIDUtil.CODEC, owner.id());
			c.putString("ownerName", owner.name());
		}
	}

	@Override
	protected void readAdditionalSaveData(net.minecraft.world.level.storage.ValueInput in) {
		super.readAdditionalSaveData(in);
		in.child("mcc").ifPresent(c -> {
			net.minecraft.world.ContainerHelper.loadAllItems(c, inventory.raw().getItems());
			hunger.set(c.getIntOr("hunger", hunger.get()));
			try {
				mode = BehaviourMode.valueOf(c.getStringOr("mode", mode.name()));
			} catch (IllegalArgumentException ignored) {
				// unknown mode in an old save: keep the default
			}
			anchor = c.read("anchor", net.minecraft.core.BlockPos.CODEC).orElse(null);
			memory.decode(c.listOrEmpty("memory", com.mojang.serialization.Codec.STRING));
			c.read("owner", net.minecraft.core.UUIDUtil.CODEC).ifPresent(id -> {
				if (level() instanceof ServerLevel sl) {
					owner = dev.mcc.CompanionManager.ownerFor(sl.getServer(), id, c.getStringOr("ownerName", ""), position());
				}
			});
		});
	}

	/** Everything carried is dropped where the companion dies (not subject to the mob-loot gamerule). */
	@Override
	protected void dropEquipment(ServerLevel level) {
		super.dropEquipment(level);
		dropInventory(level);
	}

	/** Empties the inventory onto the ground at the companion's feet. */
	public void dropInventory(ServerLevel level) {
		for (net.minecraft.world.item.ItemStack stack : inventory.raw().removeAllItems()) {
			if (!stack.isEmpty()) this.spawnAtLocation(level, stack);
		}
	}

	/**
	 * Put the best tool for this block in the main hand. The stack is MOVED
	 * between inventory and hand (never shared), so a tool exists exactly once
	 * and survives save/load without duplicating.
	 */
	public void equipBestTool(net.minecraft.world.level.block.state.BlockState state) {
		net.minecraft.world.entity.EquipmentSlot hand = net.minecraft.world.entity.EquipmentSlot.MAINHAND;
		net.minecraft.world.item.ItemStack held = getItemBySlot(hand);
		int slot = inventory.bestToolSlot(state, held);
		if (slot < 0) return; // what we hold is already the best choice
		net.minecraft.world.item.ItemStack tool = inventory.raw().removeItemNoUpdate(slot);
		setItemSlot(hand, tool);
		if (!held.isEmpty()) {
			net.minecraft.world.item.ItemStack rest = inventory.add(held);
			if (!rest.isEmpty() && level() instanceof ServerLevel sl) this.spawnAtLocation(sl, rest);
		}
	}

	/** Move a sword (else an axe) from the inventory into the main hand, if not already holding one. */
	public void equipWeapon() {
		net.minecraft.world.entity.EquipmentSlot hand = net.minecraft.world.entity.EquipmentSlot.MAINHAND;
		net.minecraft.world.item.ItemStack held = getItemBySlot(hand);
		if (held.is(net.minecraft.tags.ItemTags.SWORDS)) return;
		int slot = inventory.firstSlot(st -> st.is(net.minecraft.tags.ItemTags.SWORDS));
		if (slot < 0 && !held.is(net.minecraft.tags.ItemTags.AXES)) {
			slot = inventory.firstSlot(st -> st.is(net.minecraft.tags.ItemTags.AXES));
		}
		if (slot < 0) return;
		setItemSlot(hand, inventory.raw().removeItemNoUpdate(slot));
		if (!held.isEmpty()) {
			net.minecraft.world.item.ItemStack rest = inventory.add(held);
			if (!rest.isEmpty() && level() instanceof ServerLevel sl) this.spawnAtLocation(sl, rest);
		}
	}

	@Override
	public void remove(RemovalReason reason) {
		super.remove(reason);
		// This instance is finished (death, despawn or chunk unload): release the LLM client's threads.
		brain.shutdown();
	}

	@Override
	public boolean hurtServer(ServerLevel level, DamageSource source, float amount) {
		boolean hurt = super.hurtServer(level, source, amount);
		// only an attack is a reason to fight back, not a fall or a cactus
		if (hurt && source.getEntity() instanceof net.minecraft.world.entity.monster.Monster) this.lastHurtTick = this.tickCount;
		return hurt;
	}

	// ---- public component accessors ----------------------------------------

	public CompanionInventory inventory() { return inventory; }
	public HungerTracker hunger() { return hunger; }
	public Navigator navigator() { return navigator; }
	public GoalExecutor executor() { return executor; }
	public CompanionBrain brain() { return brain; }
	public BehaviourMode mode() { return mode; }
	public void setMode(BehaviourMode m) { this.mode = m; }
	public Optional<Owner> owner() { return Optional.ofNullable(owner); }
	public void setOwner(Owner o) { this.owner = o; }
	public Optional<net.minecraft.core.BlockPos> anchor() { return Optional.ofNullable(anchor); }
	public void setAnchor(net.minecraft.core.BlockPos p) { this.anchor = p; }
	/** Living hostiles within `radius` that it can see; what lurks behind walls or in a cave below doesn't count. */
	public java.util.List<net.minecraft.world.entity.monster.Monster> hostilesInView(double radius) {
		return level().getEntitiesOfClass(net.minecraft.world.entity.monster.Monster.class,
			getBoundingBox().inflate(radius), m -> m.isAlive() && getSensing().hasLineOfSight(m));
	}

	/** When a hostile last hurt it. */
	public long lastHurtTick() { return lastHurtTick; }

	public dev.mcc.llm.ConversationMemory memory() { return memory; }

	/** Speak to the owner. Everything said is remembered as part of the conversation. */
	public void say(String text) {
		memory.add(dev.mcc.llm.ConversationMemory.Who.COMPANION, text);
		owner().ifPresent(o -> o.sendMessage(CompanionConfig.get().chat.name + ": " + text));
		dev.mcc.MccMod.LOGGER.info("[MCC][say] {}", text);
	}

}
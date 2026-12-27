package dev.mcc.goal.tasks;

import dev.mcc.entity.CompanionEntity;
import dev.mcc.goal.GoalSpec;
import dev.mcc.goal.GoalTask;
import dev.mcc.goal.TaskStatus;
import dev.mcc.nav.Navigator.NavStatus;
import dev.mcc.world.BlockScanner;
import dev.mcc.world.CraftingHelper;
import dev.mcc.world.ItemResolver;
import java.util.List;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;

/**
 * Craft at least `count` of an item from what the companion carries, using
 * real recipes (ingredients are consumed). Recipes larger than 2x2 need a
 * crafting table: it walks to one nearby, or places one it is carrying.
 * Fails honestly, naming the missing ingredient.
 */
public final class CraftGoal implements GoalTask {
	private static final int TABLE_SEARCH_RADIUS = 12;
	private static final int TICKS_PER_CRAFT = 10;

	private final GoalSpec spec;
	private final Item result;
	private final int count;
	private List<CraftingHelper.Layout> recipes;
	private BlockPos table;
	private int made;
	private int cooldown;
	private String failure = "";

	public CraftGoal(GoalSpec spec, CompanionEntity entity) {
		this.spec = spec;
		this.result = ItemResolver.item(spec.strParam("item", spec.strParam("block", ""))).orElse(null);
		this.count = Math.max(1, spec.intParam("count", 1));
	}

	@Override public void start(CompanionEntity e) {}

	@Override public TaskStatus tick(CompanionEntity e) {
		if (result == null) return failed("I don't know what '" + spec.strParam("item", "") + "' is");
		ServerLevel level = (ServerLevel) e.level();
		if (made >= count) {
			dev.mcc.MccMod.LOGGER.info("[MCC][craft] {} x{} DONE", ItemResolver.idOf(result), made);
			return TaskStatus.DONE;
		}
		if (cooldown > 0) { cooldown--; return TaskStatus.RUNNING; }

		if (recipes == null) recipes = CraftingHelper.recipesFor(level, result);
		if (recipes.isEmpty()) return failed("I don't know how to craft " + name());

		// first recipe we have the ingredients for
		CraftingHelper.Layout layout = null;
		String missing = "";
		for (CraftingHelper.Layout candidate : recipes) {
			CraftingHelper.Result dry = CraftingHelper.craft(level, e.inventory(), candidate, false);
			if (dry.ok()) { layout = candidate; break; }
			if (missing.isEmpty()) missing = dry.missing();
		}
		if (layout == null) {
			return failed("I need " + missing + " to craft " + name() + (made > 0 ? " (made " + made + ")" : ""));
		}

		if (layout.needsTable()) {
			TaskStatus atTable = goToTable(e, level);
			if (atTable != TaskStatus.DONE) return atTable;
		}

		CraftingHelper.Result crafted = CraftingHelper.craft(level, e.inventory(), layout, true);
		if (!crafted.ok()) return failed("I need " + crafted.missing() + " to craft " + name());
		made += crafted.output().getCount();
		store(e, level, crafted.output());
		crafted.remainders().forEach(r -> store(e, level, r));
		cooldown = TICKS_PER_CRAFT;
		dev.mcc.MccMod.LOGGER.info("[MCC][craft] {} ({}/{})", ItemResolver.idOf(result), made, count);
		return TaskStatus.RUNNING;
	}

	/** DONE when standing at a crafting table, RUNNING while walking to one, FAILED if there is none. */
	private TaskStatus goToTable(CompanionEntity e, ServerLevel level) {
		if (table != null && !level.getBlockState(table).is(Blocks.CRAFTING_TABLE)) table = null;
		if (table == null) {
			table = BlockScanner.findBlocks(level, e.blockPosition(), TABLE_SEARCH_RADIUS, 4, Blocks.CRAFTING_TABLE, 1)
				.stream().findFirst().orElse(null);
		}
		if (table == null) {
			Item tableItem = Blocks.CRAFTING_TABLE.asItem();
			if (!e.inventory().has(tableItem, 1)) return failed("I need a crafting table to craft " + name());
			BlockPos spot = placeSpot(e, level);
			if (spot == null) return failed("there's no room to put down a crafting table");
			e.inventory().remove(tableItem, 1);
			level.setBlock(spot, Blocks.CRAFTING_TABLE.defaultBlockState(), Block.UPDATE_ALL);
			table = spot;
			dev.mcc.MccMod.LOGGER.info("[MCC][craft] placed crafting table at {}", spot.toShortString());
		}
		if (e.position().distanceTo(net.minecraft.world.phys.Vec3.atCenterOf(table)) <= 3.5) {
			e.navigator().stop();
			return TaskStatus.DONE;
		}
		e.navigator().goTo(table, 2.5, false);
		if (e.navigator().status() == NavStatus.NO_PATH) return failed("I can't get to the crafting table");
		return TaskStatus.RUNNING;
	}

	/** A free block beside the companion with solid ground under it. */
	private static BlockPos placeSpot(CompanionEntity e, ServerLevel level) {
		for (Direction d : Direction.Plane.HORIZONTAL) {
			BlockPos p = e.blockPosition().relative(d);
			if (level.getBlockState(p).isAir() && level.getBlockState(p.below()).isSolid()) return p;
		}
		return null;
	}

	private static void store(CompanionEntity e, ServerLevel level, ItemStack stack) {
		ItemStack rest = e.inventory().add(stack);
		if (!rest.isEmpty()) e.spawnAtLocation(level, rest);
	}

	private String name() { return ItemResolver.idOf(result).replace("minecraft:", "").replace('_', ' '); }

	private TaskStatus failed(String reason) {
		failure = reason;
		dev.mcc.MccMod.LOGGER.info("[MCC][craft] FAILED reason={}", reason);
		return TaskStatus.FAILED;
	}

	@Override public void stop(CompanionEntity e) { e.navigator().stop(); }
	@Override public String progress() { return "CRAFT " + (result != null ? ItemResolver.idOf(result) : "?") + " " + made + "/" + count; }
	@Override public String failure() { return failure.isEmpty() ? progress() : failure; }
	@Override public GoalSpec spec() { return spec; }
}

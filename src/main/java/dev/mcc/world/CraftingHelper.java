package dev.mcc.world;

import dev.mcc.entity.CompanionInventory;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.crafting.CraftingInput;
import net.minecraft.world.item.crafting.CraftingRecipe;
import net.minecraft.world.item.crafting.Ingredient;
import net.minecraft.world.item.crafting.RecipeHolder;
import net.minecraft.world.item.crafting.ShapedRecipe;
import net.minecraft.world.item.crafting.ShapelessRecipe;
import net.minecraft.world.item.crafting.display.RecipeDisplay;
import net.minecraft.world.item.crafting.display.SlotDisplayContext;

/**
 * Real crafting against the vanilla recipe manager: finds the shaped/shapeless
 * recipes that produce an item, lays the companion's own stacks out in the
 * recipe's grid, lets the recipe itself match and assemble, and only then
 * consumes the ingredients. Nothing is created from nothing.
 */
public final class CraftingHelper {
	private CraftingHelper() {}

	/** A recipe laid out as a grid of ingredient slots (empty = nothing in that cell). */
	public record Layout(CraftingRecipe recipe, int width, int height, List<Optional<Ingredient>> cells) {
		/** A 2x2 grid is the hand-crafting limit; anything larger needs a table. */
		public boolean needsTable() { return width > 2 || height > 2; }
	}

	/**
	 * Outcome of one craft attempt: an output stack (plus leftover containers
	 * such as empty buckets), or a description of the first missing ingredient.
	 */
	public record Result(ItemStack output, String missing, List<ItemStack> remainders) {
		public boolean ok() { return !output.isEmpty(); }
		static Result missing(String what) { return new Result(ItemStack.EMPTY, what, List.of()); }
	}

	/** Every shaped/shapeless recipe whose result is the given item. */
	public static List<Layout> recipesFor(ServerLevel level, Item result) {
		List<Layout> out = new ArrayList<>();
		var ctx = SlotDisplayContext.fromLevel(level);
		for (RecipeHolder<?> holder : level.recipeAccess().getRecipes()) {
			if (!(holder.value() instanceof CraftingRecipe recipe) || recipe.isSpecial()) continue;
			boolean produces = false;
			for (RecipeDisplay display : recipe.display()) {
				if (display.result().resolveForFirstStack(ctx).is(result)) { produces = true; break; }
			}
			if (!produces) continue;
			layout(recipe).ifPresent(out::add);
		}
		// simplest recipes first: fewer ingredients, hand-craftable before table-only
		out.sort(java.util.Comparator.comparingInt((Layout l) -> l.needsTable() ? 1 : 0)
			.thenComparingInt(l -> (int) l.cells().stream().filter(Optional::isPresent).count()));
		return out;
	}

	private static Optional<Layout> layout(CraftingRecipe recipe) {
		if (recipe instanceof ShapedRecipe shaped) {
			int w = shaped.getWidth(), h = shaped.getHeight();
			List<Optional<Ingredient>> cells = new ArrayList<>(java.util.Collections.nCopies(w * h, Optional.<Ingredient>empty()));
			// placementInfo lists the non-empty ingredients and, per grid slot, which one goes there (-1 = empty)
			List<Ingredient> ingredients = shaped.placementInfo().ingredients();
			var slotToIngredient = shaped.placementInfo().slotsToIngredientIndex();
			for (int slot = 0; slot < slotToIngredient.size() && slot < w * h; slot++) {
				int idx = slotToIngredient.getInt(slot);
				if (idx >= 0) cells.set(slot, Optional.of(ingredients.get(idx)));
			}
			return Optional.of(new Layout(recipe, w, h, cells));
		}
		if (recipe instanceof ShapelessRecipe shapeless) {
			List<Ingredient> ingredients = shapeless.placementInfo().ingredients();
			int n = ingredients.size();
			int w = n <= 4 ? Math.min(n, 2) : 3;
			int h = Math.max(1, (int) Math.ceil(n / (double) Math.max(1, w)));
			List<Optional<Ingredient>> cells = new ArrayList<>();
			for (Ingredient i : ingredients) cells.add(Optional.of(i));
			while (cells.size() < w * h) cells.add(Optional.empty());
			return Optional.of(new Layout(recipe, w, h, cells));
		}
		return Optional.empty();
	}

	/**
	 * Try the recipe once with what is in the inventory. With commit=false this
	 * is a dry run (nothing changes); with commit=true the ingredients are
	 * consumed and the caller receives the output and any remainders to store.
	 */
	public static Result craft(ServerLevel level, CompanionInventory inv, Layout layout, boolean commit) {
		int size = inv.size();
		int[] left = new int[size];
		for (int i = 0; i < size; i++) left[i] = inv.raw().getItem(i).getCount();

		int[] chosen = new int[layout.cells().size()];
		List<ItemStack> grid = new ArrayList<>();
		for (int c = 0; c < layout.cells().size(); c++) {
			chosen[c] = -1;
			Optional<Ingredient> cell = layout.cells().get(c);
			if (cell.isEmpty()) { grid.add(ItemStack.EMPTY); continue; }
			for (int i = 0; i < size; i++) {
				if (left[i] > 0 && cell.get().test(inv.raw().getItem(i))) {
					chosen[c] = i;
					left[i]--;
					break;
				}
			}
			if (chosen[c] < 0) return Result.missing(describe(cell.get()));
			grid.add(inv.raw().getItem(chosen[c]).copyWithCount(1));
		}

		CraftingInput input = CraftingInput.of(layout.width(), layout.height(), grid);
		if (!layout.recipe().matches(input, level)) return Result.missing("the right ingredients");
		ItemStack output = layout.recipe().assemble(input);
		if (output.isEmpty()) return Result.missing("the right ingredients");
		if (!commit) return new Result(output, "", List.of());

		List<ItemStack> remainders = new ArrayList<>();
		for (ItemStack rem : layout.recipe().getRemainingItems(input)) {
			if (!rem.isEmpty()) remainders.add(rem.copy());
		}
		for (int slot : chosen) {
			if (slot >= 0) inv.raw().removeItem(slot, 1);
		}
		return new Result(output, "", remainders);
	}

	private static String describe(Ingredient ingredient) {
		return ingredient.items().findFirst()
			.map(h -> h.unwrapKey().map(k -> k.identifier().getPath().replace('_', ' ')).orElse("an ingredient"))
			.orElse("an ingredient");
	}
}

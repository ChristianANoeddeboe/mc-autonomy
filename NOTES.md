# API notes — Minecraft 26.3

Things that were verified against the 26.3 jar (via `javap` on
`~/.gradle/caches/fabric-loom/26.3/minecraft-merged.jar`) and are easy to get
wrong from memory. 26.x ships unobfuscated with Mojang names, so the build uses
the plain `net.fabricmc.fabric-loom` plugin with no mappings and `implementation`
dependencies.

## Changed since 1.21.11

- **Time of day.** `Level.getDayTime()` is gone; time lives in world clocks.
  Use `Level.getDefaultClockTime()` (or `getOverworldClockTime()`), modulo 24000.
  `Level.isBrightOutside()` / `isDarkOutside()` exist. See `world/WorldTime`.
- **Swing.** `Mob.swing(InteractionHand, SwingAnimation)`; `SwingAnimation.DEFAULT`
  is in `net.minecraft.world.item.component`.
- **Recipes.** `Recipe.assemble(input)` takes only the input. A recipe's result
  is not exposed directly; resolve it from `recipe.display()` →
  `RecipeDisplay.result().resolveForFirstStack(SlotDisplayContext.fromLevel(level))`.
  Ingredients and their grid slots come from `recipe.placementInfo()`.
  `Item.getCraftingRemainder()` returns an `ItemStackTemplate`.
- **Command permissions.** `.requires(Commands.hasPermission(Commands.LEVEL_GAMEMASTERS))`.
- **Identifier argument.** `IdentifierArgument.id()` / `getId(ctx, name)`.
- **Entity type constants** are no longer fields on `EntityType`; in tests use
  `EntityTypeTest.forClass(...)`.
- **Rendering.** The client may run on Vulkan. Renderers are registered with
  Fabric's `EntityRendererRegistry`; `HumanoidMobRenderer` + `HumanoidModel` on
  `ModelLayers.PLAYER` gives a player-shaped mob.

## Unchanged, still worth knowing

- `net.minecraft.resources.Identifier` is the id type; `ResourceKey.identifier()`.
- Entity save data: `addAdditionalSaveData(ValueOutput)` /
  `readAdditionalSaveData(ValueInput)`; `ContainerHelper.saveAllItems/loadAllItems`
  work on a `ValueOutput`/`ValueInput` child.
- Damage hook: `hurtServer(ServerLevel, DamageSource, float)`.
- Melee: `Mob.doHurtTarget(ServerLevel, Entity)`.
- `PathNavigation.moveTo(..., speedModifier)`: the last argument multiplies the
  `MOVEMENT_SPEED` attribute; it is not a speed.
- `LivingEntity.dropEquipment(ServerLevel)` runs on every death;
  `dropCustomDeathLoot` only when the mob-loot gamerule allows.
- A cross-dimension `Entity.teleportTo(ServerLevel, ...)` replaces the entity
  with a new instance that keeps its UUID.

## Fabric client game tests

`fabricApi.configureTests { enableClientGameTests = true }` creates the
`gametest` source set and the `runClientGameTest` task. The harness ticks the
game faster than real time, so anything waiting on a real-time event (an LLM
reply) must wait on wall-clock time, not tick counts.

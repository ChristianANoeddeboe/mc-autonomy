package dev.mcc.test;

import static dev.mcc.test.CompanionClientGameTest.await;
import static dev.mcc.test.CompanionClientGameTest.check;
import static dev.mcc.test.CompanionClientGameTest.companion;
import static dev.mcc.test.CompanionClientGameTest.count;
import static dev.mcc.test.CompanionClientGameTest.gap;
import static dev.mcc.test.CompanionClientGameTest.has;
import static dev.mcc.test.CompanionClientGameTest.player;
import static dev.mcc.test.CompanionClientGameTest.shot;

import dev.mcc.goal.GoalResult;
import dev.mcc.goal.TaskStatus;
import dev.mcc.world.BlockScanner;
import java.util.ArrayList;
import java.util.List;
import net.fabricmc.fabric.api.client.gametest.v1.FabricClientGameTest;
import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.fabricmc.fabric.api.client.gametest.v1.context.TestServerContext;
import net.fabricmc.fabric.api.client.gametest.v1.context.TestSingleplayerContext;
import net.minecraft.core.BlockPos;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.biome.Biomes;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.levelgen.Heightmap;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The companion in a generated survival world (fixed seed, a forest): fell
 * whole trees, follow its owner on foot over uneven ground, dig for stone,
 * respect a built wall, and serve a chat request. Everything is attempted before the verdict, so one run
 * shows every failure.
 */
public class TerrainClientGameTest implements FabricClientGameTest {
	private static final Logger LOG = LoggerFactory.getLogger("MCC-TEST");
	private static final String SEED = "mc-companion";
	private static final int TREES = 4;
	private static final int WALKS = 6;

	/** The base of a trunk and how many logs stand on it. */
	private record Tree(BlockPos base, int height) {}

	private final List<String> failures = new ArrayList<>();

	@Override
	public void runTest(ClientGameTestContext context) {
		try (TestSingleplayerContext sp = context.worldBuilder().setUseConsistentSettings(false)
				.adjustSettings(ui -> ui.setSeed(SEED)).create()) {
			TestServerContext server = sp.getServer();
			server.runCommand("difficulty peaceful");
			server.runCommand("time set day");
			BlockPos forest = server.computeOnServer(s -> surface(s.overworld(), s.overworld()
				.findClosestBiome3d(b -> b.is(Biomes.FOREST), player(s).blockPosition(), 6400, 32, 64).getFirst()));
			tp(server, forest);
			sp.getConnection().waitForChunksRender();
			tp(server, server.computeOnServer(s -> surface(s.overworld(), forest)));
			server.runCommand("execute as @p at @p run mc-companion spawn");
			server.runCommand("execute as @p run mc-companion llm mock");
			context.waitTicks(20);
			shot(context, "terrain-1-forest");

			trees(context, server, forest);
			follow(context, server, forest);
			stone(context, server, forest);
			walledIn(context, server, forest);
			chat(context, server, forest);
			check(failures.isEmpty(), "terrain: " + failures);
		}
	}

	private void trees(ClientGameTestContext context, TestServerContext server, BlockPos around) {
		List<Tree> trees = server.computeOnServer(s -> findTrees(s.overworld(), around));
		LOG.info("[MCC-TEST] {} oak trees around {}: {}", trees.size(), around, trees);
		check(trees.size() >= TREES, "found " + TREES + " oak trees");
		for (Tree near : trees.subList(0, TREES)) {
			BlockPos start = server.computeOnServer(s -> surface(s.overworld(), near.base().offset(2, 0, 1)));
			Tree tree = server.computeOnServer(s -> findTrees(s.overworld(), start).get(0)); // the one it will go for
			place(server, start);
			context.waitTicks(20);
			int before = server.computeOnServer(s -> has(s, Items.OAK_LOG));
			GoalResult r = goal(context, server, "GATHER block=minecraft:oak_log count=" + tree.height(), 1800);
			int got = server.computeOnServer(s -> has(s, Items.OAK_LOG)) - before;
			int left = server.computeOnServer(s -> standing(s.overworld(), tree));
			record(r != null && r.status() == TaskStatus.DONE && got == tree.height() && left == 0,
				"fell " + tree + " leaving " + left + " from " + start.toShortString() + ": got " + got + ", " + r);
		}
		// more than any one tree holds: it has to move through the forest
		place(server, server.computeOnServer(s -> surface(s.overworld(), trees.get(TREES).base().offset(2, 0, 1))));
		int before = server.computeOnServer(s -> has(s, Items.OAK_LOG));
		GoalResult r = goal(context, server, "GATHER block=minecraft:oak_log count=24", 6000);
		int got = server.computeOnServer(s -> has(s, Items.OAK_LOG)) - before;
		record(r != null && r.status() == TaskStatus.DONE && got == 24, "gather 24 logs: got " + got + ", " + r);
		shot(context, "terrain-2-after-felling");
	}

	/** How many logs of this trunk are still there. */
	private static int standing(ServerLevel level, Tree tree) {
		int n = 0;
		for (int i = 0; i < tree.height(); i++) if (level.getBlockState(tree.base().above(i)).is(Blocks.OAK_LOG)) n++;
		return n;
	}

	private void follow(ClientGameTestContext context, TestServerContext server, BlockPos around) {
		place(server, server.computeOnServer(s -> surface(s.overworld(), around)));
		for (int i = 0; i < WALKS; i++) {
			BlockPos to = server.computeOnServer(s -> surface(s.overworld(), companion(s).blockPosition().offset(0, 0, 18)));
			tp(server, to);
			BlockPos[] last = { server.computeOnServer(s -> companion(s).blockPosition()) };
			boolean[] jumped = { false };
			long t0 = System.nanoTime();
			while (server.computeOnServer(s -> gap(s)) > 11 && System.nanoTime() - t0 < 30e9) {
				context.waitTicks(5);
				BlockPos now = server.computeOnServer(s -> companion(s).blockPosition());
				jumped[0] |= now.distSqr(last[0]) > 25; // nobody walks 5 blocks in 5 ticks
				last[0] = now;
			}
			String state = server.computeOnServer(s -> "gap " + (int) gap(s) + ", companion at "
				+ companion(s).blockPosition().toShortString() + ", nav " + companion(s).navigator().status());
			record(!jumped[0] && server.computeOnServer(s -> gap(s)) <= 11,
				"follow to " + to.toShortString() + (jumped[0] ? " (teleported)" : "") + ": " + state);
		}
	}

	private void stone(ClientGameTestContext context, TestServerContext server, BlockPos around) {
		place(server, server.computeOnServer(s -> surface(s.overworld(), around)));
		server.runCommand("execute as @p run mc-companion debug give wooden_pickaxe 1");
		int before = server.computeOnServer(s -> has(s, Items.COBBLESTONE));
		GoalResult r = goal(context, server, "GATHER block=minecraft:stone count=8", 2400);
		int got = server.computeOnServer(s -> has(s, Items.COBBLESTONE)) - before;
		record(r != null && r.status() == TaskStatus.DONE && got == 8, "mine 8 stone: got " + got + ", " + r);
	}

	/** A block behind somebody's planks is out of bounds: it must say so and leave the wall alone. */
	private void walledIn(ClientGameTestContext context, TestServerContext server, BlockPos around) {
		BlockPos at = server.computeOnServer(s -> surface(s.overworld(), around));
		place(server, at);
		BlockPos m = at.offset(3, 0, 0);
		server.runCommand("fill " + (m.getX() - 1) + " " + (m.getY() - 1) + " " + (m.getZ() - 1) + " "
			+ (m.getX() + 1) + " " + (m.getY() + 1) + " " + (m.getZ() + 1) + " minecraft:oak_planks");
		server.runCommand("setblock " + m.getX() + " " + m.getY() + " " + m.getZ() + " minecraft:melon");
		GoalResult r = goal(context, server, "GATHER block=minecraft:melon count=1", 1200);
		int planks = server.computeOnServer(s -> BlockScanner.find(s.overworld(), m, 1, 1, st -> st.is(Blocks.OAK_PLANKS)).size());
		record(r != null && r.status() == TaskStatus.FAILED && planks == 26, "walled-in block: " + planks + "/26 planks left, " + r);
	}

	private void chat(ClientGameTestContext context, TestServerContext server, BlockPos around) {
		List<Tree> left = server.computeOnServer(s -> findTrees(s.overworld(), around));
		place(server, server.computeOnServer(s -> surface(s.overworld(), left.get(0).base().offset(6, 0, 0))));
		context.waitTicks(20);
		int before = server.computeOnServer(s -> count(s, Items.OAK_LOG));
		context.runOnClient(mc -> mc.player.connection.sendChat("companion: give me 3 oak logs"));
		await(context, server, s -> count(s, Items.OAK_LOG) >= before + 3, 90, "chat request for 3 logs in the forest");
		shot(context, "terrain-3-after-chat");
	}

	/**
	 * Run one goal to its end; null if it is still running after `maxTicks` of game time. Game time, because
	 * no model is involved and a machine without a GPU for the game runs far below 20 ticks a second.
	 */
	private static GoalResult goal(ClientGameTestContext context, TestServerContext server, String goal, int maxTicks) {
		GoalResult old = server.computeOnServer(s -> companion(s).executor().lastResult().orElse(null));
		server.runCommand("execute as @p run mc-companion debug goal " + goal);
		int start = server.computeOnServer(s -> companion(s).tickCount);
		while (server.computeOnServer(s -> companion(s).tickCount) - start < maxTicks) {
			context.waitTicks(5);
			GoalResult now = server.computeOnServer(s -> companion(s).executor().lastResult().orElse(null));
			if (now != old) {
				LOG.info("[MCC-TEST] took {} ticks", server.computeOnServer(s -> companion(s).tickCount) - start);
				return now;
			}
		}
		LOG.info("[MCC-TEST] still running: {}", server.<String, RuntimeException>computeOnServer(s ->
			companion(s).executor().current().map(t -> t.progress()).orElse("none") + " at " + companion(s).position()
				+ " nav " + companion(s).navigator().status()));
		server.runOnServer(s -> companion(s).executor().clear());
		return null;
	}

	private void record(boolean ok, String what) {
		LOG.info("[MCC-TEST] {} {}", ok ? "PASS" : "FAIL", what);
		if (!ok) failures.add(what);
	}

	/** Put the owner and the companion at the same spot, with nothing left to do. */
	private static void place(TestServerContext server, BlockPos at) {
		tp(server, at);
		server.runOnServer(s -> {
			companion(s).executor().clear();
			companion(s).navigator().stop();
			companion(s).teleportTo(at.getX() + 0.5, at.getY(), at.getZ() + 0.5);
		});
	}

	private static void tp(TestServerContext server, BlockPos at) {
		server.runCommand("tp @a " + (at.getX() + 0.5) + " " + at.getY() + " " + (at.getZ() + 0.5));
	}

	/** Where someone would stand in this column: on the ground, not on a tree or in water. */
	private static BlockPos surface(ServerLevel level, BlockPos column) {
		for (BlockPos p : BlockPos.spiralAround(column, 16, net.minecraft.core.Direction.EAST, net.minecraft.core.Direction.SOUTH)) {
			level.getChunk(p); // make sure it is generated
			BlockPos top = level.getHeightmapPos(Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, p);
			if (level.getBlockState(top.below()).is(Blocks.GRASS_BLOCK) && level.getBlockState(top.above()).isAir()) return top;
		}
		throw new AssertionError("[MCC-TEST] no open ground near " + column);
	}

	/** Oak trunks standing on soil, nearest first. */
	private static List<Tree> findTrees(ServerLevel level, BlockPos around) {
		List<Tree> out = new ArrayList<>();
		for (BlockPos p : BlockScanner.find(level, around, 48, 24, st -> st.is(Blocks.OAK_LOG), 100000)) {
			if (!level.getBlockState(p.below()).is(BlockTags.DIRT)) continue;
			int h = 1;
			while (level.getBlockState(p.above(h)).is(Blocks.OAK_LOG)) h++;
			if (h >= 4) out.add(new Tree(p, h));
		}
		return out;
	}
}

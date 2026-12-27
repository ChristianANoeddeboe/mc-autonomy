package dev.mcc.test;

import dev.mcc.CompanionManager;
import dev.mcc.CompanionRegistry;
import dev.mcc.config.CompanionConfig;
import dev.mcc.entity.CompanionEntity;
import dev.mcc.llm.ConversationMemory.Line;
import dev.mcc.llm.ConversationMemory.Who;
import java.nio.file.Path;
import java.util.function.Predicate;
import net.fabricmc.fabric.api.client.gametest.v1.FabricClientGameTest;
import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.fabricmc.fabric.api.client.gametest.v1.context.TestServerConnection;
import net.fabricmc.fabric.api.client.gametest.v1.context.TestServerContext;
import net.fabricmc.fabric.api.client.gametest.v1.context.TestSingleplayerContext;
import net.fabricmc.fabric.api.client.gametest.v1.world.TestWorldSave;
import net.minecraft.core.BlockPos;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.monster.zombie.Husk;
import net.minecraft.world.level.entity.EntityTypeTest;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Blocks;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * End-to-end gate in a real client + integrated server:
 *  1. a spawned companion reaches the client and has a renderer (no render crash),
 *  2. chat addressed to it goes chat -> brain -> (mock LLM) -> plan -> gather -> give,
 *     and the logs end up in the player's inventory,
 *  3. (opt-in, -PmccPi=<model> or -PmccHttp=<model>) the same loop with a real model, and a
 *     question it can only answer from the conversation history,
 *  4. it follows its owner on foot and rejoins by teleport when left behind,
 *  5. crafting uses real recipes and consumes ingredients,
 *  6. on guard it fights a hostile,
 *  7. after saving and reopening the world the companion is back with its
 *     inventory and owner, and still serves requests (fallback planner).
 */
public class CompanionClientGameTest implements FabricClientGameTest {
	private static final Logger LOG = LoggerFactory.getLogger("MCC-TEST");

	@Override
	public void runTest(ClientGameTestContext context) {
		TestWorldSave save;
		try (TestSingleplayerContext sp = context.worldBuilder().create()) {
			TestServerContext server = sp.getServer();
			TestServerConnection conn = sp.getConnection();
			conn.waitForChunksRender();

			// Stage: player faces south (+Z), companion 4 blocks ahead, logs beside it.
			BlockPos p = server.computeOnServer(s -> player(s).blockPosition());
			int x = p.getX(), y = p.getY(), z = p.getZ();
			server.runCommand("difficulty peaceful");
			server.runCommand("tp @a " + (x + 0.5) + " " + y + " " + (z + 0.5) + " 0 10");
			server.runCommand("execute as @p run mc-companion spawn " + (x + 0.5) + " " + y + " " + (z + 4.5));
			server.runCommand("execute as @p run mc-companion llm mock");

			// 1) rendered on the client
			check(server.computeOnServer(s -> companion(s) != null), "companion exists on the server");
			context.waitFor(mc -> clientCompanion(mc) != null, 200);
			String renderer = context.computeOnClient(mc ->
				mc.getEntityRenderDispatcher().getRenderer(clientCompanion(mc)).getClass().getSimpleName());
			check(renderer.equals("CompanionRenderer"), "client renderer is CompanionRenderer (was " + renderer + ")");
			context.waitTicks(40); // render frames with the companion in view
			shot(context, "mcc-1-companion-rendered");

			// 2) chat -> mock plan -> gather -> give
			// (the logs are out of arm's reach, so it has to walk there and back)
			for (int i = 0; i < 4; i++) {
				server.runCommand("setblock " + (x + 10) + " " + (y + i) + " " + (z + 4) + " minecraft:oak_log");
			}
			context.runOnClient(mc -> mc.player.connection.sendChat("companion: give me 3 oak logs"));
			await(context, server, s -> logs(s) >= 3, 90, "player received 3 oak logs via chat request");
			check(server.computeOnServer(s -> s.overworld().getBlockState(new BlockPos(x + 10, y + 3, z + 4)).is(Blocks.OAK_LOG)
					&& s.overworld().getBlockState(new BlockPos(x + 10, y, z + 4)).isAir()),
				"it took the three nearest logs and left the fourth");
			shot(context, "mcc-2-after-give");

			// 3) real model through pi (opt-in: metered calls) or a local http endpoint
			String httpModel = System.getProperty("mcc.test.httpModel", "");
			if (Boolean.getBoolean("mcc.test.pi") || !httpModel.isEmpty()) {
				String backend = httpModel.isEmpty() ? "pi" : "http";
				String model = System.getProperty("mcc.test.piModel", "");
				server.runOnServer(s -> {
					CompanionConfig.LlmGroup llm = CompanionConfig.get().llm;
					llm.piModel = model.equals("true") ? "" : model;
					llm.model = httpModel;
					llm.reasoningEffort = "none";
					llm.timeoutMs = 60000; // the first call may have to load the model
				});
				server.runCommand("execute as @p run mc-companion llm " + backend);
				for (int i = 0; i < 4; i++) {
					// beside the first column: gathering scans around wherever the companion currently is
					server.runCommand("setblock " + (x + 10) + " " + (y + i) + " " + (z + 8) + " minecraft:oak_log");
				}
				int before = server.computeOnServer(CompanionClientGameTest::logs);
				context.runOnClient(mc -> mc.player.connection.sendChat(
					"companion: nice work! could you chop two more of those logs and bring them to me?"));
				await(context, server, s -> logs(s) >= before + 2, 120, "player received 2 more oak logs via " + backend);
				shot(context, "mcc-2b-after-llm");

				// conversation memory: the second question can only be answered from the first message
				int said = server.computeOnServer(s -> companion(s).memory().lines().size());
				context.runOnClient(mc -> mc.player.connection.sendChat("companion: remember this word for me: pineapple"));
				await(context, server, s -> lastSaid(s, said) != null, 60, "companion answered the first message");
				int said2 = server.computeOnServer(s -> companion(s).memory().lines().size());
				context.runOnClient(mc -> mc.player.connection.sendChat("companion: what was the word I asked you to remember?"));
				await(context, server, s -> lastSaid(s, said2) != null, 60, "companion answered the second message");
				String recall = server.computeOnServer(s -> lastSaid(s, said2));
				check(recall.toLowerCase().contains("pineapple"), "it recalled the word from the conversation (said: " + recall + ")");
			}
			// 4) follow: keeps up on foot, and rejoins by teleport when left far behind
			server.runCommand("tp @a " + (x + 20.5) + " " + y + " " + (z + 0.5));
			await(context, server, s -> gap(s) <= 6, 30, "companion walked after its owner (20 blocks)");
			server.runCommand("tp @a " + (x + 100.5) + " " + y + " " + (z + 0.5));
			await(context, server, s -> companion(s) != null && gap(s) <= 6, 30, "companion rejoined its owner after being left 80 blocks behind");

			// 5) crafting consumes ingredients; a 3x3 recipe makes it put down its crafting table
			server.runCommand("execute as @p run mc-companion debug give oak_log 3");
			server.runCommand("execute as @p run mc-companion debug goal CRAFT item=minecraft:oak_planks count=12");
			server.runCommand("execute as @p run mc-companion debug goal CRAFT item=minecraft:crafting_table count=1");
			server.runCommand("execute as @p run mc-companion debug goal CRAFT item=minecraft:stick count=4");
			server.runCommand("execute as @p run mc-companion debug goal CRAFT item=minecraft:wooden_pickaxe count=1");
			await(context, server, s -> has(s, Items.WOODEN_PICKAXE) == 1, 60, "companion crafted a wooden pickaxe from 3 logs");
			check(server.computeOnServer(s -> has(s, Items.OAK_LOG) == 0 && has(s, Items.OAK_PLANKS) == 3
					&& has(s, Items.STICK) == 2 && has(s, Items.CRAFTING_TABLE) == 0),
				"ingredients were consumed exactly (3 planks, 2 sticks left; table placed)");

			// 6) guard duty: kills a hostile that comes near
			server.runCommand("execute as @p run mc-companion debug goal GUARD x=0 y=0 z=0");
			context.waitTicks(10);
			server.runCommand("difficulty easy");
			BlockPos cp = server.computeOnServer(s -> companion(s).blockPosition());
			server.runCommand("summon minecraft:husk " + (cp.getX() + 5) + " " + cp.getY() + " " + cp.getZ() + " {NoAI:1b}");
			await(context, server, s -> s.overworld().getEntities(EntityTypeTest.forClass(Husk.class), Entity::isAlive).isEmpty(), 60,
				"guarding companion killed the husk");
			server.runCommand("difficulty peaceful");
			shot(context, "mcc-3-after-combat");

			// leave something in its pockets for the reload check
			server.runCommand("execute as @p run mc-companion debug give bread 5");
			check(server.computeOnServer(s -> companion(s).inventory().count(Items.BREAD)) == 5, "companion holds 5 bread before save");
			save = sp.getWorldSave();
		}

		// 7) save + reopen: the companion comes back with its inventory and its owner
		try (TestSingleplayerContext sp = save.open()) {
			TestServerContext server = sp.getServer();
			sp.getConnection().waitForChunksRender();
			await(context, server, s -> {
				CompanionEntity c = companion(s);
				return c != null && c.inventory().count(Items.BREAD) == 5
					&& c.owner().flatMap(o -> o.player()).isPresent();
			}, 30, "companion restored after reload with inventory and owner");
			check(server.computeOnServer(s -> {
				var lines = companion(s).memory().lines();
				return lines.contains(new Line(Who.OWNER, "give me 3 oak logs")) && lines.contains(new Line(Who.COMPANION, "On it."));
			}), "its conversation memory survived the reload");
			context.waitFor(mc -> clientCompanion(mc) != null, 200);

			// ...and still answers its owner. LLM off -> deterministic fallback planner.
			server.runCommand("execute as @p run mc-companion llm off");
			context.runOnClient(mc -> mc.player.connection.sendChat("companion: give me 2 bread"));
			await(context, server, s -> count(s, Items.BREAD) >= 2, 60, "player received 2 bread from the restored companion");
			shot(context, "mcc-4-after-reload");
			LOG.info("[MCC-TEST] ALL CHECKS PASSED");
		}
	}

	static ServerPlayer player(MinecraftServer s) {
		return s.getPlayerList().getPlayers().get(0);
	}

	static CompanionEntity companion(MinecraftServer s) {
		ServerPlayer pl = player(s);
		return CompanionManager.forOwner(pl.getUUID()).orElse(null);
	}

	private static Entity clientCompanion(net.minecraft.client.Minecraft mc) {
		if (mc.level == null) return null;
		for (Entity e : mc.level.entitiesForRendering()) {
			if (e.getType() == CompanionRegistry.TYPE) return e;
		}
		return null;
	}

	/** Distance between the player and their companion. */
	static double gap(MinecraftServer s) {
		CompanionEntity c = companion(s);
		return c == null || c.level() != player(s).level() ? Double.MAX_VALUE : c.distanceTo(player(s));
	}

	/** How many of an item the companion carries (inventory + main hand). */
	static int has(MinecraftServer s, Item item) {
		CompanionEntity c = companion(s);
		return c.inventory().count(item) + (c.getMainHandItem().is(item) ? c.getMainHandItem().getCount() : 0);
	}

	/** The newest thing the companion said since the memory had `sinceSize` lines, or null if nothing yet. */
	private static String lastSaid(MinecraftServer s, int sinceSize) {
		var lines = companion(s).memory().lines();
		for (int i = lines.size() - 1; i >= Math.min(sinceSize, lines.size()); i--) {
			if (lines.get(i).who() == Who.COMPANION) return lines.get(i).text();
		}
		return null;
	}

	private static int logs(MinecraftServer s) {
		return count(s, Items.OAK_LOG);
	}

	/** How many of an item the player holds. */
	static int count(MinecraftServer s, Item item) {
		var inv = player(s).getInventory();
		int n = 0;
		for (int i = 0; i < inv.getContainerSize(); i++) {
			if (inv.getItem(i).is(item)) n += inv.getItem(i).getCount();
		}
		return n;
	}

	/** Tick the game until the server-side condition holds, bounded by wall-clock time (LLM replies are real-time). */
	static void await(ClientGameTestContext context, TestServerContext server,
			Predicate<MinecraftServer> cond, int wallSeconds, String what) {
		long deadline = System.nanoTime() + wallSeconds * 1_000_000_000L;
		while (System.nanoTime() < deadline) {
			if (server.computeOnServer(cond::test)) {
				LOG.info("[MCC-TEST] PASS {}", what);
				return;
			}
			context.waitTicks(10);
			try { Thread.sleep(50); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
		}
		String state = server.computeOnServer(s -> {
			CompanionEntity c = companion(s);
			return c == null ? "no companion" : "goal=" + c.executor().current().map(t -> t.progress()).orElse("none")
				+ " queue=" + c.executor().queue().size() + " llm=" + c.brain().state()
				+ " inv=" + c.inventory().summary() + " playerLogs=" + logs(s);
		});
		throw new AssertionError("[MCC-TEST] FAIL " + what + " (timed out after " + wallSeconds + "s; " + state + ")");
	}

	static void check(boolean ok, String what) {
		if (!ok) throw new AssertionError("[MCC-TEST] FAIL " + what);
		LOG.info("[MCC-TEST] PASS {}", what);
	}

	static void shot(ClientGameTestContext context, String name) {
		Path path = context.takeScreenshot(name);
		LOG.info("[MCC-TEST] screenshot {}", path.toAbsolutePath());
	}
}

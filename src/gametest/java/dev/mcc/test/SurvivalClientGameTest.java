package dev.mcc.test;

import static dev.mcc.test.CompanionClientGameTest.check;
import static dev.mcc.test.CompanionClientGameTest.companion;
import static dev.mcc.test.CompanionClientGameTest.has;
import static dev.mcc.test.CompanionClientGameTest.player;
import static dev.mcc.test.CompanionClientGameTest.shot;
import static dev.mcc.test.TerrainClientGameTest.goal;

import dev.mcc.entity.BehaviourMode;
import dev.mcc.entity.CompanionEntity;
import dev.mcc.goal.GoalResult;
import dev.mcc.goal.TaskStatus;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.function.Predicate;
import net.fabricmc.fabric.api.client.gametest.v1.FabricClientGameTest;
import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.fabricmc.fabric.api.client.gametest.v1.context.TestServerContext;
import net.fabricmc.fabric.api.client.gametest.v1.context.TestSingleplayerContext;
import net.minecraft.core.BlockPos;
import net.minecraft.server.MinecraftServer;
import net.minecraft.world.Container;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.monster.zombie.Husk;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.entity.EntityTypeTest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Staying alive and looking after items, on a flat world: storing in a chest
 * (single, nearly full, double), hitting back when attacked in the middle of a
 * job, ignoring monsters it cannot see, sleeping through the night, and dropping everything on death. Everything
 * is attempted before the verdict, so one run shows every failure.
 */
public class SurvivalClientGameTest implements FabricClientGameTest {
	private static final Logger LOG = LoggerFactory.getLogger("MCC-TEST");
	private static final String ME = "execute as @p run mc-companion ";
	private static final String COMPANION = "@e[type=mccompanion:companion,limit=1]";

	private final List<String> failures = new ArrayList<>();
	private int x, y, z;

	@Override
	public void runTest(ClientGameTestContext context) {
		try (TestSingleplayerContext sp = context.worldBuilder().create()) {
			TestServerContext server = sp.getServer();
			sp.getConnection().waitForChunksRender();
			BlockPos p = server.computeOnServer(s -> player(s).blockPosition());
			x = p.getX();
			y = p.getY();
			z = p.getZ();
			server.runCommand("difficulty peaceful");
			server.runCommand("time set day");
			server.runCommand("tp @a " + (x + 0.5) + " " + y + " " + (z + 0.5) + " 0 20");
			server.runCommand(ME + "spawn");
			server.runCommand(ME + "llm off");
			context.waitTicks(20);

			chests(context, server);
			hitBack(context, server);
			unseen(context, server);
			sleep(context, server);
			death(context, server);
			check(failures.isEmpty(), "survival: " + failures);
		}
	}

	private void chests(ClientGameTestContext context, TestServerContext server) {
		block(server, 5, 0, 5, "chest");
		server.runCommand(ME + "debug give oak_log 10");
		GoalResult r = goal(context, server, "GIVE item=minecraft:oak_log count=8 target=chest", 600);
		int in = stored(server, 5, 5, Items.OAK_LOG);
		int kept = server.computeOnServer(s -> has(s, Items.OAK_LOG));
		record(done(r) && in == 8 && kept == 2, "8 of 10 logs in the chest: " + in + " stored, " + kept + " kept, " + r);

		// room for only 4 more: store those, keep the rest, and say so
		server.runCommand("item replace block " + at(5, 0, 5) + " container.0 with minecraft:oak_log 60");
		for (int i = 1; i < 27; i++) {
			server.runCommand("item replace block " + at(5, 0, 5) + " container." + i + " with minecraft:stone 64");
		}
		server.runCommand(ME + "debug give oak_log 8");
		r = goal(context, server, "GIVE item=minecraft:oak_log count=10 target=chest", 600);
		in = stored(server, 5, 5, Items.OAK_LOG);
		kept = server.computeOnServer(s -> has(s, Items.OAK_LOG));
		record(r != null && r.status() == TaskStatus.FAILED && in == 64 && kept == 6,
			"nearly full chest: " + in + " stored, " + kept + " kept, " + r);
		block(server, 5, 0, 5, "air");

		// a double chest whose nearer half is full
		block(server, 5, 0, 5, "chest[facing=north,type=left]");
		block(server, 6, 0, 5, "chest[facing=north,type=right]");
		int near = server.computeOnServer(s -> companion(s).getX() < x + 6 ? 5 : 6);
		for (int i = 0; i < 27; i++) {
			server.runCommand("item replace block " + at(near, 0, 5) + " container." + i + " with minecraft:stone 64");
		}
		r = goal(context, server, "GIVE item=minecraft:oak_log count=6 target=chest", 600);
		in = stored(server, 5, 5, Items.OAK_LOG) + stored(server, 6, 5, Items.OAK_LOG);
		record(done(r) && in == 6, "double chest with one half full: " + in + " stored, " + r);
		block(server, 5, 0, 5, "air");
		block(server, 6, 0, 5, "air");
		server.runCommand("kill @e[type=item]");
	}

	/** Hit in the middle of a job: kill the attacker, then finish the job. */
	private void hitBack(ClientGameTestContext context, TestServerContext server) {
		for (int i = 0; i < 4; i++) block(server, 0, i, 8, "oak_log");
		int before = server.computeOnServer(s -> has(s, Items.OAK_LOG));
		server.runCommand("difficulty easy");
		server.runCommand("summon minecraft:husk " + at(5, 0, 4) + " {NoAI:1b}");
		server.runCommand(ME + "debug goal GATHER block=minecraft:oak_log count=4");
		context.waitTicks(20);
		server.runCommand("damage " + COMPANION + " 1 minecraft:fall");
		context.waitTicks(10);
		record(server.computeOnServer(s -> !husks(s).isEmpty() && companion(s).executor().current()
			.filter(t -> t.progress().startsWith("GATHER")).isPresent()),
			"a stumble next to an idle husk does not start a fight: " + state(server));
		server.runCommand("damage " + COMPANION + " 2 minecraft:mob_attack by @e[type=husk,limit=1]");
		record(until(context, server, s -> husks(s).isEmpty(), 1200), "it killed the husk that hit it: " + state(server));
		record(until(context, server, s -> has(s, Items.OAK_LOG) >= before + 4, 1200),
			"it went back to its job afterwards: " + state(server));
		server.runCommand("kill @e[type=husk]");
		server.runCommand("difficulty peaceful");
		until(context, server, s -> !companion(s).executor().busy(), 200);
	}

	/** Monsters behind solid rock (a cave below, say) are no reason to drop everything and run; ones in view are. */
	private void unseen(ClientGameTestContext context, TestServerContext server) {
		server.runCommand("difficulty easy");
		server.runCommand("fill " + at(-10, 0, 3) + " " + at(-6, 4, 7) + " minecraft:stone hollow");
		for (int i = 0; i < 3; i++) server.runCommand("summon minecraft:husk " + at(-8, 1, 4 + i) + " {NoAI:1b}");
		boolean ran = until(context, server, s -> companion(s).executor().current()
			.filter(t -> t.progress().equals("FLEE")).isPresent(), 60);
		record(!ran, "three husks inside solid rock leave it unbothered: " + state(server));
		server.runCommand("fill " + at(-10, 0, 3) + " " + at(-6, 4, 7) + " minecraft:air");
		record(until(context, server, s -> companion(s).executor().current()
			.filter(t -> t.progress().equals("FLEE")).isPresent(), 60), "it runs once it can see all three: " + state(server));
		server.runCommand("kill @e[type=husk]");
		server.runCommand("difficulty peaceful");
		until(context, server, s -> !companion(s).executor().busy(), 200);
	}

	private void sleep(ClientGameTestContext context, TestServerContext server) {
		block(server, 4, 0, 6, "red_bed[facing=south,part=foot]");
		block(server, 4, 0, 7, "red_bed[facing=south,part=head]");
		server.runCommand("time set midnight");
		server.runCommand(ME + "debug goal SHELTER x=0");
		boolean asleep = until(context, server, s -> companion(s).isSleeping(), 600);
		record(asleep && server.computeOnServer(s -> companion(s).getSleepingPos().equals(Optional.of(pos(4, 0, 7)))),
			"asleep with its head on the pillow: " + state(server));
		context.waitTicks(20);
		shot(context, "survival-1-asleep");

		// woken by a knock: back to bed
		server.runCommand("damage " + COMPANION + " 1 minecraft:generic");
		server.runOnServer(s -> companion(s).stopSleeping());
		record(until(context, server, s -> companion(s).isSleeping(), 400), "back to bed after being woken: " + state(server));

		server.runCommand("time set day");
		record(until(context, server, s -> !companion(s).isSleeping() && !companion(s).executor().busy(), 200),
			"up and free again in the morning: " + state(server));

		// somebody is already in the only bed
		block(server, 4, 0, 6, "red_bed[facing=south,part=foot,occupied=true]");
		block(server, 4, 0, 7, "red_bed[facing=south,part=head,occupied=true]");
		server.runCommand("time set midnight");
		server.runCommand(ME + "debug goal SHELTER x=0");
		context.waitTicks(200);
		record(server.computeOnServer(s -> !companion(s).isSleeping() && companion(s).executor().busy()),
			"it leaves an occupied bed alone and waits: " + state(server));
		server.runCommand("time set day");
		until(context, server, s -> !companion(s).executor().busy(), 200);
	}

	/** Everything it carries, in the hand or in its pockets, lies where it died. */
	private void death(ClientGameTestContext context, TestServerContext server) {
		server.runCommand("kill @e[type=item]");
		server.runOnServer(s -> companion(s).inventory().raw().clearContent());
		server.runCommand(ME + "debug give bread 5");
		server.runCommand(ME + "debug give cobblestone 64");
		server.runCommand(ME + "debug give iron_sword 1");
		server.runOnServer(s -> {
			CompanionEntity c = companion(s);
			c.equipWeapon();
			c.setMode(BehaviourMode.STAY); // away from the player, who would pick things up
			c.setAnchor(pos(12, 0, 12));
			c.teleportTo(x + 12.5, y, z + 12.5);
		});
		context.waitTicks(10);
		CompanionEntity old = server.computeOnServer(s -> companion(s));
		server.runCommand("damage " + COMPANION + " 1000 minecraft:generic");
		context.waitTicks(40);
		String dropped = server.computeOnServer(s -> "bread " + lying(s, Items.BREAD) + ", cobblestone "
			+ lying(s, Items.COBBLESTONE) + ", sword " + lying(s, Items.IRON_SWORD));
		record(dropped.equals("bread 5, cobblestone 64, sword 1"), "dropped on death: " + dropped);
		server.runCommand(ME + "spawn");
		context.waitTicks(10);
		record(server.computeOnServer(s -> companion(s) != null && companion(s) != old && companion(s).isAlive()
			&& has(s, Items.BREAD) == 0), "a new companion can be called, with empty pockets");
	}

	// ---- helpers ------------------------------------------------------------

	private static boolean done(GoalResult r) { return r != null && r.status() == TaskStatus.DONE; }

	private BlockPos pos(int dx, int dy, int dz) { return new BlockPos(x + dx, y + dy, z + dz); }

	private String at(int dx, int dy, int dz) { return (x + dx) + " " + (y + dy) + " " + (z + dz); }

	/** `strict`: exactly this state, so the halves of a bed or double chest can be placed one by one. */
	private void block(TestServerContext server, int dx, int dy, int dz, String block) {
		server.runCommand("setblock " + at(dx, dy, dz) + " minecraft:" + block + " strict");
	}

	private int stored(TestServerContext server, int dx, int dz, Item item) {
		return server.computeOnServer(s ->
			s.overworld().getBlockEntity(pos(dx, 0, dz)) instanceof Container c ? c.countItem(item) : -1);
	}

	private static List<? extends Husk> husks(MinecraftServer s) {
		return s.overworld().getEntities(EntityTypeTest.forClass(Husk.class), Entity::isAlive);
	}

	private static int lying(MinecraftServer s, Item item) {
		return s.overworld().getEntities(EntityTypeTest.forClass(ItemEntity.class), i -> i.getItem().is(item))
			.stream().mapToInt(i -> i.getItem().getCount()).sum();
	}

	private static String state(TestServerContext server) {
		return server.computeOnServer(s -> {
			CompanionEntity c = companion(s);
			return c == null ? "no companion" : c.executor().current().map(t -> t.progress()).orElse("idle") + " at "
				+ c.blockPosition().toShortString() + " health " + c.getHealth()
				+ c.getSleepingPos().map(b -> " asleep at " + b.toShortString()).orElse("");
		});
	}

	/** Wait for a condition, for at most `ticks` of game time. */
	private static boolean until(ClientGameTestContext context, TestServerContext server, Predicate<MinecraftServer> cond, int ticks) {
		for (int i = 0; i < ticks; i += 5) {
			if (server.computeOnServer(cond::test)) return true;
			context.waitTicks(5);
		}
		return server.computeOnServer(cond::test);
	}

	private void record(boolean ok, String what) {
		LOG.info("[MCC-TEST] {} {}", ok ? "PASS" : "FAIL", what);
		if (!ok) failures.add(what);
	}
}

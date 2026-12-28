package dev.mcc.llm;

import com.google.gson.JsonObject;
import dev.mcc.MccMod;
import dev.mcc.chat.ChatParser;
import dev.mcc.chat.ChatParser.Intent;
import dev.mcc.config.CompanionConfig;
import dev.mcc.entity.CompanionEntity;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentLinkedQueue;

/**
 * The planner. Holds the LlmClient, builds payloads via WorldStateBuilder,
 * validates replies via DecisionValidator, applies valid plans to the executor.
 *
 * Async: LlmClient futures complete on a worker thread; their outcome is pushed
 * onto a ConcurrentLinkedQueue and only drained inside tick() on the server
 * thread — game objects and brain state are never touched off-thread.
 *
 * Modes: CONNECTED (real backend: http or pi), DEGRADED (failing: fallback is
 * used immediately, the backend is still tried), OFFLINE (probe-only +
 * fallback), MOCK (scripted), OFF (disabled: fallback only).
 *
 * A player message is held as `pending` until it can be sent (one request in
 * flight at a time, rate-limited), so a message is never silently dropped. If
 * the request for a message fails, the deterministic FallbackPlanner answers it.
 */
public final class CompanionBrain {
	public enum LlmState { CONNECTED, DEGRADED, OFFLINE, MOCK, OFF }

	/** What the owner said, plus whether the fallback planner already acted on it. */
	private record Message(String text, Intent intent, boolean fallbackApplied) {}

	private enum Kind { REPLY, FAILURE, PROBE_OK }

	/** Async outcome pushed from a worker thread, drained on the server thread. */
	private record Result(Kind kind, String text, int generation) {}

	private final CompanionEntity entity;
	private final CompanionConfig.LlmGroup cfg;
	private String mode;
	private LlmClient client;
	private LlmState state;
	private final ConcurrentLinkedQueue<Result> results = new ConcurrentLinkedQueue<>();
	private CompletableFuture<String> inFlight;
	private Message inFlightMessage;
	private Message pending;
	/** Bumped on every mode switch so replies from a replaced client are ignored. */
	private int generation;
	private int failures;
	private long nextProbeTick;
	private long lastRequestTick = Long.MIN_VALUE / 2;

	public CompanionBrain(CompanionEntity entity) {
		this.entity = entity;
		this.cfg = CompanionConfig.get().llm;
		// The client-side copy of the entity never plans.
		this.mode = entity.level().isClientSide() ? "off" : cfg.mode;
		this.client = clientFor(mode);
		this.state = stateFor(mode);
	}

	private LlmClient clientFor(String mode) {
		return switch (mode) {
			case "mock" -> mkMock();
			case "http" -> new HttpLlmClient(cfg);
			case "pi" -> new PiCliLlmClient(cfg);
			default -> new OffLlmClient();
		};
	}

	private static LlmState stateFor(String mode) {
		return switch (mode) {
			case "mock" -> LlmState.MOCK;
			case "http", "pi" -> LlmState.CONNECTED;
			default -> LlmState.OFF;
		};
	}

	/** Build a mock client from the configured mockScript file (fallback to inline default). */
	private MockLlmClient mkMock() {
		java.nio.file.Path p = java.nio.file.Path.of("config/mc-companion", cfg.mockScript);
		if (java.nio.file.Files.exists(p)) {
			return new MockLlmClient(cfg);
		}
		return MockLlmClient.of(mockScriptDefault());
	}

	private static String mockScriptDefault() {
		return """
			{"rules":[
			  {"whenIntent":"GIVE_REQUEST","respond":{"say":"On it.","plan":[{"type":"GATHER","params":{"block":"minecraft:oak_log","count":3}},{"type":"GIVE","params":{"item":"minecraft:oak_log","count":3}}]}},
			  {"whenIntent":"GATHER_REQUEST","respond":{"say":"Gathering.","plan":[{"type":"GATHER","params":{"block":"minecraft:oak_log","count":3}},{"type":"GIVE","params":{"item":"minecraft:oak_log","count":3}}]}},
			  {"whenIntent":"CRAFT_REQUEST","respond":{"say":"Making it.","plan":[{"type":"CRAFT","params":{"item":"minecraft:oak_planks","count":4}}]}},
			  {"default":{"say":"Okay.","plan":[{"type":"FOLLOW"}]}}
			]}""";
	}

	public LlmState state() { return state; }
	public String mode() { return mode; }

	/**
	 * Switch the client mode at runtime (llm command): on|http|pi|mock|off.
	 * "on" means the backend configured in config.json (http if that is "off"/"mock").
	 */
	public void setMode(String newMode) {
		if (newMode.equals("on")) {
			newMode = (cfg.mode.equals("http") || cfg.mode.equals("pi")) ? cfg.mode : "http";
		}
		this.client.shutdown();
		this.mode = newMode;
		this.client = clientFor(newMode);
		this.state = stateFor(newMode);
		this.generation++;
		this.inFlight = null;
		this.inFlightMessage = null;
		this.failures = 0;
		MccMod.LOGGER.info("[MCC][llm] mode={} state={}", newMode, this.state);
	}

	/** Entry point for an addressed player/console message. Server thread. */
	public void onPlayerMessage(dev.mcc.owner.Owner from, String text) {
		Intent intent = ChatParser.parse(text);
		MccMod.LOGGER.info("[MCC][brain] onPlayerMessage intent={} state={} tick={}",
			intent.type(), state, entity.tickCount);
		// Without a healthy backend the deterministic fallback acts right away.
		boolean fallbackNow = state == LlmState.OFF || state == LlmState.DEGRADED || state == LlmState.OFFLINE;
		if (fallbackNow) {
			applyFallback(intent);
		}
		if (pending != null) remember(pending); // superseded before it could be sent
		pending = new Message(text, intent, fallbackNow);
		trySend("PLAYER_MESSAGE");
	}

	public void tick(CompanionEntity e) {
		// 1) drain async outcomes (server thread)
		Result r;
		while ((r = results.poll()) != null) {
			if (r.generation() != generation) continue; // from a client we've since replaced
			switch (r.kind()) {
				case PROBE_OK -> {
					if (state == LlmState.OFFLINE) {
						failures = 0;
						state = stateFor(mode);
						MccMod.LOGGER.info("[MCC][llm] {} (probe)", state);
					}
				}
				case FAILURE -> onFailure(takeInFlightMessage());
				case REPLY -> apply(r.text(), takeInFlightMessage());
			}
		}
		// 2) a held player message goes out as soon as the gate allows
		if (pending != null) {
			trySend("PLAYER_MESSAGE");
		} else if (state == LlmState.OFFLINE) {
			probe(); // cheap reachability check, self-limited to once per probeIntervalTicks
		} else if (cfg.periodicEnabled && e.tickCount % cfg.periodicTicks == 0) {
			trySend("PERIODIC");
		}
	}

	private void remember(Message m) {
		entity.memory().add(ConversationMemory.Who.OWNER, m.text());
	}

	private Message takeInFlightMessage() {
		Message m = inFlightMessage;
		inFlightMessage = null;
		return m;
	}

	/** Apply a raw LLM reply: validate, then replace the executor queue and speak. */
	private void apply(String raw, Message answered) {
		DecisionValidator.Validated v = (raw == null || raw.isEmpty()) ? null
			: DecisionValidator.validate(raw, DecisionValidator.Context.of(resolver(), cfg.maxPlanLength)).orElse(null);
		if (v == null) {
			MccMod.LOGGER.info("[MCC][llm] unusable reply: {}", raw == null ? "null" : abbreviate(raw, 200));
			onFailure(answered);
			return;
		}
		failures = 0;
		if (state == LlmState.DEGRADED || state == LlmState.OFFLINE) {
			state = stateFor(mode);
			MccMod.LOGGER.info("[MCC][llm] {}", state);
		}
		applyValidated(v);
	}

	/** Push a validated plan into the executor and speak. */
	void applyValidated(DecisionValidator.Validated v) {
		boolean declineOnly = !v.plan().isEmpty() && v.plan().get(0).type() == dev.mcc.goal.GoalType.DECLINE;
		if (declineOnly) {
			entity.executor().clear();
			entity.executor().push(v.plan().get(0));
			MccMod.LOGGER.info("[MCC][decline] reason={}", v.plan().get(0).strParam("reason", ""));
		} else if (!v.plan().isEmpty()) {
			entity.executor().replaceQueue(v.plan());
			MccMod.LOGGER.info("[MCC][llm] plan={}", v.plan().stream().map(s -> s.type().toString()).toList());
		}
		if (!v.say().isEmpty()) {
			entity.say(v.say());
		}
		List<String> warns = v.warnings();
		if (!warns.isEmpty()) MccMod.LOGGER.info("[MCC][llm] warnings={}", warns);
	}

	/** Deterministic fallback plan (LLM off/degraded/offline, or a failed request). */
	void applyFallback(Intent intent) {
		java.util.Map<String, Integer> haveIds = new java.util.HashMap<>();
		for (var en : entity.inventory().summary().entrySet()) {
			haveIds.put(WorldStateBuilder.itemId(en.getKey()), en.getValue());
		}
		// "Can gather" = the thing asked for is a block; GatherGoal reports honestly if none is near.
		java.util.Map<String, Boolean> canGather = new java.util.HashMap<>();
		if (!intent.itemName().isEmpty()) {
			String id = FallbackPlanner.normalizeId(intent.itemName());
			canGather.put(id, resolver().blockExists(id));
		}
		List<dev.mcc.goal.GoalSpec> plan = new java.util.ArrayList<>(FallbackPlanner.plan(intent, haveIds, canGather,
			dev.mcc.world.WorldTime.isNight(entity.level()), List.of()));
		// "come": the pure planner has no positions, so the destination is filled in here.
		plan.replaceAll(s -> {
			if (s.type() != dev.mcc.goal.GoalType.MOVE_TO || !s.params().isEmpty()) return s;
			var pos = entity.owner().map(dev.mcc.owner.Owner::pos).orElse(entity.position());
			return new dev.mcc.goal.GoalSpec(s.type(), java.util.Map.of(
				"x", (int) Math.floor(pos.x()), "y", (int) Math.floor(pos.y()), "z", (int) Math.floor(pos.z()), "reach", 2.5), s.reason());
		});
		if (!plan.isEmpty()) {
			entity.executor().replaceQueue(plan);
			MccMod.LOGGER.info("[MCC][fallback] plan={}", plan.stream().map(s -> s.type().toString()).toList());
		}
	}

	/**
	 * Send a request if the gate allows: one in flight at a time, at most one per
	 * minIntervalTicks. A pending player message stays pending until it is sent.
	 */
	private void trySend(String trigger) {
		if (state == LlmState.OFF || state == LlmState.OFFLINE) {
			// nothing will be sent; the fallback planner already handled the message
			if (pending != null) remember(pending);
			pending = null;
			if (state == LlmState.OFFLINE) probe();
			return;
		}
		if (inFlight != null && !inFlight.isDone()) return;
		if (inFlightMessage != null) return; // reply queued but not drained yet
		long now = entity.tickCount;
		if (now - lastRequestTick < cfg.minIntervalTicks) return;
		lastRequestTick = now;

		Message msg = pending;
		pending = null;
		inFlightMessage = msg;
		String effectiveTrigger = msg != null ? "PLAYER_MESSAGE" : trigger;
		JsonObject payload = WorldStateBuilder.build(entity, effectiveTrigger,
			msg != null ? msg.text() : null, msg != null ? msg.intent() : null, state.toString());
		if (msg != null) remember(msg); // after building: the payload carries it as lastMessage, not history
		MccMod.LOGGER.info("[MCC][llm] request trigger={} payload={} bytes", effectiveTrigger, payload.toString().length());

		int gen = generation;
		inFlight = client.complete(systemPrompt(), "PAYLOAD " + payload);
		inFlight.whenComplete((raw, err) -> results.add(
			(err == null && raw != null) ? new Result(Kind.REPLY, raw, gen) : new Result(Kind.FAILURE, null, gen)));
	}

	private void probe() {
		if (state != LlmState.OFFLINE) return;
		if (entity.tickCount < nextProbeTick) return;
		nextProbeTick = entity.tickCount + cfg.probeIntervalTicks;
		int gen = generation;
		client.probe().thenAccept(ok -> {
			if (ok != null && ok) results.add(new Result(Kind.PROBE_OK, null, gen));
		});
	}

	/** Count a failed request, step the state down, and let the fallback answer the message. */
	private void onFailure(Message answered) {
		failures++;
		if (state == LlmState.CONNECTED || state == LlmState.MOCK || state == LlmState.DEGRADED) {
			if (state != LlmState.DEGRADED && failures >= cfg.degradedAfterFailures) {
				state = LlmState.DEGRADED;
				MccMod.LOGGER.info("[MCC][llm] DEGRADED ({} failures)", failures);
			}
			if (failures >= cfg.offlineAfterFailures) {
				state = LlmState.OFFLINE;
				MccMod.LOGGER.info("[MCC][llm] OFFLINE");
			}
		}
		if (answered != null && !answered.fallbackApplied()) {
			MccMod.LOGGER.info("[MCC][llm] request failed; falling back for '{}'", abbreviate(answered.text(), 80));
			applyFallback(answered.intent());
		}
	}

	private DecisionValidator.Resolver resolver() {
		return new DecisionValidator.Resolver() {
			@Override public boolean itemExists(String id) {
				return net.minecraft.core.registries.BuiltInRegistries.ITEM.getOptional(net.minecraft.resources.Identifier.tryParse(id)).isPresent();
			}
			@Override public boolean blockExists(String id) {
				return net.minecraft.core.registries.BuiltInRegistries.BLOCK.getOptional(net.minecraft.resources.Identifier.tryParse(id)).isPresent();
			}
			@Override public boolean tagExists(String id) {
				return false; // tags validated live in GatherGoal anyway
			}
		};
	}

	private String systemPrompt() {
		return systemPrompt(CompanionConfig.get().chat.name, cfg.maxPlanLength);
	}

	/** The fixed instruction block. Pure, so tests can pin what the model is told. */
	static String systemPrompt(String name, int maxPlanLength) {
		return "You are " + name + ", a companion character in Minecraft who travels with and helps your owner.\n"
			+ "Each request is `PAYLOAD <json>` describing your situation: pos, health, hunger, timeOfDay, inventory,"
			+ " nearbyBlocks (block id, count, nearest x,y,z), nearbyEntities, owner, currentGoal, queue, lastGoalResult,"
			+ " lastMessage.text - what your owner just said to you (absent on a periodic check-in) -"
			+ " and history, your recent conversation, oldest first (who is \"owner\" or \"you\").\n"
			+ "Reply with ONLY one JSON object, no prose and no code fences:\n"
			+ "{\"say\":\"<short in-character reply, one or two sentences>\",\"plan\":[{\"type\":\"<GOAL>\",\"params\":{...}}]}\n"
			+ "Goals (at most " + maxPlanLength + ", run in order):"
			+ " MOVE_TO{x,y,z}; GATHER{block,count} breaks that many of a block; GIVE{item,count,target} hands items over,"
			+ " target is \"player\" (default) or \"chest\"; CRAFT{item,count}; FOLLOW; STAY; GUARD;"
			+ " SHELTER sleeps in a nearby bed or waits out the night, it finds the bed itself;"
			+ " WAIT{ticks}; DECLINE{reason} refuses and must be the only goal.\n"
			+ "GATHER only puts blocks in your own inventory; GIVE walks to your owner and hands them over.\n"
			+ "Examples (lastMessage.text -> plan):\n"
			+ "\"get me 5 dirt\" or \"dig up 5 dirt and bring it\" -> [{\"type\":\"GATHER\",\"params\":{\"block\":\"minecraft:dirt\",\"count\":5}},{\"type\":\"GIVE\",\"params\":{\"item\":\"minecraft:dirt\",\"count\":5}}]\n"
			+ "\"give me your dirt\" with 5 dirt in inventory -> [{\"type\":\"GIVE\",\"params\":{\"item\":\"minecraft:dirt\",\"count\":5}}]\n"
			+ "\"store your dirt\" with 5 dirt in inventory -> [{\"type\":\"GIVE\",\"params\":{\"item\":\"minecraft:dirt\",\"count\":5,\"target\":\"chest\"}}]\n"
			+ "\"time for bed\" or \"take cover until morning\" -> [{\"type\":\"SHELTER\"}]\n"
			+ "\"mine 5 dirt for yourself\" -> [{\"type\":\"GATHER\",\"params\":{\"block\":\"minecraft:dirt\",\"count\":5}}]\n"
			+ "\"follow me\" or \"over here\" -> [{\"type\":\"FOLLOW\"}]\n"
			+ "\"wait there\" -> [{\"type\":\"STAY\"}]\n"
			+ "\"protect this place\" -> [{\"type\":\"GUARD\"}]\n"
			+ "\"my name is Bo\" or \"what did I say?\" -> []\n"
			+ "\"fetch an emerald\" when none is in nearbyBlocks or inventory -> [{\"type\":\"DECLINE\",\"params\":{\"reason\":\"I see no emeralds here\"}}]\n"
			+ "Rules: act only on lastMessage; history is already dealt with. "
			+ "Use full ids such as minecraft:oak_log."
			+ " If your owner is only chatting or asking a question, answer in \"say\" and return an empty plan -"
			+ " what you are currently doing then continues. A non-empty plan replaces whatever you were doing."
			+ " Only GATHER blocks that appear in nearbyBlocks. If you cannot do what is asked, say so honestly and DECLINE."
			+ " Look after yourself: decline risky errands when badly hurt, or at night with hostiles near.";
	}

	private static String abbreviate(String s, int max) {
		return s.length() <= max ? s : s.substring(0, max) + "…";
	}

	public void shutdown() { client.shutdown(); }
}

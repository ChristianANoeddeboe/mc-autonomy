# MC Companion

A Fabric mod for Minecraft 26.3 that adds an AI companion: a player-shaped mob that
follows you, talks to you in chat, and gathers, crafts, hands over items and fights
on request.

It is built in three layers:

- **Planner (LLM).** When you speak to it, the mod sends a JSON snapshot of the
  companion's situation plus your message to a language model, which answers with
  a line to say and a short plan (`GATHER`, `GIVE`, `CRAFT`, `MOVE_TO`, `FOLLOW`,
  `STAY`, `GUARD`, `SHELTER`, `WAIT`, `DECLINE`).
- **Executor (deterministic).** The plan is validated against a closed schema and
  run by plain Java goal tasks: real pathfinding, vanilla mining times, real
  recipes. If a step fails, the rest of the plan is dropped and the companion
  tells you why.
- **Reflexes.** Fleeing, eating and fighting back run every tick and interrupt the
  plan; the plan resumes afterwards.

If the model is unreachable, a regex intent parser and a fallback planner keep
simple requests ("give me 2 bread", "follow me", "stay") working.

## Requirements

- Java 25
- Minecraft 26.3, Fabric Loader 0.20.1+, Fabric API

## Build and run

```sh
./gradlew build            # compiles and runs the unit tests; jar in build/libs/
./gradlew runClient        # dev client
./gradlew runServer        # dev server (accept the EULA in the run directory first)
```

## Using it in game

```
/mc-companion spawn        spawn your companion (one per player)
/mc-companion status       goal, health, hunger, mode, LLM state
/mc-companion inventory    what it carries
/mc-companion despawn      remove it
```

Talk to it in chat by starting a message with `companion:` (or `comp:`):

```
companion: could you get me four oak logs?
companion: follow me
companion: how are you doing?
```

With nothing to do it follows you, and rejoins you by teleport if it falls more
than 32 blocks behind or you change dimension. Its inventory, hunger, mode,
owner and recent conversation are saved with the world. Everything it carries drops where it dies.

Operator-only commands: `/mc-companion llm <on|http|pi|mock|off>` switches the
model backend at runtime; `/mc-companion debug <give|goto|goal|health>` is for
testing.

## Configuration

`config/mc-companion/config.json` is written with defaults on first start. The
`llm` group selects the model backend:

| `llm.mode` | Backend |
|---|---|
| `http` (default) | Any OpenAI-compatible `/v1/chat/completions` endpoint: `baseUrl`, `model`, `apiKey`. The default points at a local Ollama. For a thinking model set `reasoningEffort` to `none`, or replies can exceed `timeoutMs`. |
| `pi` | Shells out to the `pi` coding-agent CLI in one-shot mode with all tools disabled, using pi's own login. `piModel` picks the model (empty = pi's default), e.g. `anthropic/claude-haiku-5-5`. |
| `mock` | Scripted replies for tests (`mockScript`). |
| `off` | No model; fallback planner only. |

The model is called once per message addressed to the companion. Each request
includes the last `llm.memoryLines` lines of your conversation (default 12,
`0` to disable), which are saved with the companion.
`llm.periodicEnabled` (default `false`) additionally lets it re-plan unprompted
every `periodicTicks`; with a metered backend that is a model call per period
for as long as the server runs.

The other groups (`entity`, `hunger`, `nav`, `mine`, `items`, `combat`, `sleep`,
`chat`) hold gameplay tunables; every value is clamped to a sane range on load.

## Tests

```sh
./gradlew test                 # unit tests for the pure logic
./gradlew runClientGameTest    # end-to-end test in a real client (opens a game window)
```

The client game test (`src/gametest`) creates a world and checks that the
companion renders, answers a chat request by gathering and delivering logs,
follows and rejoins its owner, crafts with real recipes, kills a hostile while
on guard, and survives a save and reload. Add `-PmccPi=<pi model>` to also run
three requests through the real `pi` backend, including one that can only be
answered from the conversation history; `-PmccHttp=<model>` does the same against
a local Ollama. A second test plays in a generated forest: felling whole trees,
following over uneven ground, digging for stone and leaving a built wall alone. A third covers chests, fighting
back, sleeping and dropping items on death.
On a machine without a display, prefix the command with `xvfb-run -a`.

`scripts/smoke.sh` and `scripts/walkthrough.sh` are older headless-server gates.
They delete `run/saves` and expect mock scripts that are not in the repository;
they have not been run against 26.3.

## Layout

```
src/main/java/dev/mcc/
  entity/     the mob, its inventory, hunger and per-tick driver
  goal/       plan executor and the goal tasks
  nav/        navigation state machine
  survival/   reflex decision and its application
  llm/        brain, payload builder, reply validator, backends, fallback planner
  chat/       intent parser
  world/      block scanning, item lookup, crafting, time of day
  command/    /mc-companion
src/client/   renderer
src/gametest/ client game test
src/test/     unit tests
```

## License

CC0-1.0

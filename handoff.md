# Handoff

For an agent picking this project up with no memory of earlier sessions. Read
this, then `README.md` (what the mod is and how to use it) and `NOTES.md`
(Minecraft 26.3 API facts that are easy to get wrong).

## Where things stand

MC Companion is a Fabric mod for Minecraft 26.3: an LLM-planned companion mob
with a deterministic goal executor and survival reflexes. Branch `1.21` holds
everything; the working tree is clean.

It builds and is playable. Verified by tooling, not by a human play session:

- `./gradlew build` — compiles, 78 unit tests pass.
- `./gradlew runClientGameTest` — end-to-end in a real client with an integrated
  server (`src/gametest/java/dev/mcc/test/CompanionClientGameTest.java`): the
  companion renders, a chat request is planned and delivered, it follows and
  leash-teleports, crafts from real recipes, kills a husk on guard, and comes
  back after save/reload with inventory, owner and conversation memory.
- The same command then runs `TerrainClientGameTest` in a generated forest
  (fixed seed): fells whole trunks, gathers 24 logs across several trees,
  follows on foot over uneven ground, digs down to and mines stone, refuses to
  break a planks wall around its target, and serves a chat request.
- `SurvivalClientGameTest` runs in the same command on a flat world: storing in
  a single, nearly full and double chest, hitting back and then resuming the
  job, ignoring monsters it cannot see, sleeping (and going back to bed when
  woken, leaving occupied beds alone), dropping everything on death.
- `-PmccHttp=mc-companion:9b` runs three requests through a local Ollama.
- Adding `-PmccPi=anthropic/claude-haiku-5-5` runs three requests through the
  real `pi` backend. Those are metered model calls on the owner's account.

Not verified at all:

- A dedicated server. `run/headless/eula.txt` is not accepted, so the server
  stops right after mod init. Accepting the EULA is the owner's decision.
- Terrain other than one oak forest: mountains, caves, water crossings, jungle
  or fancy oaks with logs higher than arm's reach (it does not pillar up; those
  logs count as unreachable).
- Cross-dimension leash teleport, `MOVE_TO` from the LLM, combat against several
  moving mobs at once, a night outdoors at normal difficulty.

## Local setup that is not in the repository

`run/` is gitignored. On the owner's machine `run/config/mc-companion/config.json`
sets `llm.mode` to `pi` and `llm.piModel` to `anthropic/claude-haiku-5-5`. On a
fresh checkout the config is generated with the shipped default (`http`, a local
Ollama), so set those two keys again if the `pi` CLI is what is available.
There is no Ollama on the owner's machine. Java 25 is required.

The owner's home server VM is a second checkout (`~/mc-autonomy`). There the
backend is a local Ollama, not `pi`: `llm.mode` `http`, `llm.model`
`mc-companion:9b`, `llm.reasoningEffort` `none` (with thinking on, replies take
30-60 s). That model is `qwen3.5:9b` with `PARAMETER num_ctx 4096`: at the
default 64k context it does not fit next to the other GPU users there, spills
to the CPU and times out. JDK 25 is in `~/.local/jdk-25` (set `JAVA_HOME`); run the game tests
with `xvfb-run -a -s "-screen 0 1280x720x24"`.

`runClientGameTest` opens a game window on the desktop for about a minute.

## Next action

Let the owner play-test it in a normal survival world (every test so far runs
peaceful except for its staged fights) and fix what that turns up. Without a
play-test, the next automated step is a night outdoors at normal difficulty in
the terrain test: does it survive, and does it still get its work done?

## Open threads

Known gaps, none started:

- **Small-model planning.** With `qwen3.5:9b`, "put your logs in the chest" is
  planned as chopping new logs and storing those (0 of 10 used the logs it
  already carried; an extra prompt rule did not help). Fetching, storing fresh
  logs, sleeping, guarding and chat scored 9-10 of 10, "come here" 8.
- **Goal types without an implementation.** `SCOUT`, `EXPLORE`,
  `RETURN_TO_PLAYER`, `USE_ITEM` fall through to `GoalFactory.UnimplementedGoal`
  and `DecisionValidator` drops them from LLM plans. Implement or delete them.
- **Fire.** `SurvivalReflex` can return `EXTINGUISH`, but there is no behaviour
  for it; `SurvivalReflexApplier` deliberately reports `onFire(false)`.
- **Periodic planning** (`llm.periodicEnabled`, off by default) sends an
  unprompted request every `periodicTicks`, and any plan it returns replaces
  the running one. It needs a design (when to ask, what may be interrupted,
  cost) before it is turned on.
- **Fallback planner is mute for conversation.** With the LLM off or
  unreachable, a message that is not a recognised command gets no reply.
- **Payload quality.** `WorldStateBuilder.nearbyBlocks` omits stone, dirt and
  grass entirely, reports the first block found as "nearest", and keeps an
  arbitrary 16 block types.
- **Gathering scans around the companion's current position**, so it drifts
  with each block and can lose sight of blocks near where it started.
- **One companion per owner.** If the owner spawns a new one while the old one
  is in an unloaded chunk, the old one drops its items and is removed when it
  loads (`CompanionManager.onLoad`). A saved owner-to-location registry would
  let `spawn` refuse instead.
- **No armour or shield use**, and most of `CombatGroup` in `CompanionConfig`
  is unused.
- **`scripts/smoke.sh` and `scripts/walkthrough.sh`** predate the 26.3 port,
  expect mock scripts that are not in the repository, and have not been run
  since. Port them to `-PrunDir=run/headless` or delete them.
- **Mock script path.** `CompanionBrain.mkMock` and `MockLlmClient` read
  `config/mc-companion/...` relative to the working directory instead of the
  Fabric config directory.

## Do not

- Do not run `scripts/smoke.sh` or `scripts/walkthrough.sh` as they are: they
  `rm -rf run/saves`, which holds the owner's dev world.
- Do not enable `llm.periodicEnabled` while the backend is `pi`: it is a paid
  model call every period for as long as the server runs.
- Do not write `eula=true` for the owner.
- Do not trust remembered Minecraft APIs. 26.x changed many signatures; check
  with `javap` against `~/.gradle/caches/fabric-loom/26.3/minecraft-merged.jar`
  as described in `NOTES.md`.
- Do not hold a `ServerPlayer` reference across ticks; resolve the owner by
  UUID (`PlayerOwner`). The instance is replaced on respawn.
- Do not drive `PathNavigation` directly from a goal. Use `Navigator`
  (`goTo`/`follow`/`status`); it is ticked once per server tick by
  `CompanionTicker`.
- Do not touch `sidecar/` or `.worktrees/`. Both are gitignored local leftovers
  from the previous architecture; `sidecar/` contains a secrets file.

## Remotes

`origin` is GitHub (`ChristianANoeddeboe/mc-autonomy`) and is where to push.
The owner's Forgejo (`git.noddeboe.dk/angercraft/mc-autonomy`) is a read-only
mirror of it and rejects direct pushes. `upstream` is the Fabric example mod
template and is not a push target.

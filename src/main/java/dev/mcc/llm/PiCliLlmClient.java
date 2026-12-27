package dev.mcc.llm;

import dev.mcc.MccMod;
import dev.mcc.config.CompanionConfig;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/**
 * LLM backend that shells out to the `pi` coding-agent CLI in one-shot print
 * mode, so the companion can use whatever model/credentials pi is already
 * logged in with (no Ollama or API key in the mod config).
 *
 * Each request is one `pi --print` process with tools, sessions, extensions,
 * skills, templates and context files all disabled: pi is used purely as a
 * chat-completion endpoint and cannot touch the filesystem. The prompt is
 * passed as argv (no shell), stdout is the model's final text.
 */
public final class PiCliLlmClient implements LlmClient {
	private final CompanionConfig.LlmGroup cfg;
	private final ExecutorService executor = Executors.newSingleThreadExecutor(r -> {
		Thread t = new Thread(r, "mcc-pi-llm");
		t.setDaemon(true);
		return t;
	});
	private final Set<Process> running = ConcurrentHashMap.newKeySet();

	public PiCliLlmClient(CompanionConfig.LlmGroup cfg) {
		this.cfg = cfg;
	}

	/** argv for one completion. Package-private for tests. */
	static List<String> command(CompanionConfig.LlmGroup cfg, String system, String user) {
		List<String> cmd = new ArrayList<>();
		cmd.add(cfg.piCommand);
		cmd.add("--print");
		cmd.add("--no-tools");
		cmd.add("--no-session");
		cmd.add("--no-extensions");
		cmd.add("--no-skills");
		cmd.add("--no-prompt-templates");
		cmd.add("--no-context-files");
		cmd.add("--no-approve");
		cmd.add("--thinking");
		cmd.add("off");
		if (cfg.piModel != null && !cfg.piModel.isBlank()) {
			cmd.add("--model");
			cmd.add(cfg.piModel.trim());
		}
		cmd.add("--system-prompt");
		cmd.add(system);
		cmd.add("--"); // the prompt may start with '-'
		cmd.add(user);
		return cmd;
	}

	@Override public CompletableFuture<String> complete(String system, String user) {
		return CompletableFuture.supplyAsync(() -> run(command(cfg, system, user), cfg.piTimeoutMs), executor);
	}

	@Override public CompletableFuture<Boolean> probe() {
		return CompletableFuture.supplyAsync(
			() -> run(List.of(cfg.piCommand, "--version"), 10_000) != null, executor);
	}

	@Override public void shutdown() {
		executor.shutdownNow();
		running.forEach(Process::destroyForcibly);
	}

	/** Runs the process; returns trimmed stdout, or null on any failure (logged). */
	private String run(List<String> cmd, long timeoutMs) {
		Process p = null;
		try {
			ProcessBuilder pb = new ProcessBuilder(cmd);
			// Neutral cwd: pi resolves project config relative to the working directory.
			pb.directory(Path.of(System.getProperty("java.io.tmpdir")).toFile());
			p = pb.start();
			running.add(p);
			p.getOutputStream().close(); // no stdin: pi must not wait for piped input

			Process proc = p;
			CompletableFuture<String> out = CompletableFuture.supplyAsync(() -> slurp(proc.getInputStream()));
			CompletableFuture<String> err = CompletableFuture.supplyAsync(() -> slurp(proc.getErrorStream()));

			if (!p.waitFor(timeoutMs, TimeUnit.MILLISECONDS)) {
				p.destroyForcibly();
				MccMod.LOGGER.info("[MCC][llm] pi timed out after {} ms", timeoutMs);
				return null;
			}
			String stdout = out.get(5, TimeUnit.SECONDS).trim();
			if (p.exitValue() != 0) {
				MccMod.LOGGER.info("[MCC][llm] pi exit={} stderr={}", p.exitValue(),
					abbreviate(err.get(5, TimeUnit.SECONDS).trim(), 400));
				return null;
			}
			if (stdout.isEmpty()) {
				MccMod.LOGGER.info("[MCC][llm] pi returned no output");
				return null;
			}
			return stdout;
		} catch (IOException e) {
			MccMod.LOGGER.info("[MCC][llm] could not run '{}': {}", cmd.get(0), e.toString());
			return null;
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			return null;
		} catch (Exception e) {
			MccMod.LOGGER.info("[MCC][llm] pi error: {}", e.toString());
			return null;
		} finally {
			if (p != null) {
				if (p.isAlive()) p.destroyForcibly();
				running.remove(p);
			}
		}
	}

	private static String slurp(java.io.InputStream in) {
		try (in) {
			return new String(in.readAllBytes(), StandardCharsets.UTF_8);
		} catch (IOException e) {
			return "";
		}
	}

	private static String abbreviate(String s, int max) {
		return s.length() <= max ? s : s.substring(0, max) + "…";
	}
}

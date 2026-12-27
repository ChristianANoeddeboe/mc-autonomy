package dev.mcc.llm;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.mcc.config.CompanionConfig;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

/** Drives PiCliLlmClient against a fake `pi` shell script — no real model call. */
@DisabledOnOs(OS.WINDOWS)
class PiCliLlmClientTest {
	@TempDir Path tmp;

	private CompanionConfig.LlmGroup cfg(String script) throws Exception {
		Path fake = tmp.resolve("fake-pi");
		Files.writeString(fake, "#!/bin/sh\n" + script + "\n");
		Files.setPosixFilePermissions(fake, PosixFilePermissions.fromString("rwx------"));
		CompanionConfig.LlmGroup cfg = new CompanionConfig.LlmGroup();
		cfg.mode = "pi";
		cfg.piCommand = fake.toString();
		cfg.piTimeoutMs = 5000;
		return cfg;
	}

	@Test
	void commandDisablesToolsAndPassesPromptsAsArgv() {
		CompanionConfig.LlmGroup cfg = new CompanionConfig.LlmGroup();
		cfg.piModel = "haiku";
		List<String> cmd = PiCliLlmClient.command(cfg, "SYS", "-starts with dash");
		assertEquals("pi", cmd.get(0));
		assertTrue(cmd.containsAll(List.of("--print", "--no-tools", "--no-session", "--no-extensions",
			"--no-skills", "--no-context-files", "--no-approve")));
		assertEquals("haiku", cmd.get(cmd.indexOf("--model") + 1));
		assertEquals("SYS", cmd.get(cmd.indexOf("--system-prompt") + 1));
		assertEquals("--", cmd.get(cmd.size() - 2));
		assertEquals("-starts with dash", cmd.get(cmd.size() - 1));
	}

	@Test
	void omitsModelFlagWhenUnset() {
		assertFalse(PiCliLlmClient.command(new CompanionConfig.LlmGroup(), "s", "u").contains("--model"));
	}

	@Test
	void returnsTrimmedStdoutAndReceivesUserPromptAsLastArg() throws Exception {
		// echo the last argument back inside a JSON envelope
		PiCliLlmClient client = new PiCliLlmClient(cfg(
			"for a in \"$@\"; do last=\"$a\"; done\nprintf '  {\"say\":\"%s\"}\\n\\n' \"$last\""));
		try {
			assertEquals("{\"say\":\"hello there\"}", client.complete("sys", "hello there").get(10, TimeUnit.SECONDS));
		} finally {
			client.shutdown();
		}
	}

	@Test
	void nonZeroExitIsAFailure() throws Exception {
		PiCliLlmClient client = new PiCliLlmClient(cfg("echo 'not logged in' >&2\nexit 3"));
		try {
			assertNull(client.complete("sys", "user").get(10, TimeUnit.SECONDS));
		} finally {
			client.shutdown();
		}
	}

	@Test
	void timeoutKillsTheProcessAndFails() throws Exception {
		CompanionConfig.LlmGroup cfg = cfg("exec sleep 30");
		cfg.piTimeoutMs = 300;
		PiCliLlmClient client = new PiCliLlmClient(cfg);
		try {
			long start = System.nanoTime();
			assertNull(client.complete("sys", "user").get(10, TimeUnit.SECONDS));
			assertTrue(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start) < 5000);
		} finally {
			client.shutdown();
		}
	}

	@Test
	void missingBinaryFailsInsteadOfThrowing() throws Exception {
		CompanionConfig.LlmGroup cfg = new CompanionConfig.LlmGroup();
		cfg.piCommand = tmp.resolve("does-not-exist").toString();
		PiCliLlmClient client = new PiCliLlmClient(cfg);
		try {
			assertNull(client.complete("sys", "user").get(10, TimeUnit.SECONDS));
			assertFalse(client.probe().get(10, TimeUnit.SECONDS));
		} finally {
			client.shutdown();
		}
	}
}

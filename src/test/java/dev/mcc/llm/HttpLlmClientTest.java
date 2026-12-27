package dev.mcc.llm;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

import dev.mcc.config.CompanionConfig;
import org.junit.jupiter.api.Test;

class HttpLlmClientTest {
	@Test
	void reasoningEffortIsSentOnlyWhenConfigured() {
		CompanionConfig.LlmGroup cfg = new CompanionConfig.LlmGroup();
		assertFalse(HttpLlmClient.body(cfg, "s", "u").has("reasoning_effort"));
		cfg.reasoningEffort = "none";
		assertEquals("none", HttpLlmClient.body(cfg, "s", "u").get("reasoning_effort").getAsString());
	}
}

package dev.mcc.llm;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.mcc.llm.ConversationMemory.Line;
import dev.mcc.llm.ConversationMemory.Who;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;

class ConversationMemoryTest {
	@Test
	void keepsOnlyTheNewestLinesOldestFirst() {
		ConversationMemory m = new ConversationMemory(3);
		m.add(Who.OWNER, "one");
		m.add(Who.COMPANION, "two");
		m.add(Who.OWNER, "three");
		m.add(Who.COMPANION, "four");
		assertEquals(List.of(new Line(Who.COMPANION, "two"), new Line(Who.OWNER, "three"), new Line(Who.COMPANION, "four")),
			m.lines());
	}

	@Test
	void normalisesWhitespaceSkipsBlankAndCutsLongLines() {
		ConversationMemory m = new ConversationMemory(5);
		m.add(Who.OWNER, "   ");
		m.add(Who.OWNER, null);
		m.add(Who.OWNER, "  get me\n  some   wood ");
		m.add(Who.COMPANION, "x".repeat(1000));
		assertEquals(2, m.lines().size());
		assertEquals("get me some wood", m.lines().get(0).text());
		assertEquals(ConversationMemory.MAX_LINE_CHARS, m.lines().get(1).text().length());
		assertTrue(m.lines().get(1).text().endsWith("…"));
	}

	@Test
	void zeroLinesDisablesIt() {
		ConversationMemory m = new ConversationMemory(0);
		m.add(Who.OWNER, "hello");
		assertTrue(m.isEmpty());
	}

	@Test
	void saveFormRoundTripsAndIgnoresGarbage() {
		ConversationMemory m = new ConversationMemory(4);
		m.add(Who.OWNER, "remember: pineapple");
		m.add(Who.COMPANION, "Got it: pineapple.");

		ConversationMemory restored = new ConversationMemory(4);
		List<String> saved = new java.util.ArrayList<>(m.encode());
		saved.addAll(Arrays.asList("garbage", "", null, "X:nope"));
		restored.decode(saved);
		assertEquals(m.lines(), restored.lines());
	}

	@Test
	void decodeRespectsTheLineLimit() {
		ConversationMemory restored = new ConversationMemory(2);
		restored.decode(List.of("O:a", "C:b", "O:c"));
		assertEquals(List.of(new Line(Who.COMPANION, "b"), new Line(Who.OWNER, "c")), restored.lines());
	}
}

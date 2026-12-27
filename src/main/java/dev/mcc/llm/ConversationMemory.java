package dev.mcc.llm;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;

/**
 * The last few lines exchanged between the owner and the companion, oldest
 * first. Sent to the model with every request so it can follow a conversation
 * ("two more of those"), and saved with the entity. Pure: no game classes.
 */
public final class ConversationMemory {
	public enum Who { OWNER, COMPANION }

	public record Line(Who who, String text) {}

	/** Longest line kept; anything longer is cut with an ellipsis. */
	public static final int MAX_LINE_CHARS = 240;

	private final int maxLines;
	private final ArrayDeque<Line> lines = new ArrayDeque<>();

	/** @param maxLines how many lines to keep; 0 disables the memory */
	public ConversationMemory(int maxLines) {
		this.maxLines = Math.max(0, maxLines);
	}

	public void add(Who who, String text) {
		if (maxLines == 0 || text == null) return;
		String t = text.strip().replaceAll("\\s+", " ");
		if (t.isEmpty()) return;
		if (t.length() > MAX_LINE_CHARS) t = t.substring(0, MAX_LINE_CHARS - 1) + "…";
		lines.addLast(new Line(who, t));
		while (lines.size() > maxLines) lines.removeFirst();
	}

	/** Oldest first. */
	public List<Line> lines() { return List.copyOf(lines); }

	public boolean isEmpty() { return lines.isEmpty(); }

	/** Save form: one string per line, prefixed "O:" (owner) or "C:" (companion). */
	public List<String> encode() {
		List<String> out = new ArrayList<>(lines.size());
		for (Line l : lines) out.add((l.who() == Who.OWNER ? "O:" : "C:") + l.text());
		return out;
	}

	/** Replace the contents from the save form; malformed entries are skipped. */
	public void decode(Iterable<String> saved) {
		lines.clear();
		for (String s : saved) {
			if (s == null || s.length() < 3) continue;
			if (s.startsWith("O:")) add(Who.OWNER, s.substring(2));
			else if (s.startsWith("C:")) add(Who.COMPANION, s.substring(2));
		}
	}
}

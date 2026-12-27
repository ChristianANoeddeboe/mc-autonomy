package dev.mcc.goal;

import dev.mcc.MccMod;
import dev.mcc.entity.CompanionEntity;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.function.Consumer;

/**
 * Deterministic goal queue. Pure Java + the GoalTask interface, so the logic
 * is unit-testable with fake tasks.
 *
 * A plan is an ordered queue: goals run one at a time, and if one FAILS the
 * rest of the plan is dropped (a GIVE after a failed GATHER makes no sense).
 * A survival reflex may preempt the running goal with an urgent task; when the
 * urgent task ends, the interrupted goal resumes before anything still queued.
 */
public class GoalExecutor {
	private final CompanionEntity entity;
	private final List<GoalSpec> queue = new ArrayList<>();
	private GoalTask current;
	private boolean currentIsUrgent;
	private GoalTask interrupted;
	private GoalResult lastResult;
	private Consumer<GoalResult> listener;

	public GoalExecutor(CompanionEntity entity) {
		this.entity = entity;
	}

	public void push(GoalSpec spec) {
		queue.add(spec);
	}

	/** Replace everything (running goal, interrupted goal, queue) with a new plan. */
	public void replaceQueue(List<GoalSpec> plan) {
		clear();
		queue.addAll(plan);
	}

	public void clear() {
		if (current != null) current.stop(entity);
		current = null;
		currentIsUrgent = false;
		interrupted = null;
		queue.clear();
	}

	public Optional<GoalTask> current() { return Optional.ofNullable(current); }
	public List<GoalSpec> queue() { return List.copyOf(queue); }
	public Optional<GoalResult> lastResult() { return Optional.ofNullable(lastResult); }

	/** True while there is anything to do: a running, interrupted or queued goal. */
	public boolean busy() { return current != null || interrupted != null || !queue.isEmpty(); }

	public void setListener(Consumer<GoalResult> listener) {
		this.listener = listener;
	}

	/**
	 * SurvivalReflex entry: stop the current task and run the urgent one; the
	 * interrupted plan goal resumes afterwards. An urgent task that preempts
	 * another urgent task simply replaces it.
	 */
	public void preempt(GoalTask urgent) {
		if (current != null) {
			current.stop(entity);
			if (!currentIsUrgent) interrupted = current;
		}
		current = urgent;
		currentIsUrgent = true;
		current.start(entity);
	}

	public void tick() {
		if (current == null) {
			if (interrupted != null) {
				current = interrupted;
				interrupted = null;
			} else if (!queue.isEmpty()) {
				current = createGoal(queue.remove(0));
			} else {
				return;
			}
			currentIsUrgent = false;
			current.start(entity);
		}

		TaskStatus status = current.tick(entity);
		if (status == TaskStatus.RUNNING) {
			return;
		}
		String reason = (status == TaskStatus.DONE) ? "done" : current.failure();
		current.stop(entity);
		boolean wasUrgent = currentIsUrgent;
		lastResult = new GoalResult(current.spec(), status, reason);
		MccMod.LOGGER.info("[MCC][goal] {} {} reason={}", current.spec().type(), status, reason);
		current = null;
		currentIsUrgent = false;
		if (status == TaskStatus.FAILED && !wasUrgent && !queue.isEmpty()) {
			MccMod.LOGGER.info("[MCC][goal] plan aborted, dropping {} queued goal(s)", queue.size());
			queue.clear();
		}
		if (listener != null) {
			listener.accept(lastResult);
		}
	}

	/** Instantiate a task for a spec; overridable for tests. */
	protected GoalTask createGoal(GoalSpec spec) {
		return GoalFactory.create(spec, entity);
	}
}

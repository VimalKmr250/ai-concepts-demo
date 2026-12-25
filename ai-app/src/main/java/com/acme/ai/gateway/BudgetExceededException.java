package com.acme.ai.gateway;

import java.time.Instant;

import com.acme.ai.observability.ExpectedOutcome;

/**
 * A team has spent its daily token budget. Returned as HTTP 429 with a {@code Retry-After}.
 */
public class BudgetExceededException extends RuntimeException implements ExpectedOutcome {

	private final String team;

	private final long budget;

	private final long used;

	private final Instant resetsAt;

	public BudgetExceededException(String team, long budget, long used, long needed, Instant resetsAt) {
		super("Team '%s' has used %,d of its %,d daily tokens; this request needs about %,d more."
			.formatted(team, used, budget, needed));
		this.team = team;
		this.budget = budget;
		this.used = used;
		this.resetsAt = resetsAt;
	}

	@Override
	public String outcome() {
		return "over_budget";
	}

	public String getTeam() {
		return this.team;
	}

	public long getBudget() {
		return this.budget;
	}

	public long getUsed() {
		return this.used;
	}

	public Instant getResetsAt() {
		return this.resetsAt;
	}

}

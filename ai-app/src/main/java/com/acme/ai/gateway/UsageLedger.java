package com.acme.ai.gateway;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.List;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/**
 * Token and cost accounting per team ({@code ai_usage}). Budgets are daily and reset at
 * midnight UTC.
 */
@Repository
public class UsageLedger {

	private final JdbcClient jdbc;

	public UsageLedger(JdbcClient jdbc) {
		this.jdbc = jdbc;
	}

	public void record(String team, ModelTier tier, String model, int inputTokens, int outputTokens, BigDecimal costUsd,
			long latencyMs) {
		this.jdbc.sql("""
				INSERT INTO ai_usage (team, tier, model, input_tokens, output_tokens, cost_usd, latency_ms)
				VALUES (?, ?, ?, ?, ?, ?, ?)""")
			.params(team, tier.name(), model, inputTokens, outputTokens, costUsd, latencyMs)
			.update();
	}

	/** Input plus output tokens the team used today (UTC). */
	public long usedToday(String team) {
		return this.jdbc.sql("SELECT coalesce(sum(input_tokens + output_tokens), 0) FROM ai_usage WHERE team = ? AND created_at >= ?")
			.params(team, startOfToday())
			.query(Long.class)
			.single();
	}

	public List<TeamUsage> today() {
		return this.jdbc.sql("""
				SELECT team, count(*) AS requests, sum(input_tokens + output_tokens) AS tokens,
				       sum(CASE WHEN tier = 'FAST' THEN 1 ELSE 0 END) AS fast_requests, sum(cost_usd) AS cost_usd
				FROM ai_usage WHERE created_at >= ? GROUP BY team ORDER BY team""")
			.param(startOfToday())
			.query(TeamUsage.class)
			.list();
	}

	public List<UsageRow> recent(int limit) {
		return this.jdbc.sql("""
				SELECT team, tier, model, input_tokens, output_tokens, cost_usd, latency_ms, created_at
				FROM ai_usage ORDER BY id DESC LIMIT ?""")
			.param(limit)
			.query(UsageRow.class)
			.list();
	}

	public int reset() {
		return this.jdbc.sql("DELETE FROM ai_usage").update();
	}

	/** When today's budgets reset. */
	public static Instant nextReset() {
		return LocalDate.now(ZoneOffset.UTC).plusDays(1).atStartOfDay(ZoneOffset.UTC).toInstant();
	}

	private static java.sql.Timestamp startOfToday() {
		return java.sql.Timestamp.from(LocalDate.now(ZoneOffset.UTC).atStartOfDay(ZoneOffset.UTC).toInstant());
	}

	public record TeamUsage(String team, long requests, long tokens, long fastRequests, BigDecimal costUsd) {
	}

	public record UsageRow(String team, String tier, String model, int inputTokens, int outputTokens,
			BigDecimal costUsd, long latencyMs, java.time.OffsetDateTime createdAt) {
	}

}

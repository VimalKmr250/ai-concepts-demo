package com.acme.ai.config;

import java.util.List;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * Demo tuning knobs from the {@code acme.*} section of application.yml.
 */
@ConfigurationProperties("acme")
public record AcmeProperties(@DefaultValue Llm llm, @DefaultValue Rag rag, @DefaultValue Guardrails guardrails,
		@DefaultValue Extraction extraction, @DefaultValue Agents agents, @DefaultValue Evaluation evaluation,
		@DefaultValue Sql sql, @DefaultValue Cache cache, @DefaultValue A2a a2a, @DefaultValue Gateway gateway,
		@DefaultValue Memory memory) {

	/**
	 * Long-term memory for the support assistant (demo 14).
	 * @param recallTopK how many stored memories are recalled per message
	 * @param recallThreshold minimum similarity for a memory to be recalled
	 * @param updateThreshold a new fact this close to a stored one is a rewording and replaces it
	 */
	public record Memory(@DefaultValue("5") int recallTopK, @DefaultValue("0.5") double recallThreshold,
			@DefaultValue("0.9") double updateThreshold, @DefaultValue("50") int maxPerCustomer) {
	}

	/**
	 * Model gateway (demo 13): model tiers, routing, fallback and token budgets.
	 * @param router {@code rules} (heuristics, no extra call) or {@code llm} (the fast tier classifies)
	 * @param circuitOpenFor how long a tier is skipped after it failed
	 * @param budgets daily token budget per team; teams not listed get {@code defaultDailyTokens}
	 */
	public record Gateway(@DefaultValue("rules") String router, @DefaultValue Tier fast, @DefaultValue Tier strong,
			@DefaultValue("30s") java.time.Duration circuitOpenFor, @DefaultValue("20000") long defaultDailyTokens,
			@DefaultValue java.util.Map<String, Long> budgets) {

		/**
		 * @param model model id at the provider; empty means the app's default chat model
		 * @param maxOutputTokens hard cap on the answer length
		 * @param inputPricePerMillion USD per million input tokens, for cost reporting
		 */
		public record Tier(@DefaultValue("") String model, @DefaultValue("1024") int maxOutputTokens,
				@DefaultValue("0") double inputPricePerMillion, @DefaultValue("0") double outputPricePerMillion) {
		}

		public long budgetFor(String team) {
			return this.budgets.getOrDefault(team, this.defaultDailyTokens);
		}

	}

	/**
	 * Remote agents reached over the A2A protocol (demo 12).
	 */
	public record A2a(@DefaultValue("http://localhost:8082") String procurementUrl) {
	}

	/**
	 * Semantic cache for the RAG demo (demo 11).
	 */
	public record Cache(@DefaultValue("true") boolean enabled, @DefaultValue("0.95") double similarityThreshold,
			@DefaultValue("24h") java.time.Duration ttl) {
	}

	/**
	 * Text-to-SQL limits (demo 10).
	 */
	public record Sql(@DefaultValue({ "employee", "asset", "ticket" }) List<String> allowedTables,
			@DefaultValue("200") int maxRows, @DefaultValue("3") int timeoutSeconds) {
	}

	public record Evaluation(@DefaultValue("0.8") double minPassRate) {
	}

	/**
	 * Model-specific prompt tweaks, applied by {@link ModelQuirksAdvisor}.
	 */
	public record Llm(@DefaultValue("") String systemPromptSuffix, @DefaultValue("false") boolean stripThinking,
			@DefaultValue("") String visionModel) {
	}

	/**
	 * @param retrieval {@code HYBRID} (keyword + vector, fused) or {@code VECTOR} (vector only)
	 * @param candidates how many chunks each retriever returns before fusion and reranking
	 * @param keywordMinCoverage share of the question's terms a chunk must contain to count as a keyword hit
	 * @param rrfK the k constant of reciprocal rank fusion (60 is the value from the original paper)
	 */
	public record Rag(@DefaultValue("4") int topK, @DefaultValue("0.55") double similarityThreshold,
			@DefaultValue("false") boolean rewriteQuery, @DefaultValue("true") boolean ingestOnStartup,
			@DefaultValue("HYBRID") com.acme.ai.rag.Retrieval retrieval, @DefaultValue("12") int candidates,
			@DefaultValue("0.3") double keywordMinCoverage, @DefaultValue("60") int rrfK,
			@DefaultValue Rerank rerank) {
	}

	/**
	 * Second-stage reranking of retrieved chunks (demo 3).
	 * @param enabled rerank by default (the UI and API can switch it per request)
	 * @param type {@code llm} (the chat model scores each chunk) or {@code api} (a Cohere-compatible
	 * {@code /rerank} endpoint serving a cross-encoder)
	 * @param minScore chunks the LLM scores below this (0-10) are dropped
	 */
	public record Rerank(@DefaultValue("false") boolean enabled, @DefaultValue("llm") String type,
			@DefaultValue("3") int minScore, @DefaultValue("") String apiUrl, @DefaultValue("") String apiModel,
			@DefaultValue("") String apiKey) {
	}

	public record Guardrails(@DefaultValue("false") boolean llmInjectionClassifier,
			@DefaultValue List<String> allowedTopics, @DefaultValue List<String> denylist) {
	}

	public record Extraction(@DefaultValue("2") int maxRetries) {
	}

	public record Agents(@DefaultValue("3") int evaluatorMaxRounds) {
	}

}

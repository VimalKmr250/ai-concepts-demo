package com.acme.ai.gateway;

import java.math.BigDecimal;
import java.math.RoundingMode;

import org.springframework.ai.chat.client.ChatClientRequest;
import org.springframework.ai.chat.client.ChatClientResponse;
import org.springframework.ai.chat.client.advisor.api.CallAdvisor;
import org.springframework.ai.chat.client.advisor.api.CallAdvisorChain;
import org.springframework.ai.chat.metadata.Usage;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.prompt.ChatOptions;

import com.acme.ai.config.AcmeProperties;

/**
 * Enforces a daily token budget per team and books every call to the {@link UsageLedger}.
 * <ul>
 * <li><b>Before</b> the call: estimate the prompt's tokens; if the team cannot afford the prompt
 * plus a minimal answer, fail fast with {@link BudgetExceededException} (HTTP 429) instead of
 * spending money. Otherwise cap {@code maxTokens} at what the team can still afford, so one
 * runaway answer cannot overshoot the budget.</li>
 * <li><b>After</b> the call: record the provider-reported token usage (or an estimate when the
 * server reports none) and its cost at the tier's prices.</li>
 * </ul>
 * Requests without a {@link #TEAM} parameter pass through untouched, so the advisor can sit on
 * any ChatClient.
 */
public class TokenBudgetAdvisor implements CallAdvisor {

	public static final String TEAM = "acme.gateway.team";

	public static final String TIER = "acme.gateway.tier";

	/** Response context key holding a {@link Booking}. */
	public static final String CTX_BOOKING = "acme.gateway.booking";

	/** Smallest answer worth starting a call for. */
	static final int MIN_ANSWER_TOKENS = 32;

	private final UsageLedger ledger;

	private final AcmeProperties.Gateway config;

	public TokenBudgetAdvisor(UsageLedger ledger, AcmeProperties.Gateway config) {
		this.ledger = ledger;
		this.config = config;
	}

	@Override
	public ChatClientResponse adviseCall(ChatClientRequest request, CallAdvisorChain chain) {
		if (!(request.context().get(TEAM) instanceof String team)) {
			return chain.nextCall(request);
		}
		ModelTier tier = (ModelTier) request.context().getOrDefault(TIER, ModelTier.FAST);
		AcmeProperties.Gateway.Tier prices = tier == ModelTier.FAST ? this.config.fast() : this.config.strong();

		long budget = this.config.budgetFor(team);
		long used = this.ledger.usedToday(team);
		int estimatedInput = estimateTokens(request.prompt().getContents());
		long remaining = budget - used;
		if (remaining < estimatedInput + MIN_ANSWER_TOKENS) {
			throw new BudgetExceededException(team, budget, used, estimatedInput + MIN_ANSWER_TOKENS,
					UsageLedger.nextReset());
		}
		int maxTokens = (int) Math.min(prices.maxOutputTokens(), remaining - estimatedInput);
		ChatOptions options = request.prompt().getOptions();
		ChatOptions capped = (options != null ? options.mutate() : ChatOptions.builder()).maxTokens(maxTokens).build();
		ChatClientRequest cappedRequest = request.mutate()
			.prompt(request.prompt().mutate().chatOptions(capped).build())
			.build();

		long start = System.nanoTime();
		ChatClientResponse response = chain.nextCall(cappedRequest);
		long latencyMs = (System.nanoTime() - start) / 1_000_000;

		ChatResponse chat = response.chatResponse();
		Usage usage = chat != null ? chat.getMetadata().getUsage() : null;
		String answer = chat != null && chat.getResult() != null ? chat.getResult().getOutput().getText() : "";
		boolean reported = usage != null && usage.getPromptTokens() != null && usage.getPromptTokens() > 0;
		int input = reported ? usage.getPromptTokens() : estimatedInput;
		int output = reported && usage.getCompletionTokens() != null ? usage.getCompletionTokens() : estimateTokens(answer);
		String model = chat != null && chat.getMetadata().getModel() != null && !chat.getMetadata().getModel().isBlank()
				? chat.getMetadata().getModel() : String.valueOf(capped.getModel());
		BigDecimal cost = BigDecimal.valueOf(input * prices.inputPricePerMillion() + output * prices.outputPricePerMillion())
			.divide(BigDecimal.valueOf(1_000_000), 6, RoundingMode.HALF_UP);

		this.ledger.record(team, tier, model, input, output, cost, latencyMs);
		return response.mutate()
			.context(CTX_BOOKING, new Booking(team, budget, used, input, output, reported, maxTokens, cost, model))
			.build();
	}

	/**
	 * Rough token count (about 4 characters per token for English). Only used where the provider
	 * reports no usage and for the up-front budget check; a tokenizer library such as JTokkit
	 * gives exact counts for a known model.
	 */
	static int estimateTokens(String text) {
		return text == null ? 0 : (int) Math.ceil(text.length() / 4.0);
	}

	@Override
	public String getName() {
		return "TokenBudgetAdvisor";
	}

	@Override
	public int getOrder() {
		return 0;
	}

	/**
	 * What one call cost the team.
	 * @param usedBefore tokens the team had used today before this call
	 * @param reported true when the provider reported usage, false when estimated
	 * @param maxTokens the answer-length cap applied to this call
	 */
	public record Booking(String team, long budget, long usedBefore, int inputTokens, int outputTokens,
			boolean reported, int maxTokens, BigDecimal costUsd, String model) {

		public long usedAfter() {
			return this.usedBefore + this.inputTokens + this.outputTokens;
		}

	}

}

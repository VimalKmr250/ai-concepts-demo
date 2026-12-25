package com.acme.ai.gateway;

import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import io.micrometer.core.instrument.MeterRegistry;

import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.client.ChatClientResponse;
import org.springframework.ai.chat.prompt.ChatOptions;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import com.acme.ai.config.AcmeProperties;
import com.acme.ai.config.AiClients;
import com.acme.ai.gateway.TierRouter.Route;
import com.acme.ai.gateway.TokenBudgetAdvisor.Booking;
import com.acme.ai.observability.ExpectedOutcome;

/**
 * Demo 13 - a model gateway in front of several models: the one place that decides which model
 * answers, what happens when it fails, and who pays.
 * <ol>
 * <li><b>Routing</b>: {@link TierRouter} picks the fast or the strong tier per request.</li>
 * <li><b>Fallback</b>: if the chosen tier fails (timeout, 5xx, model not loaded), the request
 * is retried on the other tier. A failed tier is skipped for {@code circuit-open-for} (a simple
 * circuit breaker), so later requests don't each wait for the same timeout.</li>
 * <li><b>Budgets</b>: {@link TokenBudgetAdvisor} rejects requests of teams over their daily
 * budget and books tokens and cost per team. A budget rejection is never retried on another
 * tier: it is a policy decision, not a fault.</li>
 * </ol>
 * Features depend on the gateway, not on a model, so tiers and prices are configuration.
 */
@Service
public class ModelGateway {

	private final ChatClient chatClient;

	private final TierRouter router;

	private final AcmeProperties.Gateway config;

	private final String defaultModel;

	private final MeterRegistry meterRegistry;

	private final Clock clock;

	private final Map<ModelTier, Instant> circuitOpenUntil = new ConcurrentHashMap<>();

	private final Set<ModelTier> simulatedOutage = ConcurrentHashMap.newKeySet();

	@Autowired
	public ModelGateway(AiClients aiClients, UsageLedger ledger, AcmeProperties properties,
			@Value("${spring.ai.openai.chat.model:}") String defaultModel, MeterRegistry meterRegistry) {
		this(aiClients, ledger, properties, defaultModel, meterRegistry, Clock.systemUTC());
	}

	ModelGateway(AiClients aiClients, UsageLedger ledger, AcmeProperties properties, String defaultModel,
			MeterRegistry meterRegistry, Clock clock) {
		this.config = properties.gateway();
		this.defaultModel = defaultModel;
		this.meterRegistry = meterRegistry;
		this.clock = clock;
		this.chatClient = aiClients.forFeature("gateway")
			.defaultAdvisors(new TokenBudgetAdvisor(ledger, this.config))
			.build();
		ChatClient routerClient = aiClients.forFeature("gateway-router")
			.defaultOptions(ChatOptions.builder().model(modelFor(ModelTier.FAST)))
			.build();
		this.router = new TierRouter(this.config.router(), routerClient);
	}

	public Result ask(String team, String prompt, ModelTier requestedTier) {
		Route route = requestedTier != null ? new Route(requestedTier, "chosen by the caller", "caller")
				: this.router.route(prompt);
		List<Attempt> attempts = new ArrayList<>();
		for (ModelTier tier : List.of(route.tier(), route.tier().other())) {
			String model = modelFor(tier);
			Instant now = this.clock.instant();
			Instant openUntil = this.circuitOpenUntil.get(tier);
			if (openUntil != null && openUntil.isAfter(now)) {
				attempts.add(new Attempt(tier, model, "skipped", "circuit open until " + openUntil, 0));
				count(tier, "skipped");
				continue;
			}
			long start = System.nanoTime();
			try {
				if (this.simulatedOutage.contains(tier)) {
					throw new IllegalStateException("simulated outage: the " + tier + " tier is not responding");
				}
				ChatClientResponse response = this.chatClient.prompt()
					.user(prompt)
					.options(ChatOptions.builder().model(model))
					.advisors(a -> a.param(TokenBudgetAdvisor.TEAM, team).param(TokenBudgetAdvisor.TIER, tier))
					.call()
					.chatClientResponse();
				long millis = (System.nanoTime() - start) / 1_000_000;
				attempts.add(new Attempt(tier, model, "answered", null, millis));
				this.circuitOpenUntil.remove(tier);
				count(tier, "answered");
				if (tier != route.tier()) {
					this.meterRegistry.counter("acme.gateway.fallbacks", "from", route.tier().name(), "to", tier.name())
						.increment();
				}
				String answer = response.chatResponse() != null && response.chatResponse().getResult() != null
						? response.chatResponse().getResult().getOutput().getText() : "";
				return new Result(answer, route, tier, model, tier != route.tier(), attempts,
						(Booking) response.context().get(TokenBudgetAdvisor.CTX_BOOKING));
			}
			catch (RuntimeException ex) {
				// over budget is a policy decision, not a fault: never retried on another tier
				BudgetExceededException overBudget = findCause(ex, BudgetExceededException.class);
				if (overBudget != null) {
					this.meterRegistry.counter("acme.gateway.rejected", "reason", "over_budget").increment();
					throw overBudget;
				}
				long millis = (System.nanoTime() - start) / 1_000_000;
				attempts.add(new Attempt(tier, model, "failed", rootMessage(ex), millis));
				this.circuitOpenUntil.put(tier, now.plus(this.config.circuitOpenFor()));
				count(tier, "failed");
			}
		}
		throw new AllTiersFailedException(attempts);
	}

	public Route route(String prompt) {
		return this.router.route(prompt);
	}

	/** Chaos switch for the demo: make a tier fail as if its model server were down. */
	public void simulateOutage(ModelTier tier, boolean down) {
		if (down) {
			this.simulatedOutage.add(tier);
		}
		else {
			this.simulatedOutage.remove(tier);
			this.circuitOpenUntil.remove(tier);
		}
	}

	public List<TierStatus> tiers() {
		Map<ModelTier, TierStatus> result = new EnumMap<>(ModelTier.class);
		for (ModelTier tier : ModelTier.values()) {
			AcmeProperties.Gateway.Tier t = tierConfig(tier);
			Instant open = this.circuitOpenUntil.get(tier);
			result.put(tier, new TierStatus(tier, modelFor(tier), t.maxOutputTokens(), t.inputPricePerMillion(),
					t.outputPricePerMillion(), this.simulatedOutage.contains(tier),
					open != null && open.isAfter(this.clock.instant()) ? open : null));
		}
		return List.copyOf(result.values());
	}

	public String routerStrategy() {
		return this.config.router();
	}

	String modelFor(ModelTier tier) {
		String model = tierConfig(tier).model();
		return StringUtils.hasText(model) ? model : this.defaultModel;
	}

	private AcmeProperties.Gateway.Tier tierConfig(ModelTier tier) {
		return tier == ModelTier.FAST ? this.config.fast() : this.config.strong();
	}

	private void count(ModelTier tier, String outcome) {
		this.meterRegistry.counter("acme.gateway.calls", "tier", tier.name(), "outcome", outcome).increment();
	}

	private static <T extends Throwable> T findCause(Throwable ex, Class<T> type) {
		for (Throwable t = ex; t != null; t = t.getCause() == t ? null : t.getCause()) {
			if (type.isInstance(t)) {
				return type.cast(t);
			}
		}
		return null;
	}

	private static String rootMessage(Throwable ex) {
		Throwable t = ex;
		while (t.getCause() != null && t.getCause() != t) {
			t = t.getCause();
		}
		return t.getMessage() != null ? t.getMessage() : t.getClass().getSimpleName();
	}

	/**
	 * @param fellBack true when the answer came from another tier than the router chose
	 * @param booking tokens and cost booked to the team
	 */
	public record Result(String answer, Route route, ModelTier answeredBy, String model, boolean fellBack,
			List<Attempt> attempts, Booking booking) {
	}

	/**
	 * One try on one tier.
	 * @param outcome answered, failed or skipped (circuit open)
	 */
	public record Attempt(ModelTier tier, String model, String outcome, String error, long millis) {
	}

	public record TierStatus(ModelTier tier, String model, int maxOutputTokens, double inputPricePerMillion,
			double outputPricePerMillion, boolean simulatedOutage, Instant circuitOpenUntil) {
	}

	/** Every tier failed or was skipped. Returned as HTTP 503 with the attempts. */
	public static class AllTiersFailedException extends RuntimeException implements ExpectedOutcome {

		private final List<Attempt> attempts;

		public AllTiersFailedException(List<Attempt> attempts) {
			super("No model tier could answer: " + attempts.stream()
				.map(a -> a.tier() + " " + a.outcome() + (a.error() != null ? " (" + a.error() + ")" : ""))
				.toList());
			this.attempts = attempts;
		}

		public List<Attempt> getAttempts() {
			return this.attempts;
		}

		@Override
		public String outcome() {
			return "all_tiers_failed";
		}

	}

}

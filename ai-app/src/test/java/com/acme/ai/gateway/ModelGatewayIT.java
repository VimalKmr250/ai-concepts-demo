package com.acme.ai.gateway;

import java.math.BigDecimal;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;

import com.acme.ai.support.PgVectorContainerConfig;
import com.acme.ai.support.StubChatModel;
import com.acme.ai.support.StubModelsConfig;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatExceptionOfType;

/**
 * Routing, fallback and token budgets of the model gateway, with a scripted model and the real
 * usage table. Tier models come from application.yml (fast: qwen3-1.7b, strong: qwen3-4b).
 */
@SpringBootTest(properties = { "spring.ai.model.chat=none", "spring.ai.model.embedding=none",
		"acme.rag.ingest-on-startup=false" })
@Import({ PgVectorContainerConfig.class, StubModelsConfig.class })
class ModelGatewayIT {

	@Autowired
	ModelGateway gateway;

	@Autowired
	UsageLedger ledger;

	@Autowired
	StubChatModel model;

	@BeforeEach
	void reset() {
		this.model.reset();
		// echo which model answered, so tests can see where a request went
		this.model.otherwise(p -> new AssistantMessage("answer from " + p.getOptions().getModel()));
		this.ledger.reset();
	}

	@AfterEach
	void endOutages() {
		for (ModelTier tier : ModelTier.values()) {
			this.gateway.simulateOutage(tier, false);
		}
		this.model.otherwise(p -> new AssistantMessage("ok"));
	}

	@Test
	void routesShortRequestsToTheFastModelAndBooksTheTokens() {
		var result = this.gateway.ask("support", "What are your support hours?", null);

		assertThat(result.answer()).isEqualTo("answer from qwen3-1.7b");
		assertThat(result.route().tier()).isEqualTo(ModelTier.FAST);
		assertThat(result.fellBack()).isFalse();
		assertThat(result.booking().team()).isEqualTo("support");
		assertThat(result.booking().reported()).isFalse(); // the stub reports no usage, so it is estimated
		assertThat(this.ledger.usedToday("support")).isEqualTo(result.booking().inputTokens() + result.booking().outputTokens());
		assertThat(this.ledger.today()).singleElement().satisfies(u -> {
			assertThat(u.requests()).isEqualTo(1);
			assertThat(u.fastRequests()).isEqualTo(1);
			assertThat(u.costUsd()).isGreaterThan(BigDecimal.ZERO);
		});
	}

	@Test
	void capsTheAnswerLengthAtTheTiersLimit() {
		this.gateway.ask("engineering", "Compare REST and gRPC for our internal APIs.", null);

		assertThat(this.model.lastPrompt().getOptions().getModel()).isEqualTo("qwen3-4b");
		assertThat(this.model.lastPrompt().getOptions().getMaxTokens()).isEqualTo(1200);
	}

	@Test
	void fallsBackToTheOtherTierWhenTheChosenModelFails() {
		this.model.reply(p -> {
			throw new IllegalStateException("Model qwen3-4b is not loaded");
		});

		var result = this.gateway.ask("engineering", "Analyze the trade-offs of moving to fibre-only plans.", null);

		assertThat(result.route().tier()).isEqualTo(ModelTier.STRONG);
		assertThat(result.answeredBy()).isEqualTo(ModelTier.FAST);
		assertThat(result.fellBack()).isTrue();
		assertThat(result.attempts()).extracting(ModelGateway.Attempt::outcome).containsExactly("failed", "answered");
		assertThat(result.attempts().get(0).error()).contains("not loaded");
	}

	@Test
	void aFailedTierIsSkippedWhileItsCircuitIsOpen() {
		this.model.reply(p -> {
			throw new IllegalStateException("timeout");
		});
		this.gateway.ask("engineering", "Analyze our churn.", null);

		var second = this.gateway.ask("engineering", "Analyze our churn again.", null);

		assertThat(second.attempts()).extracting(ModelGateway.Attempt::outcome).containsExactly("skipped", "answered");
		assertThat(this.gateway.tiers()).filteredOn(t -> t.tier() == ModelTier.STRONG)
			.singleElement()
			.satisfies(t -> assertThat(t.circuitOpenUntil()).isNotNull());
	}

	@Test
	void simulatedOutageOfBothTiersFailsWithTheAttempts() {
		this.gateway.simulateOutage(ModelTier.FAST, true);
		this.gateway.simulateOutage(ModelTier.STRONG, true);

		assertThatExceptionOfType(ModelGateway.AllTiersFailedException.class)
			.isThrownBy(() -> this.gateway.ask("support", "Hello?", null))
			.satisfies(ex -> assertThat(ex.getAttempts()).hasSize(2));
		assertThat(this.model.prompts()).isEmpty();
	}

	@Test
	void aTeamOverItsBudgetIsRejectedBeforeAnyModelCallAndNotRetried() {
		// marketing's daily budget is 3,000 tokens
		this.ledger.record("marketing", ModelTier.FAST, "qwen3-1.7b", 2000, 990, BigDecimal.ZERO, 100);

		assertThatExceptionOfType(BudgetExceededException.class)
			.isThrownBy(() -> this.gateway.ask("marketing", "Write a tagline for our fibre launch.", null))
			.satisfies(ex -> {
				assertThat(ex.getBudget()).isEqualTo(3000);
				assertThat(ex.getUsed()).isEqualTo(2990);
			});
		assertThat(this.model.prompts()).isEmpty();
	}

	@Test
	void theRemainingBudgetCapsTheAnswerLength() {
		this.ledger.record("marketing", ModelTier.FAST, "qwen3-1.7b", 2000, 800, BigDecimal.ZERO, 100);

		var result = this.gateway.ask("marketing", "Write a tagline.", ModelTier.FAST);

		// 200 tokens left, minus the estimated prompt
		assertThat(result.booking().maxTokens()).isLessThan(200).isGreaterThanOrEqualTo(TokenBudgetAdvisor.MIN_ANSWER_TOKENS);
		assertThat(this.model.lastPrompt().getOptions().getMaxTokens()).isEqualTo(result.booking().maxTokens());
	}

	@Test
	void theCallerCanChooseTheTier() {
		var result = this.gateway.ask("support", "Hi", ModelTier.STRONG);

		assertThat(result.route()).isEqualTo(new TierRouter.Route(ModelTier.STRONG, "chosen by the caller", "caller"));
		assertThat(result.model()).isEqualTo("qwen3-4b");
	}

}

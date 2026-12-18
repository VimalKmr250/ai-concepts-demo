package com.acme.ai.gateway;

import org.junit.jupiter.api.Test;

import com.acme.ai.gateway.TierRouter.Route;

import static org.assertj.core.api.Assertions.assertThat;

class TierRouterTest {

	@Test
	void shortFactualRequestsGoToTheFastTier() {
		Route route = TierRouter.rules("What are the support hours on Saturdays?");

		assertThat(route.tier()).isEqualTo(ModelTier.FAST);
		assertThat(route.strategy()).isEqualTo("rules");
	}

	@Test
	void analysisGoesToTheStrongTier() {
		Route route = TierRouter.rules("Compare our Pro and Ultra plans for a family of five that streams 4K.");

		assertThat(route.tier()).isEqualTo(ModelTier.STRONG);
		assertThat(route.reason()).contains("asks for analysis").contains("Compare");
	}

	@Test
	void codeAndLongPromptsGoToTheStrongTier() {
		assertThat(TierRouter.rules("Why does this fail?\n```java\nint x = 1 / 0;\n```").reason()).contains("contains code");
		assertThat(TierRouter.rules("word ".repeat(200)).reason()).contains("long prompt");
	}

	@Test
	void manyQuestionsAtOnceGoToTheStrongTier() {
		assertThat(TierRouter.rules("Is it fast? Is it cheap? Is it reliable?").tier()).isEqualTo(ModelTier.STRONG);
	}

	@Test
	void llmRouterFallsBackToTheRulesWhenTheModelFails() {
		var model = new com.acme.ai.support.StubChatModel().reply(p -> {
			throw new IllegalStateException("model not loaded");
		});
		TierRouter router = new TierRouter("llm",
				com.acme.ai.support.TestFixtures.aiClients(model).forFeature("gateway-router").build());

		Route route = router.route("Hi there");

		assertThat(route.tier()).isEqualTo(ModelTier.FAST);
		assertThat(route.reason()).contains("llm router failed");
	}

	@Test
	void llmRouterUsesTheModelsDecision() {
		var model = new com.acme.ai.support.StubChatModel().reply("{\"tier\":\"STRONG\",\"reason\":\"needs reasoning\"}");
		TierRouter router = new TierRouter("llm",
				com.acme.ai.support.TestFixtures.aiClients(model).forFeature("gateway-router").build());

		assertThat(router.route("Hi there")).isEqualTo(new Route(ModelTier.STRONG, "llm router: needs reasoning", "llm"));
	}

}

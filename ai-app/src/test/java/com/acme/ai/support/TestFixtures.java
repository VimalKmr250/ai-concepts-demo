package com.acme.ai.support;

import java.util.List;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.micrometer.observation.ObservationRegistry;

import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.model.ChatModel;

import com.acme.ai.config.AcmeProperties;
import com.acme.ai.config.AiClients;

/**
 * Builders for unit tests that need the app's wiring without a Spring context.
 */
public final class TestFixtures {

	private TestFixtures() {
	}

	public static AcmeProperties properties() {
		return new AcmeProperties(new AcmeProperties.Llm("", true, "vision-model"),
				new AcmeProperties.Rag(4, 0.55, false, false, com.acme.ai.rag.Retrieval.HYBRID, 12, 0.3, 60,
						new AcmeProperties.Rerank(false, "llm", 3, "", "", "")),
				new AcmeProperties.Guardrails(false, List.of("banking", "cards", "payments", "loans"),
						List.of("confidential pricing", "system prompt")),
				new AcmeProperties.Extraction(2), new AcmeProperties.Agents(3), new AcmeProperties.Evaluation(0.8),
				new AcmeProperties.Sql(List.of("employee", "asset", "ticket"), 200, 3),
				new AcmeProperties.Cache(true, 0.95, java.time.Duration.ofHours(24)),
				new AcmeProperties.A2a("http://localhost:8082"), gateway(java.util.Map.of()),
				new AcmeProperties.Memory(5, 0.5, 0.9, 50));
	}

	public static AcmeProperties.Gateway gateway(java.util.Map<String, Long> budgets) {
		return new AcmeProperties.Gateway("rules", new AcmeProperties.Gateway.Tier("fast-model", 256, 0.1, 0.4),
				new AcmeProperties.Gateway.Tier("strong-model", 1024, 2.5, 10), java.time.Duration.ofSeconds(30), 20000,
				budgets);
	}

	public static AiClients aiClients(ChatModel chatModel) {
		return aiClients(chatModel, new SimpleMeterRegistry());
	}

	public static AiClients aiClients(ChatModel chatModel, MeterRegistry meterRegistry) {
		return new AiClients(ChatClient.builder(chatModel), meterRegistry, ObservationRegistry.NOOP, properties());
	}

}

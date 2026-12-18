package com.acme.ai.rag;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.client.RestClient;

import com.acme.ai.config.AcmeProperties;
import com.acme.ai.config.AiClients;

@Configuration(proxyBeanMethods = false)
class RerankerConfig {

	@Bean
	Reranker reranker(AcmeProperties properties, AiClients aiClients) {
		AcmeProperties.Rerank config = properties.rag().rerank();
		return switch (config.type()) {
			case "llm" -> new LlmReranker(aiClients, config.minScore());
			case "api" -> new ApiReranker(RestClient.builder(), config.apiUrl(), config.apiModel(), config.apiKey());
			default -> throw new IllegalStateException("acme.rag.rerank.type must be llm or api, not " + config.type());
		};
	}

}

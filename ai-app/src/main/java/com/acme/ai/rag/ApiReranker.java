package com.acme.ai.rag;

import java.util.List;

import org.springframework.ai.document.Document;
import org.springframework.http.HttpHeaders;
import org.springframework.util.StringUtils;
import org.springframework.web.client.RestClient;

/**
 * Reranking with a cross-encoder behind a Cohere-compatible {@code POST /rerank} endpoint:
 * {@code {model, query, documents, top_n}} in, {@code {results: [{index, relevance_score}]}} out.
 * <p>
 * The same request shape is served by Cohere, Jina, Voyage, Hugging Face TEI (behind a
 * compatibility route), vLLM and llama.cpp's server, so the local model (for example
 * {@code bge-reranker-v2-m3}) and a hosted one are a configuration change apart.
 */
public class ApiReranker implements Reranker {

	private final RestClient restClient;

	private final String model;

	public ApiReranker(RestClient.Builder builder, String url, String model, String apiKey) {
		if (!StringUtils.hasText(url)) {
			throw new IllegalStateException("acme.rag.rerank.api-url must be set when acme.rag.rerank.type=api");
		}
		this.restClient = builder.baseUrl(url).defaultHeaders(h -> {
			if (StringUtils.hasText(apiKey)) {
				h.set(HttpHeaders.AUTHORIZATION, "Bearer " + apiKey);
			}
		}).build();
		this.model = model;
	}

	@Override
	public List<Document> rerank(String question, List<Document> candidates, int topN) {
		Response response = this.restClient.post()
			.body(new Request(this.model, question, candidates.stream().map(Document::getText).toList(), topN))
			.retrieve()
			.body(Response.class);
		if (response == null || response.results() == null) {
			return candidates.stream().limit(topN).toList();
		}
		return response.results()
			.stream()
			.filter(r -> r.index() >= 0 && r.index() < candidates.size())
			.sorted((a, b) -> Double.compare(b.relevance_score(), a.relevance_score()))
			.limit(topN)
			.map(r -> Reranker.withScore(candidates.get(r.index()), r.relevance_score()))
			.toList();
	}

	record Request(String model, String query, List<String> documents, int top_n) {
	}

	record Response(List<Result> results) {
	}

	record Result(int index, double relevance_score) {
	}

}

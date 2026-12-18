package com.acme.ai.rag;

import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import com.fasterxml.jackson.annotation.JsonPropertyDescription;

import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.prompt.ChatOptions;
import org.springframework.ai.document.Document;

import com.acme.ai.config.AiClients;

/**
 * Reranking with the chat model as judge ("LLM reranker"): one call scores every candidate
 * 0-10 for how directly it answers the question. Candidates below {@code minScore} are dropped,
 * so an off-topic question can end with no context at all, and the RAG answer says "not found".
 * <p>
 * One extra model call per question; a dedicated cross-encoder ({@link ApiReranker}) is faster
 * and cheaper, but this works with nothing more than the model already loaded.
 */
public class LlmReranker implements Reranker {

	private static final String SYSTEM = """
			You are a search relevance judge. For each numbered passage, score how well it answers the question:
			10 = answers it directly, 6 = clearly related and partly answers it, 3 = same topic but does not answer it,
			0 = unrelated. Judge only the passage text. Return a score for every passage.""";

	private final ChatClient chatClient;

	private final int minScore;

	public LlmReranker(AiClients aiClients, int minScore) {
		this.chatClient = aiClients.forFeature("rag-rerank").defaultOptions(ChatOptions.builder().temperature(0.0)).build();
		this.minScore = minScore;
	}

	@Override
	public List<Document> rerank(String question, List<Document> candidates, int topN) {
		String passages = IntStream.range(0, candidates.size())
			.mapToObj(i -> "[%d] %s".formatted(i + 1, candidates.get(i).getText().strip().replaceAll("\\s+", " ")))
			.collect(Collectors.joining("\n\n"));
		Scores scores = this.chatClient.prompt()
			.system(SYSTEM)
			.user("Question: %s%n%nPassages:%n%s".formatted(question, passages))
			.call()
			.entity(Scores.class, spec -> spec.useProviderStructuredOutput());

		Map<Integer, Integer> byPassage = new HashMap<>();
		if (scores != null && scores.scores() != null) {
			scores.scores().forEach(s -> byPassage.merge(s.passage(), s.score(), Math::max));
		}
		return IntStream.range(0, candidates.size())
			.boxed()
			.filter(i -> byPassage.getOrDefault(i + 1, 0) >= this.minScore)
			// best score first; ties keep the first-stage order
			.sorted(Comparator.comparingInt((Integer i) -> -byPassage.get(i + 1)).thenComparingInt(i -> i))
			.limit(topN)
			.map(i -> Reranker.withScore(candidates.get(i), byPassage.get(i + 1)))
			.toList();
	}

	public record Scores(List<Score> scores) {
	}

	public record Score(@JsonPropertyDescription("Passage number, e.g. 1 for [1]") int passage,
			@JsonPropertyDescription("Relevance 0-10") int score) {
	}

}

package com.acme.ai.rag;

import java.util.ArrayList;
import java.util.List;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.client.ChatClientResponse;
import org.springframework.ai.chat.prompt.PromptTemplate;
import org.springframework.ai.document.Document;
import org.springframework.ai.rag.advisor.RetrievalAugmentationAdvisor;
import org.springframework.ai.rag.generation.augmentation.ContextualQueryAugmenter;
import org.springframework.ai.rag.preretrieval.query.transformation.QueryTransformer;
import org.springframework.ai.rag.preretrieval.query.transformation.RewriteQueryTransformer;
import org.springframework.stereotype.Service;

import com.acme.ai.cache.SemanticCacheAdvisor;
import com.acme.ai.cache.SemanticCacheService;
import com.acme.ai.cache.SemanticCacheService.CacheInfo;
import com.acme.ai.config.AcmeProperties;
import com.acme.ai.config.AiClients;

/**
 * Demo 3 - employee Q&A over the Acme handbook (retrieval-augmented generation).
 * <p>
 * Uses Spring AI's modular RAG: optional query rewrite → retrieval (vector, keyword or hybrid,
 * with a category filter, see {@link RetrievalService}) → optional reranking ({@link Reranker}) →
 * prompt augmentation with numbered sources. When nothing relevant is retrieved the augmenter
 * makes the model say so instead of guessing.
 */
@Service
public class PolicyQaService {

	public static final String NOT_FOUND = "I couldn't find that in the Acme handbook documents.";

	private static final PromptTemplate ANSWER_TEMPLATE = new PromptTemplate("""
			You answer questions from Acme Corp employees using ONLY the handbook excerpts below.
			Each excerpt starts with a source number like [1].

			---------------------
			{context}
			---------------------

			Rules:
			1. Answer in at most 4 sentences, citing sources inline like [1] or [2].
			2. If the excerpts do not contain the answer, reply exactly: "%s"
			3. Do not use prior knowledge and do not mention "the excerpts" or "the context".

			Question: {query}
			Answer:
			""".formatted(NOT_FOUND));

	private static final PromptTemplate EMPTY_CONTEXT_TEMPLATE = new PromptTemplate("""
			Reply exactly with this sentence and nothing else: "%s"
			""".formatted(NOT_FOUND));

	private final ChatClient chatClient;

	private final AcmeProperties.Rag config;

	private final RetrievalService retrieval;

	private final Reranker reranker;

	private final List<QueryTransformer> queryTransformers = new ArrayList<>();

	public PolicyQaService(AiClients aiClients, RetrievalService retrieval, Reranker reranker,
			AcmeProperties properties, SemanticCacheService cache) {
		this.config = properties.rag();
		this.retrieval = retrieval;
		this.reranker = reranker;
		if (this.config.rewriteQuery()) {
			this.queryTransformers
				.add(RewriteQueryTransformer.builder().chatClientBuilder(aiClients.forFeature("rag-rewrite")).build());
		}
		// demo 11: repeated questions are answered from the semantic cache before retrieval runs
		this.chatClient = aiClients.forFeature("rag").defaultAdvisors(new SemanticCacheAdvisor(cache, "rag")).build();
	}

	public Answer ask(String question, Category category) {
		return ask(question, category, defaults());
	}

	public Answer ask(String question, Category category, Settings settings) {
		return ask(question, category, settings, true).answer();
	}

	/** The configured retrieval mode and reranking, as used when a request doesn't choose. */
	public Settings defaults() {
		return new Settings(this.config.topK(), this.config.similarityThreshold(), this.config.retrieval(),
				this.config.rerank().enabled());
	}

	/**
	 * Answers with explicit retrieval settings and without the cache (used by the evaluation
	 * demo, which must measure the real pipeline) and returns the retrieved documents for grading.
	 */
	public AnswerWithContext ask(String question, Category category, int topK, double similarityThreshold) {
		Settings defaults = defaults();
		return ask(question, category, new Settings(topK, similarityThreshold, defaults.retrieval(), defaults.rerank()),
				false);
	}

	private AnswerWithContext ask(String question, Category category, Settings settings, boolean useCache) {
		ChatClientResponse response = this.chatClient.prompt()
			.user(question)
			.advisors(ragAdvisor(category, settings))
			.advisors(a -> {
				// answers are only reused for the same filter and retrieval settings
				a.param(SemanticCacheAdvisor.SCOPE, cacheScope(category, settings));
				a.param(SemanticCacheAdvisor.BYPASS, !useCache);
			})
			.call()
			.chatClientResponse();

		String answer = response.chatResponse() != null && response.chatResponse().getResult() != null
				? response.chatResponse().getResult().getOutput().getText() : NOT_FOUND;
		@SuppressWarnings("unchecked")
		List<Document> documents = (List<Document>) response.context()
			.getOrDefault(RetrievalAugmentationAdvisor.DOCUMENT_CONTEXT, List.of());
		List<Citation> citations = citations(documents, answer);
		CacheInfo cache = (CacheInfo) response.context().get(SemanticCacheAdvisor.CTX_CACHE);
		return new AnswerWithContext(new Answer(answer, citations, cache), documents);
	}

	/** Cache scope of the default settings, for probing the cache without asking. */
	public String defaultCacheScope(Category category) {
		return cacheScope(category, defaults());
	}

	private static String cacheScope(Category category, Settings s) {
		return (category == null ? "ALL" : category.name()) + "|k=" + s.topK() + "|t=" + s.similarityThreshold() + "|"
				+ s.retrieval() + (s.rerank() ? "+rerank" : "");
	}

	/**
	 * Runs retrieval only, once per strategy, so the UI can show side by side what each one finds
	 * for the same question. Reranking (one model call) runs only when asked.
	 */
	public Comparison compare(String question, Category category, boolean rerank) {
		int k = this.config.topK();
		double t = this.config.similarityThreshold();
		List<Citation> reranked = null;
		if (rerank) {
			List<Document> candidates = this.retrieval.retrieve(question, category, Retrieval.HYBRID,
					this.config.candidates(), t);
			reranked = citations(this.reranker.rerank(question, candidates, k), null);
		}
		return new Comparison(citations(this.retrieval.vector(question, category, k, t), null),
				citations(this.retrieval.keyword(question, category, k), null),
				citations(this.retrieval.hybrid(question, category, k, t), null), reranked);
	}

	private static List<Citation> citations(List<Document> documents, String answer) {
		return IntStream.range(0, documents.size())
			.mapToObj(i -> Citation.of(i + 1, documents.get(i), answer != null && answer.contains("[" + (i + 1) + "]")))
			.toList();
	}

	private RetrievalAugmentationAdvisor ragAdvisor(Category category, Settings s) {
		// with reranking, retrieve a wider candidate set and let the reranker pick the best top-k
		int retrieveK = s.rerank() ? Math.max(s.topK(), this.config.candidates()) : s.topK();
		var builder = RetrievalAugmentationAdvisor.builder()
			.queryTransformers(this.queryTransformers)
			.documentRetriever(query -> this.retrieval.retrieve(query.text(), category, s.retrieval(), retrieveK,
					s.similarityThreshold()));
		if (s.rerank()) {
			builder.documentPostProcessors(this.reranker.asPostProcessor(s.topK()));
		}
		return builder.queryAugmenter(ContextualQueryAugmenter.builder()
				.promptTemplate(ANSWER_TEMPLATE)
				.emptyContextPromptTemplate(EMPTY_CONTEXT_TEMPLATE)
				.documentFormatter(PolicyQaService::numberedSources)
				.build())
			.build();
	}

	public record AnswerWithContext(Answer answer, List<Document> documents) {
	}

	/**
	 * Retrieval settings for one question.
	 * @param retrieval vector, keyword or hybrid
	 * @param rerank rerank a wider candidate set down to {@code topK}
	 */
	public record Settings(int topK, double similarityThreshold, Retrieval retrieval, boolean rerank) {
	}

	/** What each retrieval strategy finds for the same question. {@code reranked} is null when not requested. */
	public record Comparison(List<Citation> vector, List<Citation> keyword, List<Citation> hybrid,
			List<Citation> reranked) {
	}

	private static String numberedSources(List<Document> documents) {
		return IntStream.range(0, documents.size())
			.mapToObj(i -> "[%d] (%s)%n%s".formatted(i + 1, documents.get(i).getMetadata().get("source"),
					documents.get(i).getText()))
			.collect(Collectors.joining("\n\n"));
	}

	/**
	 * @param cache whether the semantic cache answered (null when the cache was bypassed)
	 */
	public record Answer(String answer, List<Citation> citations, CacheInfo cache) {
	}

	/**
	 * A retrieved chunk; {@code cited} is true when the answer references it as [number]. The
	 * ranks say which retriever found it (null = not found by that one); {@code rerankScore} is
	 * set when a reranker scored it.
	 */
	public record Citation(int number, String source, String category, Double score, boolean cited,
			String snippet, Integer vectorRank, Integer keywordRank, Double vectorScore, Double rerankScore) {

		static Citation of(int number, Document doc, boolean cited) {
			String text = doc.getText() == null ? "" : doc.getText().strip();
			var md = doc.getMetadata();
			return new Citation(number, String.valueOf(md.get("source")), String.valueOf(md.get("category")),
					doc.getScore(), cited, text.length() > 400 ? text.substring(0, 400) + "…" : text,
					integer(md.get(RetrievalService.VECTOR_RANK)), integer(md.get(RetrievalService.KEYWORD_RANK)),
					decimal(md.get(RetrievalService.VECTOR_SCORE)), decimal(md.get(Reranker.RERANK_SCORE)));
		}

		private static Integer integer(Object v) {
			return v instanceof Number n ? n.intValue() : null;
		}

		private static Double decimal(Object v) {
			return v instanceof Number n ? n.doubleValue() : null;
		}

	}

}

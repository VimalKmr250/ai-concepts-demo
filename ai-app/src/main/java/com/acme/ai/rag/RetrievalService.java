package com.acme.ai.rag;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

import org.springframework.ai.document.Document;
import org.springframework.ai.vectorstore.SearchRequest;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.ai.vectorstore.filter.FilterExpressionBuilder;
import org.springframework.beans.factory.InitializingBean;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;

import com.acme.ai.config.AcmeProperties;

/**
 * Demo 3 - first-stage retrieval: vector search, keyword search, or both fused (hybrid).
 * <p>
 * Embeddings capture meaning but blur exact tokens: a phone extension, a product name or an
 * error code. Full-text search is the opposite. Hybrid search runs both over the same chunks
 * and merges the two rankings with <b>reciprocal rank fusion</b> (RRF): each chunk scores
 * {@code 1 / (k + rank)} in every list it appears in. RRF needs no score normalisation, which
 * matters because cosine similarity and {@code ts_rank} are on unrelated scales.
 * <p>
 * Keyword search uses Postgres's own full-text search over Spring AI's {@code vector_store}
 * table, with a GIN expression index, so no second search engine is needed.
 */
@Service
public class RetrievalService implements InitializingBean {

	private static final Logger log = LoggerFactory.getLogger(RetrievalService.class);

	/** Metadata keys added to retrieved chunks, shown in the UI as "why was this retrieved". */
	public static final String VECTOR_RANK = "vectorRank";

	public static final String KEYWORD_RANK = "keywordRank";

	public static final String VECTOR_SCORE = "vectorScore";

	public static final String KEYWORD_SCORE = "keywordScore";

	private static final TypeReference<Map<String, Object>> MAP = new TypeReference<>() {
	};

	// Terms of the question as Postgres lexemes (stemmed, stop words removed), OR-ed into a tsquery.
	// Lexemes are cast straight to tsquery so they are not parsed or stemmed a second time.
	private static final String KEYWORD_SQL = """
			WITH q AS (
			  SELECT array_agg(quote_literal(l)) AS terms
			  FROM unnest(tsvector_to_array(to_tsvector('english', :question))) AS l
			), d AS (
			  SELECT v.id::text AS id, v.content, v.metadata::text AS md, to_tsvector('english', v.content) AS tsv,
			         array_to_string(q.terms, ' | ')::tsquery AS query, q.terms
			  FROM vector_store v, q
			  WHERE cardinality(q.terms) > 0
			    AND to_tsvector('english', v.content) @@ array_to_string(q.terms, ' | ')::tsquery
			    AND (CAST(:category AS text) IS NULL OR v.metadata->>'category' = :category)
			)
			SELECT id, content, md, ts_rank_cd(tsv, query) AS rank,
			       (SELECT count(*) FROM unnest(terms) t WHERE tsv @@ t::tsquery)::float / cardinality(terms) AS coverage
			FROM d
			ORDER BY rank DESC, coverage DESC
			LIMIT :limit
			""";

	private final VectorStore vectorStore;

	private final JdbcClient jdbc;

	private final AcmeProperties.Rag config;

	private final JsonMapper json = JsonMapper.builder().build();

	public RetrievalService(VectorStore vectorStore, JdbcClient jdbc, AcmeProperties properties) {
		this.vectorStore = vectorStore;
		this.jdbc = jdbc;
		this.config = properties.rag();
	}

	/**
	 * The full-text index lives on Spring AI's table, which Spring AI creates at startup (after
	 * Flyway has run), so it is created here rather than in a migration.
	 */
	@Override
	public void afterPropertiesSet() {
		this.jdbc.sql("CREATE INDEX IF NOT EXISTS vector_store_content_fts ON vector_store USING gin (to_tsvector('english', content))")
			.update();
		log.info("Full-text index on vector_store ready (hybrid retrieval)");
	}

	public List<Document> retrieve(String question, Category category, Retrieval mode, int topK,
			double similarityThreshold) {
		return switch (mode) {
			case VECTOR -> vector(question, category, topK, similarityThreshold);
			case KEYWORD -> keyword(question, category, topK);
			case HYBRID -> hybrid(question, category, topK, similarityThreshold);
		};
	}

	public List<Document> vector(String question, Category category, int topK, double similarityThreshold) {
		SearchRequest.Builder request = SearchRequest.builder()
			.query(question)
			.topK(topK)
			.similarityThreshold(similarityThreshold);
		if (category != null) {
			request.filterExpression(new FilterExpressionBuilder().eq("category", category.name()).build());
		}
		List<Document> found = this.vectorStore.similaritySearch(request.build());
		List<Document> result = new ArrayList<>();
		for (int i = 0; i < found.size(); i++) {
			Document d = found.get(i);
			result.add(withMetadata(d, d.getScore(), Map.of(VECTOR_RANK, i + 1, VECTOR_SCORE, score(d))));
		}
		return result;
	}

	public List<Document> keyword(String question, Category category, int topK) {
		List<KeywordHit> hits = this.jdbc.sql(KEYWORD_SQL)
			.param("question", question)
			.param("category", category == null ? null : category.name())
			.param("limit", topK * 2)
			.query((rs, n) -> new KeywordHit(rs.getString("id"), rs.getString("content"), rs.getString("md"),
					rs.getDouble("rank"), rs.getDouble("coverage")))
			.list();
		List<Document> result = new ArrayList<>();
		for (KeywordHit hit : hits) {
			// a chunk sharing one common word ("days") with a long question is not a real match
			if (hit.coverage() < this.config.keywordMinCoverage() || result.size() == topK) {
				continue;
			}
			Map<String, Object> md = new HashMap<>(this.json.readValue(hit.metadata(), MAP));
			md.put(KEYWORD_RANK, result.size() + 1);
			md.put(KEYWORD_SCORE, Math.round(hit.rank() * 1000) / 1000.0);
			result.add(Document.builder().id(hit.id()).text(hit.content()).metadata(md).score(hit.rank()).build());
		}
		return result;
	}

	/**
	 * Vector and keyword candidates merged with reciprocal rank fusion; the best {@code topK}.
	 */
	public List<Document> hybrid(String question, Category category, int topK, double similarityThreshold) {
		int candidates = Math.max(topK, this.config.candidates());
		return fuse(vector(question, category, candidates, similarityThreshold), keyword(question, category, candidates),
				this.config.rrfK(), topK);
	}

	/**
	 * Reciprocal rank fusion. A chunk found by both retrievers keeps the metadata of both, and its
	 * score becomes the fused score.
	 */
	static List<Document> fuse(List<Document> vector, List<Document> keyword, int k, int topK) {
		Map<String, Double> scores = new HashMap<>();
		Map<String, Map<String, Object>> metadata = new HashMap<>();
		Map<String, Document> byId = new LinkedHashMap<>();
		for (List<Document> list : List.of(vector, keyword)) {
			for (int i = 0; i < list.size(); i++) {
				Document d = list.get(i);
				scores.merge(d.getId(), 1.0 / (k + i + 1), Double::sum);
				metadata.computeIfAbsent(d.getId(), id -> new HashMap<>()).putAll(d.getMetadata());
				byId.putIfAbsent(d.getId(), d);
			}
		}
		return byId.values()
			.stream()
			.sorted(Comparator.comparingDouble((Document d) -> -scores.get(d.getId())))
			.limit(topK)
			.map(d -> Document.builder()
				.id(d.getId())
				.text(d.getText())
				.metadata(metadata.get(d.getId()))
				.score(scores.get(d.getId()))
				.build())
			.toList();
	}

	private static Document withMetadata(Document d, Double score, Map<String, Object> extra) {
		Map<String, Object> md = new HashMap<>(d.getMetadata());
		md.putAll(extra);
		return Document.builder().id(d.getId()).text(d.getText()).metadata(md).score(score).build();
	}

	private static double score(Document d) {
		return d.getScore() == null ? 0 : Math.round(d.getScore() * 1000) / 1000.0;
	}

	private record KeywordHit(String id, String content, String metadata, double rank, double coverage) {
	}

}

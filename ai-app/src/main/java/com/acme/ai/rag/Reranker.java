package com.acme.ai.rag;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.springframework.ai.document.Document;
import org.springframework.ai.rag.Query;
import org.springframework.ai.rag.postretrieval.document.DocumentPostProcessor;

/**
 * Demo 3 - second-stage reranking. First-stage retrieval is tuned for recall: it is cheap and
 * returns a dozen candidates, some only loosely related. A reranker reads the question and each
 * candidate <i>together</i> and scores how well the candidate answers it, which is far more
 * precise than comparing two independently computed embeddings.
 * <p>
 * Implementations: {@link LlmReranker} (the chat model judges, works with any local model) and
 * {@link ApiReranker} (a cross-encoder behind a Cohere-compatible {@code /rerank} endpoint, the
 * usual production choice). Selected with {@code acme.rag.rerank.type}.
 */
public interface Reranker {

	String RERANK_SCORE = "rerankScore";

	/**
	 * @return at most {@code topN} documents, best first, each with {@link #RERANK_SCORE} metadata;
	 * documents judged irrelevant may be dropped entirely
	 */
	List<Document> rerank(String question, List<Document> candidates, int topN);

	/** Spring AI's RAG pipeline hook: runs after retrieval, before the prompt is built. */
	default DocumentPostProcessor asPostProcessor(int topN) {
		return (Query query, List<Document> documents) -> documents.isEmpty() ? documents
				: rerank(query.text(), documents, topN);
	}

	static Document withScore(Document d, double score) {
		Map<String, Object> md = new HashMap<>(d.getMetadata());
		md.put(RERANK_SCORE, Math.round(score * 1000) / 1000.0);
		return Document.builder().id(d.getId()).text(d.getText()).metadata(md).score(d.getScore()).build();
	}

}

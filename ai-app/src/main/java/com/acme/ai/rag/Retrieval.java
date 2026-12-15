package com.acme.ai.rag;

/**
 * How the RAG demo finds handbook chunks.
 */
public enum Retrieval {

	/** Embedding similarity only. Good at meaning, weak at exact terms, codes and names. */
	VECTOR,

	/** Postgres full-text search only. Good at exact terms, blind to synonyms. */
	KEYWORD,

	/** Both, merged with reciprocal rank fusion. The usual production default. */
	HYBRID

}

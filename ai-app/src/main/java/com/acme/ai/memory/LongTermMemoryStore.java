package com.acme.ai.memory;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import io.micrometer.observation.ObservationRegistry;

import org.springframework.ai.document.DefaultContentFormatter;
import org.springframework.ai.document.Document;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.ai.vectorstore.SearchRequest;
import org.springframework.ai.vectorstore.filter.FilterExpressionBuilder;
import org.springframework.ai.vectorstore.pgvector.PgVectorStore;
import org.springframework.ai.vectorstore.pgvector.PgVectorStore.PgDistanceType;
import org.springframework.ai.vectorstore.pgvector.PgVectorStore.PgIndexType;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;

import com.acme.ai.config.AcmeProperties;
import com.acme.ai.guardrails.PiiRedactor;

/**
 * Demo 14 - long-term memory: durable facts about a customer, kept across conversations in
 * their own pgvector table ({@code long_term_memory}).
 * <p>
 * Each memory is one short statement ("Customer is on the Pro plan"). A new fact <b>replaces</b>
 * an old one when the model says so (the customer upgraded to Ultra), or when it is a
 * near-duplicate rewording of it; anything else is <b>added</b>. Recall only ever searches the
 * customer's own memories.
 */
@Service
public class LongTermMemoryStore {

	public static final String TABLE = "long_term_memory";

	private final PgVectorStore store;

	private final JdbcClient jdbc;

	private final AcmeProperties.Memory config;

	public LongTermMemoryStore(JdbcTemplate jdbcTemplate, JdbcClient jdbc, EmbeddingModel embeddingModel,
			AcmeProperties properties, ObservationRegistry observationRegistry,
			@Value("${spring.ai.vectorstore.pgvector.dimensions:768}") int dimensions) {
		this.store = PgVectorStore.builder(jdbcTemplate, embeddingModel)
			.vectorTableName(TABLE)
			.dimensions(dimensions)
			.distanceType(PgDistanceType.COSINE_DISTANCE)
			.indexType(PgIndexType.HNSW)
			.initializeSchema(true)
			.observationRegistry(observationRegistry)
			.build();
		this.store.afterPropertiesSet();
		this.jdbc = jdbc;
		this.config = properties.memory();
	}

	/**
	 * Memories for the next answer: the customer's profile facts (name, plan, ...), which are
	 * relevant to almost every message, plus the memories most related to {@code text}.
	 */
	public List<Memory> recall(String customerId, String text) {
		Map<String, Memory> recalled = new java.util.LinkedHashMap<>();
		search(customerId, text, this.config.recallTopK(), this.config.recallThreshold())
			.forEach(m -> recalled.put(m.id(), m));
		list(customerId).stream()
			.filter(m -> "profile".equals(m.kind()) && !recalled.containsKey(m.id()))
			.limit(this.config.recallTopK())
			.forEach(m -> recalled.put(m.id(), new Memory(m.id(), m.text(), m.kind(), m.conversationId(), m.createdAt(), 0)));
		return List.copyOf(recalled.values());
	}

	public Change remember(String customerId, String fact, String kind, String conversationId) {
		return remember(customerId, fact, kind, conversationId, null);
	}

	/**
	 * Stores a fact. Payment cards, emails and phone numbers are masked first: memory is
	 * long-lived and is shown back to the model in every later conversation.
	 * @param replaces the stored fact this one supersedes, as named by the model (may be null).
	 * Without it, a stored fact at least {@code update-threshold} similar is treated as an older
	 * wording of the same fact and replaced.
	 */
	public Change remember(String customerId, String fact, String kind, String conversationId, String replaces) {
		String clean = PiiRedactor.redact(fact.strip()).text();
		Optional<Memory> closest = search(customerId, clean, 1, SearchRequest.SIMILARITY_THRESHOLD_ACCEPT_ALL).stream()
			.findFirst();
		if (closest.isPresent() && closest.get().similarity() >= 0.98) {
			// already known, but the fact it replaces may still be stored (e.g. learned again later)
			Optional<Memory> stale = named(customerId, replaces)
				.filter(m -> !m.id().equals(closest.get().id()));
			if (stale.isPresent()) {
				this.store.delete(List.of(stale.get().id()));
				return new Change("updated", clean, stale.get().text(), stale.get().similarity());
			}
			return new Change("unchanged", clean, closest.get().text(), closest.get().similarity());
		}
		Memory replaced = named(customerId, replaces)
			.or(() -> closest.filter(m -> m.similarity() >= this.config.updateThreshold()))
			.orElse(null);
		if (replaced != null) {
			this.store.delete(List.of(replaced.id()));
		}
		Map<String, Object> md = new HashMap<>();
		md.put("customerId", customerId);
		md.put("kind", kind == null ? "fact" : kind.toLowerCase());
		md.put("conversationId", conversationId);
		md.put("createdAt", Instant.now().toEpochMilli());
		Document doc = Document.builder().text(clean).metadata(md).build();
		// embed the statement only, not its bookkeeping metadata
		doc.setContentFormatter(DefaultContentFormatter.builder()
			.withTextTemplate("{content}")
			.withExcludedEmbedMetadataKeys(new ArrayList<>(md.keySet()))
			.build());
		this.store.add(List.of(doc));
		trim(customerId);
		return replaced != null ? new Change("updated", clean, replaced.text(), replaced.similarity())
				: new Change("added", clean, null, closest.map(Memory::similarity).orElse(null));
	}

	/** The stored fact the model said is replaced: an exact match, else a close one. */
	private Optional<Memory> named(String customerId, String replaces) {
		if (replaces == null || replaces.isBlank()) {
			return Optional.empty();
		}
		String wanted = replaces.strip();
		return list(customerId).stream()
			.filter(m -> m.text().equalsIgnoreCase(wanted))
			.findFirst()
			.or(() -> search(customerId, wanted, 1, 0.8).stream().findFirst());
	}

	/** Deletes the memory closest to {@code description}, if it is close enough to be the same fact. */
	public Optional<Change> forget(String customerId, String description) {
		return search(customerId, description, 1, 0.6).stream().findFirst().map(m -> {
			this.store.delete(List.of(m.id()));
			return new Change("forgotten", null, m.text(), m.similarity());
		});
	}

	public List<Memory> list(String customerId) {
		return this.jdbc.sql("""
				SELECT id::text AS id, content, metadata->>'kind' AS kind, metadata->>'conversationId' AS conversation_id,
				       (metadata->>'createdAt')::bigint AS created_at
				FROM long_term_memory WHERE metadata->>'customerId' = ? ORDER BY (metadata->>'createdAt')::bigint""")
			.param(customerId)
			.query((rs, n) -> new Memory(rs.getString("id"), rs.getString("content"), rs.getString("kind"),
					rs.getString("conversation_id"), Instant.ofEpochMilli(rs.getLong("created_at")), 1.0))
			.list();
	}

	public boolean delete(String customerId, String id) {
		return this.jdbc.sql("DELETE FROM long_term_memory WHERE id::text = ? AND metadata->>'customerId' = ?")
			.params(id, customerId)
			.update() > 0;
	}

	/** Right to be forgotten: every memory of the customer. */
	public int forgetAll(String customerId) {
		return this.jdbc.sql("DELETE FROM long_term_memory WHERE metadata->>'customerId' = ?").param(customerId).update();
	}

	private List<Memory> search(String customerId, String text, int topK, double threshold) {
		return this.store
			.similaritySearch(SearchRequest.builder()
				.query(text)
				.topK(topK)
				.similarityThreshold(threshold)
				.filterExpression(new FilterExpressionBuilder().eq("customerId", customerId).build())
				.build())
			.stream()
			.map(d -> new Memory(d.getId(), d.getText(), String.valueOf(d.getMetadata().get("kind")),
					String.valueOf(d.getMetadata().get("conversationId")),
					Instant.ofEpochMilli(((Number) d.getMetadata().getOrDefault("createdAt", 0L)).longValue()),
					d.getScore() == null ? 0 : Math.round(d.getScore() * 1000) / 1000.0))
			.toList();
	}

	/** Keeps the newest {@code maxPerCustomer} memories. */
	private void trim(String customerId) {
		this.jdbc.sql("""
				DELETE FROM long_term_memory WHERE metadata->>'customerId' = :customer AND id IN (
				  SELECT id FROM long_term_memory WHERE metadata->>'customerId' = :customer
				  ORDER BY (metadata->>'createdAt')::bigint DESC OFFSET :max)""")
			.param("customer", customerId)
			.param("max", this.config.maxPerCustomer())
			.update();
	}

	/**
	 * @param similarity to the recall query (1.0 in plain listings, 0 for profile facts recalled regardless)
	 */
	public record Memory(String id, String text, String kind, String conversationId, Instant createdAt,
			double similarity) {
	}

	/**
	 * What one stored fact did to memory.
	 * @param action added, updated (replaced {@code previous}), unchanged, or forgotten
	 */
	public record Change(String action, String text, String previous, Double similarity) {
	}

}

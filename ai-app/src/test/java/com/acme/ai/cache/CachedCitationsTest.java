package com.acme.ai.cache;

import java.util.Map;
import java.util.List;

import org.junit.jupiter.api.Test;

import org.springframework.ai.document.Document;

import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

import static org.assertj.core.api.Assertions.assertThat;

/** A cached answer keeps each source's retrieval ranks and rerank score. */
class CachedCitationsTest {

	@Test
	void retrievalDetailsSurviveTheRoundTripThroughJson() {
		Document retrieved = Document.builder()
			.text("Report a lost laptop to the IT helpdesk (ext. 4357).")
			.metadata(Map.of("source", "it-security-policy.md", "category", "IT", "keywordRank", 1, "rerankScore",
					9.0))
			.score(0.0164)
			.build();

		JsonMapper json = JsonMapper.builder().build();
		String stored = json.writeValueAsString(SemanticCacheService.toCitations(List.of(retrieved)));
		List<Map<String, Object>> read = json.readValue(stored, new TypeReference<>() {
		});
		Document cached = SemanticCacheService.toDocuments(read).getFirst();

		assertThat(cached.getMetadata()).containsEntry("source", "it-security-policy.md")
			.containsEntry("keywordRank", 1)
			.containsEntry("rerankScore", 9.0)
			.doesNotContainKey("vectorRank");
		assertThat(cached.getScore()).isEqualTo(0.0164);
	}

}

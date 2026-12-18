package com.acme.ai.rag;

import java.util.List;
import java.util.Map;

import org.assertj.core.data.Offset;
import org.junit.jupiter.api.Test;

import org.springframework.ai.document.Document;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Reciprocal rank fusion, the merge step of hybrid retrieval.
 */
class RetrievalFusionTest {

	private static Document doc(String id, String rankKey, int rank) {
		return Document.builder().id(id).text("text " + id).metadata(Map.of("source", id + ".md", rankKey, rank)).build();
	}

	@Test
	void chunkFoundByBothRetrieversOutranksChunksFoundByOne() {
		List<Document> vector = List.of(doc("a", "vectorRank", 1), doc("b", "vectorRank", 2));
		List<Document> keyword = List.of(doc("c", "keywordRank", 1), doc("b", "keywordRank", 2));

		List<Document> fused = RetrievalService.fuse(vector, keyword, 60, 3);

		// b: 1/62 + 1/62 beats a (1/61) and c (1/61)
		assertThat(fused).extracting(Document::getId).containsExactly("b", "a", "c");
		assertThat(fused.get(0).getMetadata()).containsEntry("vectorRank", 2).containsEntry("keywordRank", 2);
		assertThat(fused.get(0).getScore()).isCloseTo(2.0 / 62, Offset.offset(1e-9));
	}

	@Test
	void keepsOnlyTopK() {
		List<Document> vector = List.of(doc("a", "vectorRank", 1), doc("b", "vectorRank", 2), doc("c", "vectorRank", 3));

		assertThat(RetrievalService.fuse(vector, List.of(), 60, 2)).extracting(Document::getId).containsExactly("a", "b");
	}

	@Test
	void emptyInputsGiveNothing() {
		assertThat(RetrievalService.fuse(List.of(), List.of(), 60, 4)).isEmpty();
	}

}

package com.acme.ai.rag;

import java.util.List;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import org.springframework.ai.document.Document;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;

import com.acme.ai.support.PgVectorContainerConfig;
import com.acme.ai.support.StubChatModel;
import com.acme.ai.support.StubModelsConfig;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Keyword, vector and hybrid retrieval against a real pgvector table with Postgres full-text
 * search (deterministic bag-of-words embeddings, scripted chat model).
 */
@SpringBootTest(properties = { "spring.ai.model.chat=none", "spring.ai.model.embedding=none",
		"acme.rag.ingest-on-startup=false" })
@Import({ PgVectorContainerConfig.class, StubModelsConfig.class })
class HybridRetrievalIT {

	@Autowired
	RetrievalService retrieval;

	@Autowired
	IngestionService ingestion;

	@Autowired
	PolicyQaService qa;

	@Autowired
	StubChatModel model;

	@BeforeEach
	void ingest() {
		this.model.reset();
		this.ingestion.ingest("hybrid-it-security.md", Category.IT, """
				# Lost devices

				Report a lost or stolen zorblax laptop within one hour to the helpdesk on extension 4357.
				The helpdesk locks and wipes the device remotely.
				""".getBytes(), true);
		this.ingestion.ingest("hybrid-hr-leave.md", Category.HR, """
				# Zorblax parental leave

				Parental leave at the zorblax office is sixteen weeks at full pay for every parent.
				""".getBytes(), true);
	}

	@AfterEach
	void cleanUp() {
		this.ingestion.list()
			.stream()
			.filter(d -> d.source().startsWith("hybrid-"))
			.forEach(d -> this.ingestion.delete(d.id()));
	}

	@Test
	void keywordSearchFindsExactTermsAndRanksThem() {
		List<Document> hits = this.retrieval.keyword("Which extension is 4357?", null, 4);

		assertThat(hits).isNotEmpty();
		assertThat(hits.get(0).getMetadata()).containsEntry("source", "hybrid-it-security.md")
			.containsEntry(RetrievalService.KEYWORD_RANK, 1);
	}

	@Test
	void keywordSearchHonoursTheCategoryFilter() {
		assertThat(this.retrieval.keyword("zorblax", Category.HR, 4))
			.allSatisfy(d -> assertThat(d.getMetadata()).containsEntry("category", "HR"))
			.extracting(d -> d.getMetadata().get("source"))
			.containsExactly("hybrid-hr-leave.md");
	}

	@Test
	void aChunkSharingOneWordWithALongQuestionIsNotAKeywordHit() {
		// only "laptop" matches; the other terms of the question are not in the chunk
		assertThat(this.retrieval.keyword("quarterly revenue forecast spreadsheet macro laptop", null, 4))
			.noneSatisfy(d -> assertThat(d.getMetadata()).containsEntry("source", "hybrid-it-security.md"));
	}

	@Test
	void hybridResultsCarryTheRankOfEachRetriever() {
		List<Document> hits = this.retrieval.hybrid("lost zorblax laptop extension 4357", Category.IT, 4, 0.0);

		assertThat(hits).first().satisfies(d -> assertThat(d.getMetadata())
			.containsEntry("source", "hybrid-it-security.md")
			.containsKey(RetrievalService.VECTOR_RANK)
			.containsKey(RetrievalService.KEYWORD_RANK));
	}

	@Test
	void ragAnswerCitesChunksWithTheirRetrievalRanks() {
		this.model.reply("Call the helpdesk on extension 4357 within one hour [1].");

		var answer = this.qa.ask("zorblax laptop lost, which extension 4357?", Category.IT,
				new PolicyQaService.Settings(4, 0.0, Retrieval.HYBRID, false));

		assertThat(answer.citations()).first().satisfies(c -> {
			assertThat(c.source()).isEqualTo("hybrid-it-security.md");
			assertThat(c.cited()).isTrue();
			assertThat(c.keywordRank()).isEqualTo(1);
			assertThat(c.vectorRank()).isNotNull();
		});
		// the chunk reached the model as a numbered source
		assertThat(this.model.lastPrompt().getContents()).contains("[1] (hybrid-it-security.md)");
	}

	@Test
	void rerankingRunsAfterRetrievalAndCanDropEverything() {
		// the reranker judges no chunk relevant, so the model is told to answer "not found"
		this.model.reply("{\"scores\":[]}").reply(PolicyQaService.NOT_FOUND);

		var answer = this.qa.ask("zorblax salary of the chief executive", null,
				new PolicyQaService.Settings(4, 0.0, Retrieval.HYBRID, true));

		assertThat(answer.citations()).isEmpty();
		assertThat(answer.answer()).isEqualTo(PolicyQaService.NOT_FOUND);
		assertThat(this.model.prompts()).hasSize(2);
	}

	@Test
	void compareShowsEveryStrategySideBySide() {
		// a short query of exact terms: below the vector similarity threshold, but a keyword hit
		var comparison = this.qa.compare("zorblax extension 4357", null, false);

		assertThat(comparison.keyword()).first().satisfies(c -> assertThat(c.source()).isEqualTo("hybrid-it-security.md"));
		assertThat(comparison.hybrid()).extracting(PolicyQaService.Citation::source).contains("hybrid-it-security.md");
		assertThat(comparison.vector()).isNotNull();
		assertThat(comparison.reranked()).isNull();
		assertThat(this.model.prompts()).isEmpty();
	}

}

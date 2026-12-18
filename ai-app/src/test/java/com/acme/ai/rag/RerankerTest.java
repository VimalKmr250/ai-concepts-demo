package com.acme.ai.rag;

import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import org.springframework.ai.document.Document;
import org.springframework.ai.rag.Query;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

import com.acme.ai.support.StubChatModel;
import com.acme.ai.support.TestFixtures;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.header;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.jsonPath;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

class RerankerTest {

	private final List<Document> candidates = List.of(
			Document.builder().id("1").text("Laptops are replaced every four years.").metadata(Map.of("source", "it.md")).build(),
			Document.builder().id("2").text("Report a lost laptop within one hour on ext. 4357.").metadata(Map.of("source", "it.md")).build(),
			Document.builder().id("3").text("Parental leave is sixteen weeks.").metadata(Map.of("source", "leave.md")).build());

	@Test
	void llmRerankerReordersByScoreAndDropsIrrelevantChunks() {
		StubChatModel model = new StubChatModel()
			.reply("{\"scores\":[{\"passage\":1,\"score\":4},{\"passage\":2,\"score\":10},{\"passage\":3,\"score\":0}]}");
		LlmReranker reranker = new LlmReranker(TestFixtures.aiClients(model), 3);

		List<Document> result = reranker.rerank("I lost my laptop, what now?", this.candidates, 4);

		assertThat(result).extracting(Document::getId).containsExactly("2", "1");
		assertThat(result.get(0).getMetadata()).containsEntry(Reranker.RERANK_SCORE, 10.0);
		// the judge saw the question and every numbered passage
		String prompt = model.lastPrompt().getUserMessage().getText();
		assertThat(prompt).contains("I lost my laptop, what now?", "[1] Laptops", "[3] Parental leave");
	}

	@Test
	void llmRerankerTreatsMissingScoresAsIrrelevantAndHonoursTopN() {
		StubChatModel model = new StubChatModel()
			.reply("{\"scores\":[{\"passage\":1,\"score\":7},{\"passage\":2,\"score\":9}]}");
		LlmReranker reranker = new LlmReranker(TestFixtures.aiClients(model), 3);

		assertThat(reranker.rerank("q", this.candidates, 1)).extracting(Document::getId).containsExactly("2");
	}

	@Test
	void postProcessorSkipsTheModelWhenNothingWasRetrieved() {
		StubChatModel model = new StubChatModel();
		LlmReranker reranker = new LlmReranker(TestFixtures.aiClients(model), 3);

		assertThat(reranker.asPostProcessor(4).process(new Query("q"), List.of())).isEmpty();
		assertThat(model.prompts()).isEmpty();
	}

	@Test
	void apiRerankerSpeaksTheCohereCompatibleProtocol() {
		RestClient.Builder builder = RestClient.builder();
		MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
		server.expect(requestTo("http://reranker/v1/rerank"))
			.andExpect(method(HttpMethod.POST))
			.andExpect(header("Authorization", "Bearer secret"))
			.andExpect(jsonPath("$.model").value("bge-reranker-v2-m3"))
			.andExpect(jsonPath("$.query").value("lost laptop"))
			.andExpect(jsonPath("$.documents.length()").value(3))
			.andExpect(jsonPath("$.top_n").value(2))
			.andRespond(withSuccess("""
					{"results":[{"index":1,"relevance_score":0.97},{"index":0,"relevance_score":0.31}]}""",
					MediaType.APPLICATION_JSON));
		ApiReranker reranker = new ApiReranker(builder, "http://reranker/v1/rerank", "bge-reranker-v2-m3", "secret");

		List<Document> result = reranker.rerank("lost laptop", this.candidates, 2);

		assertThat(result).extracting(Document::getId).containsExactly("2", "1");
		assertThat(result.get(0).getMetadata()).containsEntry(Reranker.RERANK_SCORE, 0.97);
		server.verify();
	}

}

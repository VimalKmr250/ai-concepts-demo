package com.acme.ai.memory;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;

import com.acme.ai.support.PgVectorContainerConfig;
import com.acme.ai.support.StubChatModel;
import com.acme.ai.support.StubModelsConfig;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Long-term memory across conversations, with a scripted model (one reply, then one
 * extraction per turn) and a real pgvector table.
 */
@SpringBootTest(properties = { "spring.ai.model.chat=none", "spring.ai.model.embedding=none",
		"acme.rag.ingest-on-startup=false" })
@Import({ PgVectorContainerConfig.class, StubModelsConfig.class })
class LongTermMemoryIT {

	private static final String CUSTOMER = "it-priya";

	@Autowired
	MemoryAssistantService assistant;

	@Autowired
	LongTermMemoryStore store;

	@Autowired
	StubChatModel model;

	@BeforeEach
	void reset() {
		this.model.reset();
		this.store.forgetAll(CUSTOMER);
		this.store.forgetAll("it-someone-else");
	}

	@Test
	void factsLearnedInOneConversationAreRecalledInTheNext() {
		this.model.reply("Hi Priya! Sorry about the Wi-Fi drops.")
			.reply("""
					{"remember":[{"text":"Customer's name is Priya","kind":"profile"},
					             {"text":"Customer has Wi-Fi dropping every evening on the Pro home broadband plan","kind":"issue"}],
					 "forget":[]}""");

		var first = this.assistant.reply(CUSTOMER, "conv-1", "Hi, I'm Priya. On Pro, my Wi-Fi drops every evening.");

		assertThat(first.recalled()).isEmpty();
		assertThat(first.changes()).extracting(LongTermMemoryStore.Change::action).containsExactly("added", "added");
		assertThat(this.store.list(CUSTOMER)).hasSize(2);

		// a brand-new conversation: no chat history, but the facts come back from long-term memory
		this.model.reply("Is the Wi-Fi still dropping in the evenings, Priya?").reply("{\"remember\":[],\"forget\":[]}");
		var second = this.assistant.reply(CUSTOMER, "conv-2", "Hello again. My Wi-Fi is still dropping every evening on the Pro home broadband plan.");

		assertThat(second.recalled()).isNotEmpty();
		String system = this.model.prompts().get(2).getSystemMessage().getText();
		assertThat(system).contains("What you remember about this customer").contains("Pro home broadband plan");
	}

	@Test
	void profileFactsAreRecalledEvenWhenTheMessageIsAboutSomethingElse() {
		this.store.remember(CUSTOMER, "Customer's name is Priya", "profile", "conv-1");
		this.store.remember(CUSTOMER, "Customer prefers email over phone", "preference", "conv-1");

		assertThat(this.store.recall(CUSTOMER, "Any update?")).extracting(LongTermMemoryStore.Memory::text)
			.containsExactly("Customer's name is Priya");
	}

	@Test
	void aFactTheModelSaysChangedReplacesTheOldOne() {
		this.store.remember(CUSTOMER, "Customer is on the Pro plan", "profile", "conv-1");
		this.model.reply("Congratulations on the upgrade!")
			.reply("""
					{"remember":[{"text":"Customer upgraded to Ultra","kind":"profile","replaces":"Customer is on the Pro plan"}],
					 "forget":[]}""");

		var reply = this.assistant.reply(CUSTOMER, "conv-2", "I upgraded to Ultra yesterday.");

		assertThat(reply.changes()).singleElement().satisfies(c -> {
			assertThat(c.action()).isEqualTo("updated");
			assertThat(c.previous()).isEqualTo("Customer is on the Pro plan");
		});
		assertThat(this.store.list(CUSTOMER)).extracting(LongTermMemoryStore.Memory::text)
			.containsExactly("Customer upgraded to Ultra");
	}

	@Test
	void aReplacedFactIsRemovedEvenWhenTheNewOneIsAlreadyKnown() {
		this.store.remember(CUSTOMER, "Customer is on the Ultra plan", "profile", "conv-1");
		this.store.remember(CUSTOMER, "Customer is on the Pro plan", "profile", "conv-2");

		var change = this.store.remember(CUSTOMER, "Customer is on the Ultra plan", "profile", "conv-3",
				"Customer is on the Pro plan");

		assertThat(change.action()).isEqualTo("updated");
		assertThat(change.previous()).isEqualTo("Customer is on the Pro plan");
		assertThat(this.store.list(CUSTOMER)).extracting(LongTermMemoryStore.Memory::text)
			.containsExactly("Customer is on the Ultra plan");
	}

	@Test
	void aNearIdenticalRewordingReplacesTheOldOne() {
		this.store.remember(CUSTOMER, "Customer is on the Pro home broadband plan since 2024", "profile", "conv-1");

		var change = this.store.remember(CUSTOMER, "Customer is on the Pro home broadband plan since 2024 already",
				"profile", "conv-2");

		assertThat(change.action()).isEqualTo("updated");
		assertThat(this.store.list(CUSTOMER)).hasSize(1);
	}

	@Test
	void aSimilarButDifferentFactIsAdded() {
		this.store.remember(CUSTOMER, "Customer owns an iPhone and a Windows laptop at home", "profile", "conv-1");

		var change = this.store.remember(CUSTOMER, "Customer owns a Pixel and a Windows laptop at work", "profile", "conv-2");

		assertThat(change.action()).isEqualTo("added");
		assertThat(this.store.list(CUSTOMER)).hasSize(2);
	}

	@Test
	void cardNumbersAreMaskedBeforeTheyAreStored() {
		this.store.remember(CUSTOMER, "Customer pays with card 4111 1111 1111 1111", "profile", "conv-1");

		assertThat(this.store.list(CUSTOMER)).singleElement()
			.satisfies(m -> assertThat(m.text()).doesNotContain("4111 1111 1111 1111"));
	}

	@Test
	void memoriesNeverLeakToAnotherCustomer() {
		this.store.remember(CUSTOMER, "Customer's name is Priya", "profile", "conv-1");

		assertThat(this.store.recall("it-someone-else", "What is the customer's name?")).isEmpty();
		assertThat(this.store.list("it-someone-else")).isEmpty();
	}

	@Test
	void theCustomerCanAskToForgetSomething() {
		this.store.remember(CUSTOMER, "Customer prefers phone calls in the evening", "preference", "conv-1");
		this.model.reply("Done, I won't call you in the evening.")
			.reply("{\"remember\":[],\"forget\":[\"Customer prefers phone calls in the evening\"]}");

		var reply = this.assistant.reply(CUSTOMER, "conv-3", "Please forget that I prefer evening phone calls.");

		assertThat(reply.changes()).extracting(LongTermMemoryStore.Change::action).containsExactly("forgotten");
		assertThat(this.store.list(CUSTOMER)).isEmpty();
	}

}

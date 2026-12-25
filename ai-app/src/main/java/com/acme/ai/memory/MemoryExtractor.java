package com.acme.ai.memory;

import java.util.List;

import com.fasterxml.jackson.annotation.JsonPropertyDescription;

import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.prompt.ChatOptions;

import com.acme.ai.config.AiClients;
import com.acme.ai.memory.LongTermMemoryStore.Memory;

/**
 * Decides what from one conversation turn is worth remembering for later conversations, with
 * structured output. Done by the model because "worth remembering" is a judgment call: the
 * customer's plan and devices are; "thanks!" and the assistant's own suggestions are not.
 */
public class MemoryExtractor {

	private static final String SYSTEM = """
			You maintain the long-term memory of a customer-support assistant for Acme Connect (home broadband).
			From the customer's latest message, extract durable facts worth remembering in FUTURE conversations:
			name, plan, devices, household or work situation, preferences (contact channel, language, times),
			and ongoing problems. Write each as one short statement starting with "Customer", e.g.
			"Customer's name is Priya", "Customer is on the Pro plan", "Customer prefers email over phone".
			Do not extract greetings, thanks, questions, or anything only the assistant said.
			Never extract payment card numbers, passwords or other secrets.
			If the customer corrects or changes a known fact, extract the new fact and copy the known fact it
			replaces, word for word, into "replaces". Leave "replaces" empty for a new fact.
			If the customer asks you to forget something, put a short description of it in "forget".
			Already known (do not repeat unless it changed):
			%s""";

	private final ChatClient chatClient;

	public MemoryExtractor(AiClients aiClients) {
		this.chatClient = aiClients.forFeature("memory-extract")
			.defaultOptions(ChatOptions.builder().temperature(0.0))
			.build();
	}

	public Extraction extract(String customerMessage, List<Memory> known) {
		String knownList = known.isEmpty() ? "(nothing yet)"
				: String.join("\n", known.stream().map(m -> "- " + m.text()).toList());
		Extraction result = this.chatClient.prompt()
			.system(SYSTEM.formatted(knownList))
			.user("Customer's latest message: " + customerMessage)
			.call()
			.entity(Extraction.class, spec -> spec.useProviderStructuredOutput());
		return result == null ? new Extraction(List.of(), List.of())
				: new Extraction(result.remember() == null ? List.of() : result.remember(),
						result.forget() == null ? List.of() : result.forget());
	}

	public record Extraction(@JsonPropertyDescription("New or changed facts about the customer") List<Fact> remember,
			@JsonPropertyDescription("Things the customer asked to be forgotten") List<String> forget) {
	}

	public record Fact(@JsonPropertyDescription("One short statement starting with 'Customer'") String text,
			@JsonPropertyDescription("profile, preference or issue") String kind,
			@JsonPropertyDescription("The known fact this one replaces, copied exactly; empty if new") String replaces) {
	}

}

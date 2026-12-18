package com.acme.ai.memory;

import java.util.ArrayList;
import java.util.List;
import java.util.stream.Collectors;

import org.springframework.ai.chat.client.ChatClientRequest;
import org.springframework.ai.chat.client.ChatClientResponse;
import org.springframework.ai.chat.client.advisor.api.CallAdvisor;
import org.springframework.ai.chat.client.advisor.api.CallAdvisorChain;
import org.springframework.ai.chat.messages.SystemMessage;

import com.acme.ai.memory.LongTermMemoryStore.Change;
import com.acme.ai.memory.LongTermMemoryStore.Memory;

/**
 * Long-term memory as an advisor, next to {@code MessageChatMemoryAdvisor}'s short-term memory.
 * <ul>
 * <li><b>Recall</b> (before the call): the customer's profile facts plus the memories related
 * to the new message, added to the system prompt.</li>
 * <li><b>Write</b> (after the call): let {@link MemoryExtractor} pick durable facts from the
 * customer's message and store them, replacing outdated ones.</li>
 * </ul>
 * Short-term memory is the conversation so far and ends with it; long-term memory is what
 * the assistant knows about the customer and carries into every new conversation.
 */
public class LongTermMemoryAdvisor implements CallAdvisor {

	public static final String CUSTOMER_ID = "acme.memory.customerId";

	public static final String CONVERSATION_ID = "acme.memory.conversationId";

	/** Response context: the memories recalled for this turn. */
	public static final String CTX_RECALLED = "acme.memory.recalled";

	/** Response context: what this turn added, updated or forgot. */
	public static final String CTX_CHANGES = "acme.memory.changes";

	private final LongTermMemoryStore store;

	private final MemoryExtractor extractor;

	public LongTermMemoryAdvisor(LongTermMemoryStore store, MemoryExtractor extractor) {
		this.store = store;
		this.extractor = extractor;
	}

	@Override
	public ChatClientResponse adviseCall(ChatClientRequest request, CallAdvisorChain chain) {
		if (!(request.context().get(CUSTOMER_ID) instanceof String customerId)) {
			return chain.nextCall(request);
		}
		String message = request.prompt().getUserMessage().getText();
		List<Memory> recalled = this.store.recall(customerId, message);

		ChatClientRequest augmented = recalled.isEmpty() ? request
				: request.mutate().prompt(request.prompt().augmentSystemMessage(system -> new SystemMessage(
						(system.getText() == null ? "" : system.getText()) + """

								What you remember about this customer from earlier conversations (may be outdated; \
								the customer's own words in this conversation win):
								""" + recalled.stream().map(m -> "- " + m.text()).collect(Collectors.joining("\n")))))
					.build();

		ChatClientResponse response = chain.nextCall(augmented);

		String conversationId = String.valueOf(request.context().get(CONVERSATION_ID));
		MemoryExtractor.Extraction extraction = this.extractor.extract(message, recalled);
		List<Change> changes = new ArrayList<>();
		extraction.forget().forEach(f -> this.store.forget(customerId, f).ifPresent(changes::add));
		extraction.remember()
			.stream()
			.filter(f -> f.text() != null && !f.text().isBlank())
			.map(f -> this.store.remember(customerId, f.text(), f.kind(), conversationId, f.replaces()))
			// the model often restates known facts; only report what actually changed
			.filter(c -> !"unchanged".equals(c.action()))
			.forEach(changes::add);

		return response.mutate().context(CTX_RECALLED, recalled).context(CTX_CHANGES, changes).build();
	}

	@Override
	public String getName() {
		return "LongTermMemoryAdvisor";
	}

	@Override
	public int getOrder() {
		return 0;
	}

}

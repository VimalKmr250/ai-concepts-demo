package com.acme.ai.memory;

import java.util.List;

import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.client.ChatClientResponse;
import org.springframework.ai.chat.client.advisor.MessageChatMemoryAdvisor;
import org.springframework.ai.chat.memory.ChatMemory;
import org.springframework.stereotype.Service;

import com.acme.ai.chat.SupportChatService;
import com.acme.ai.config.AiClients;
import com.acme.ai.memory.LongTermMemoryStore.Change;
import com.acme.ai.memory.LongTermMemoryStore.Memory;

/**
 * Demo 14 - the demo 1 support assistant ("Ava") with long-term memory: start a new
 * conversation and she still knows the customer's name, plan and open problem.
 */
@Service
public class MemoryAssistantService {

	private final ChatClient chatClient;

	public MemoryAssistantService(AiClients aiClients, ChatMemory chatMemory, LongTermMemoryStore store) {
		this.chatClient = aiClients.forFeature("memory-chat")
			.defaultSystem(SupportChatService.SYSTEM_PROMPT)
			.defaultAdvisors(MessageChatMemoryAdvisor.builder(chatMemory).build(),
					new LongTermMemoryAdvisor(store, new MemoryExtractor(aiClients)))
			.build();
	}

	@SuppressWarnings("unchecked")
	public Reply reply(String customerId, String conversationId, String message) {
		ChatClientResponse response = this.chatClient.prompt()
			.user(message)
			.advisors(a -> a.param(ChatMemory.CONVERSATION_ID, conversationId)
				.param(LongTermMemoryAdvisor.CUSTOMER_ID, customerId)
				.param(LongTermMemoryAdvisor.CONVERSATION_ID, conversationId))
			.call()
			.chatClientResponse();
		String answer = response.chatResponse() != null && response.chatResponse().getResult() != null
				? response.chatResponse().getResult().getOutput().getText() : "";
		return new Reply(answer, (List<Memory>) response.context().getOrDefault(LongTermMemoryAdvisor.CTX_RECALLED, List.of()),
				(List<Change>) response.context().getOrDefault(LongTermMemoryAdvisor.CTX_CHANGES, List.of()));
	}

	/**
	 * @param recalled memories from earlier conversations that were given to the model
	 * @param changes what this turn added to, updated in or removed from long-term memory
	 */
	public record Reply(String reply, List<Memory> recalled, List<Change> changes) {
	}

}

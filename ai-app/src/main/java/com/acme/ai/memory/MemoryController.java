package com.acme.ai.memory;

import java.util.List;
import java.util.Map;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import com.acme.ai.config.ApiExceptionHandler.NotFoundException;
import com.acme.ai.memory.LongTermMemoryStore.Memory;
import com.acme.ai.memory.MemoryAssistantService.Reply;

@RestController
@RequestMapping("/api/memory")
public class MemoryController {

	private final MemoryAssistantService assistant;

	private final LongTermMemoryStore store;

	public MemoryController(MemoryAssistantService assistant, LongTermMemoryStore store) {
		this.assistant = assistant;
		this.store = store;
	}

	@PostMapping("/chat")
	public Reply chat(@Valid @RequestBody MemoryChatRequest request) {
		return this.assistant.reply(request.customerId(), request.conversationId(), request.message());
	}

	/** Everything the assistant remembers about the customer (transparency). */
	@GetMapping("/{customerId}")
	public List<Memory> memories(@PathVariable String customerId) {
		return this.store.list(customerId);
	}

	@DeleteMapping("/{customerId}/{id}")
	@ResponseStatus(HttpStatus.NO_CONTENT)
	public void delete(@PathVariable String customerId, @PathVariable String id) {
		if (!this.store.delete(customerId, id)) {
			throw new NotFoundException("No memory " + id + " for customer " + customerId);
		}
	}

	/** Right to be forgotten. */
	@DeleteMapping("/{customerId}")
	public Map<String, Integer> forgetAll(@PathVariable String customerId) {
		return Map.of("deleted", this.store.forgetAll(customerId));
	}

	public record MemoryChatRequest(@NotBlank @Size(max = 40) @Pattern(regexp = "[A-Za-z0-9-]+") String customerId,
			@NotBlank @Size(max = 36) String conversationId, @NotBlank @Size(max = 4000) String message) {
	}

}

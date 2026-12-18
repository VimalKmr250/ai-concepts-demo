package com.acme.ai.config;

import java.net.ConnectException;
import java.net.URI;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.servlet.mvc.method.annotation.ResponseEntityExceptionHandler;

import com.acme.ai.gateway.BudgetExceededException;
import com.acme.ai.gateway.ModelGateway.AllTiersFailedException;
import com.acme.ai.guardrails.GuardrailViolationException;

/**
 * Maps failures to RFC 9457 problem details. LLM connectivity problems get an actionable hint,
 * because "LM Studio isn't running / model not loaded" is the most common local-dev failure.
 */
@RestControllerAdvice
public class ApiExceptionHandler extends ResponseEntityExceptionHandler {

	private static final Logger log = LoggerFactory.getLogger(ApiExceptionHandler.class);

	private final String llmBaseUrl;

	private final String chatModel;

	public ApiExceptionHandler(@Value("${spring.ai.openai.base-url:}") String llmBaseUrl,
			@Value("${spring.ai.openai.chat.model:}") String chatModel) {
		this.llmBaseUrl = llmBaseUrl;
		this.chatModel = chatModel;
	}

	@ExceptionHandler(GuardrailViolationException.class)
	ProblemDetail guardrail(GuardrailViolationException ex) {
		ProblemDetail problem = ProblemDetail.forStatusAndDetail(HttpStatus.BAD_REQUEST, ex.getMessage());
		problem.setType(URI.create("https://acme.example/problems/guardrail-violation"));
		problem.setTitle("Blocked by guardrail");
		problem.setProperty("guard", ex.getGuard());
		problem.setProperty("rule", ex.getRule());
		return problem;
	}

	/** Over budget: 429 with Retry-After, so well-behaved clients wait for the daily reset. */
	@ExceptionHandler(BudgetExceededException.class)
	ResponseEntity<ProblemDetail> overBudget(BudgetExceededException ex) {
		ProblemDetail problem = ProblemDetail.forStatusAndDetail(HttpStatus.TOO_MANY_REQUESTS, ex.getMessage());
		problem.setType(URI.create("https://acme.example/problems/token-budget-exceeded"));
		problem.setTitle("Token budget exceeded");
		problem.setProperty("team", ex.getTeam());
		problem.setProperty("budget", ex.getBudget());
		problem.setProperty("used", ex.getUsed());
		problem.setProperty("resetsAt", ex.getResetsAt().toString());
		long seconds = Math.max(1, java.time.Duration.between(java.time.Instant.now(), ex.getResetsAt()).toSeconds());
		return ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS)
			.header(HttpHeaders.RETRY_AFTER, String.valueOf(seconds))
			.body(problem);
	}

	@ExceptionHandler(AllTiersFailedException.class)
	ProblemDetail allTiersFailed(AllTiersFailedException ex) {
		ProblemDetail problem = ProblemDetail.forStatusAndDetail(HttpStatus.SERVICE_UNAVAILABLE, ex.getMessage());
		problem.setTitle("No model available");
		problem.setProperty("attempts", ex.getAttempts());
		problem.setProperty("hint", "Every tier failed or its circuit is open. Check the LLM server, or end the simulated outage.");
		return problem;
	}

	@ExceptionHandler(IllegalArgumentException.class)
	ProblemDetail badRequest(IllegalArgumentException ex) {
		return ProblemDetail.forStatusAndDetail(HttpStatus.BAD_REQUEST, ex.getMessage());
	}

	@ExceptionHandler(NotFoundException.class)
	ProblemDetail notFound(NotFoundException ex) {
		return ProblemDetail.forStatusAndDetail(HttpStatus.NOT_FOUND, ex.getMessage());
	}

	@ExceptionHandler(ServiceUnavailableException.class)
	ProblemDetail unavailable(ServiceUnavailableException ex) {
		ProblemDetail problem = ProblemDetail.forStatusAndDetail(HttpStatus.SERVICE_UNAVAILABLE, ex.getMessage());
		problem.setProperty("hint", ex.getHint());
		return problem;
	}

	@ExceptionHandler(RuntimeException.class)
	ProblemDetail unexpected(RuntimeException ex) {
		Throwable guardrail = findCause(ex, GuardrailViolationException.class);
		if (guardrail != null) {
			return guardrail((GuardrailViolationException) guardrail);
		}
		Throwable overBudget = findCause(ex, BudgetExceededException.class);
		if (overBudget != null) {
			return overBudget((BudgetExceededException) overBudget).getBody();
		}
		if (isLlmConnectivityProblem(ex)) {
			log.warn("LLM call failed: {}", ex.toString());
			ProblemDetail problem = ProblemDetail.forStatusAndDetail(HttpStatus.BAD_GATEWAY,
					"The language model could not be reached or rejected the request: " + rootMessage(ex));
			problem.setTitle("LLM unavailable");
			problem.setProperty("hint", "Is the LLM server running at %s with model '%s' loaded?"
				.formatted(this.llmBaseUrl, this.chatModel));
			return problem;
		}
		log.error("Unhandled error", ex);
		return ProblemDetail.forStatusAndDetail(HttpStatus.INTERNAL_SERVER_ERROR, rootMessage(ex));
	}

	private static boolean isLlmConnectivityProblem(Throwable ex) {
		for (Throwable t = ex; t != null; t = t.getCause() == t ? null : t.getCause()) {
			// provider-neutral check: no compile-time dependency on the OpenAI SDK
			if (t instanceof ConnectException || t.getClass().getName().startsWith("com.openai.errors.")) {
				return true;
			}
		}
		return false;
	}

	private static Throwable findCause(Throwable ex, Class<? extends Throwable> type) {
		for (Throwable t = ex; t != null; t = t.getCause() == t ? null : t.getCause()) {
			if (type.isInstance(t)) {
				return t;
			}
		}
		return null;
	}

	private static String rootMessage(Throwable ex) {
		Throwable t = ex;
		while (t.getCause() != null && t.getCause() != t) {
			t = t.getCause();
		}
		return t.getMessage() != null ? t.getMessage() : t.getClass().getSimpleName();
	}

	public static class NotFoundException extends RuntimeException {

		public NotFoundException(String message) {
			super(message);
		}

	}

	public static class ServiceUnavailableException extends RuntimeException {

		private final String hint;

		public ServiceUnavailableException(String message, String hint, Throwable cause) {
			super(message, cause);
			this.hint = hint;
		}

		public String getHint() {
			return this.hint;
		}

	}

}

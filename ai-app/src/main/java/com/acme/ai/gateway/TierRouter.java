package com.acme.ai.gateway;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import com.fasterxml.jackson.annotation.JsonPropertyDescription;

import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.prompt.ChatOptions;

/**
 * Picks the model tier for a prompt. Sending everything to the strongest model is the
 * simplest setup and the most expensive one; most traffic (lookups, short answers, rewording)
 * is handled just as well by a small model at a fraction of the cost and latency.
 * <p>
 * Two strategies, chosen with {@code acme.gateway.router}:
 * <ul>
 * <li>{@code rules}: cheap heuristics on length, code and wording; no extra call, explainable.</li>
 * <li>{@code llm}: the fast model classifies the request (structured output). Better on unusual
 * wording, but every request pays one small call. Falls back to the rules on failure.</li>
 * </ul>
 */
public class TierRouter {

	static final int LONG_PROMPT_CHARS = 700;

	private static final Pattern ANALYSIS = Pattern.compile(
			"\\b(analy[sz]e|analysis|compare|comparison|trade-?offs?|pros and cons|evaluate|strateg(y|ic)|"
					+ "architecture|design a|step[- ]by[- ]step|explain why|root cause|recommend(ation)?s?|"
					+ "draft an? |write an? (report|proposal|plan|policy|memo|email))",
			Pattern.CASE_INSENSITIVE);

	private static final Pattern CODE = Pattern.compile("```|\\bpublic (class|static)|\\bdef \\w+\\(|;\\s*\\n|\\bSELECT\\b.+\\bFROM\\b",
			Pattern.CASE_INSENSITIVE | Pattern.DOTALL);

	private static final String LLM_SYSTEM = """
			You route requests to an AI model tier. Choose FAST for lookups, short factual answers, simple
			rewording, translation or classification. Choose STRONG for analysis, comparisons, planning,
			multi-step reasoning, code, or long documents. Reply with the tier and a reason of at most 12 words.""";

	private final String strategy;

	private final ChatClient routerClient;

	public TierRouter(String strategy, ChatClient routerClient) {
		this.strategy = strategy;
		this.routerClient = routerClient;
	}

	public Route route(String prompt) {
		if ("llm".equals(this.strategy) && this.routerClient != null) {
			try {
				LlmRoute r = this.routerClient.prompt()
					.system(LLM_SYSTEM)
					.user(prompt)
					.options(ChatOptions.builder().temperature(0.0))
					.call()
					.entity(LlmRoute.class, spec -> spec.useProviderStructuredOutput());
				if (r != null && r.tier() != null) {
					return new Route(r.tier(), "llm router: " + r.reason(), "llm");
				}
			}
			catch (RuntimeException ex) {
				Route fallback = rules(prompt);
				return new Route(fallback.tier(), fallback.reason() + " (llm router failed: " + ex.getMessage() + ")",
						"rules");
			}
		}
		return rules(prompt);
	}

	static Route rules(String prompt) {
		List<String> signals = new ArrayList<>();
		if (prompt.length() > LONG_PROMPT_CHARS) {
			signals.add("long prompt (" + prompt.length() + " chars)");
		}
		if (CODE.matcher(prompt).find()) {
			signals.add("contains code");
		}
		Matcher analysis = ANALYSIS.matcher(prompt);
		if (analysis.find()) {
			signals.add("asks for analysis (\"" + analysis.group().strip() + "\")");
		}
		long questions = prompt.chars().filter(c -> c == '?').count();
		if (questions >= 3) {
			signals.add(questions + " questions in one request");
		}
		return signals.isEmpty() ? new Route(ModelTier.FAST, "short, direct request", "rules")
				: new Route(ModelTier.STRONG, String.join("; ", signals), "rules");
	}

	/**
	 * @param strategy which router decided: rules, llm, or caller (tier chosen explicitly)
	 */
	public record Route(ModelTier tier, String reason, String strategy) {
	}

	public record LlmRoute(@JsonPropertyDescription("FAST or STRONG") ModelTier tier,
			@JsonPropertyDescription("Why, in at most 12 words") String reason) {
	}

}

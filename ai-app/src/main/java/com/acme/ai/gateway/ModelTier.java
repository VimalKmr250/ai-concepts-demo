package com.acme.ai.gateway;

/**
 * Model tiers behind the gateway. Real deployments often have three or more (a small local
 * model, a mid-size hosted one, a frontier model); two keep the demo readable.
 */
public enum ModelTier {

	/** Small, fast, cheap: lookups, short answers, rewording, classification. */
	FAST,

	/** Larger, slower, pricier: analysis, multi-step reasoning, long or code-heavy prompts. */
	STRONG;

	public ModelTier other() {
		return this == FAST ? STRONG : FAST;
	}

}

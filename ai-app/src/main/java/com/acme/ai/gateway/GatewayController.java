package com.acme.ai.gateway;

import java.time.Instant;
import java.util.List;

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
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import com.acme.ai.config.AcmeProperties;
import com.acme.ai.gateway.ModelGateway.Result;
import com.acme.ai.gateway.ModelGateway.TierStatus;
import com.acme.ai.gateway.TierRouter.Route;
import com.acme.ai.gateway.UsageLedger.UsageRow;

@RestController
@RequestMapping("/api/gateway")
public class GatewayController {

	private final ModelGateway gateway;

	private final UsageLedger ledger;

	private final AcmeProperties.Gateway config;

	public GatewayController(ModelGateway gateway, UsageLedger ledger, AcmeProperties properties) {
		this.gateway = gateway;
		this.ledger = ledger;
		this.config = properties.gateway();
	}

	/**
	 * @param tier FAST or STRONG to skip routing; null lets the router decide
	 */
	@PostMapping("/ask")
	public Result ask(@Valid @RequestBody GatewayRequest request) {
		return this.gateway.ask(request.team(), request.prompt(), request.tier());
	}

	/** The routing decision alone (with the rules router, no model call). */
	@PostMapping("/route")
	public Route route(@Valid @RequestBody GatewayRequest request) {
		return this.gateway.route(request.prompt());
	}

	@GetMapping("/status")
	public Status status() {
		var usage = this.ledger.today();
		List<String> teams = new java.util.ArrayList<>(this.config.budgets().keySet());
		usage.forEach(u -> {
			if (!teams.contains(u.team())) {
				teams.add(u.team());
			}
		});
		List<TeamBudget> budgets = teams.stream().sorted().map(team -> {
			var u = usage.stream().filter(x -> x.team().equals(team)).findFirst();
			return new TeamBudget(team, this.config.budgetFor(team), u.map(UsageLedger.TeamUsage::tokens).orElse(0L),
					u.map(UsageLedger.TeamUsage::requests).orElse(0L), u.map(UsageLedger.TeamUsage::fastRequests).orElse(0L),
					u.map(UsageLedger.TeamUsage::costUsd).orElse(java.math.BigDecimal.ZERO));
		}).toList();
		return new Status(this.gateway.routerStrategy(), this.gateway.tiers(), budgets, UsageLedger.nextReset());
	}

	@PostMapping("/tiers/{tier}/outage")
	@ResponseStatus(HttpStatus.NO_CONTENT)
	public void outage(@PathVariable ModelTier tier, @RequestParam boolean down) {
		this.gateway.simulateOutage(tier, down);
	}

	@GetMapping("/usage")
	public List<UsageRow> recent() {
		return this.ledger.recent(20);
	}

	@DeleteMapping("/usage")
	@ResponseStatus(HttpStatus.NO_CONTENT)
	public void resetUsage() {
		this.ledger.reset();
	}

	public record GatewayRequest(@NotBlank @Size(max = 40) @Pattern(regexp = "[a-z0-9-]+") String team,
			@NotBlank @Size(max = 8000) String prompt, ModelTier tier) {
	}

	public record Status(String router, List<TierStatus> tiers, List<TeamBudget> teams, Instant budgetsResetAt) {
	}

	public record TeamBudget(String team, long dailyTokens, long usedToday, long requests, long fastRequests,
			java.math.BigDecimal costUsd) {
	}

}

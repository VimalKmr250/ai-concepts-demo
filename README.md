# Acme AI Showcase — enterprise AI patterns with Spring Boot + Spring AI

A runnable sample of the AI patterns enterprises are adopting now. It's built on **Spring Boot 4.1**, **Spring AI 2.0** and **Java 25**.

- **One use case per demo.** Each feature is its own demo with a realistic use case at the fictional *Acme Corp*.
- **Ready to demo.** Every demo has seed data and one-click examples.
- **Local first.** Everything runs locally against **LM Studio**.
- **Config-only provider swap.** Switching to a hosted OpenAI-compatible provider changes configuration only, not code.

| # | Demo | Acme use case | What it shows |
|---|------|---------------|---------------|
| 1 | Chat & memory | Customer-support assistant that remembers the customer | `ChatClient`, `MessageChatMemoryAdvisor`, `JdbcChatMemoryRepository`, SSE token streaming |
| 2 | Guardrails | Public banking chat | PII redaction, prompt-injection blocking, topic and output guards as advisors, `SafeGuardAdvisor`, RFC 9457 errors |
| 3 | RAG with citations | HR & IT policy Q&A over the handbook (MD + PDF) | Tika ETL, `TokenTextSplitter`, pgvector, `RetrievalAugmentationAdvisor`, metadata filters, grounded "not found" answers, **hybrid search** (vector + Postgres full-text, reciprocal rank fusion), **reranking** (LLM or cross-encoder `/rerank` API) |
| 4 | Tools + human-in-the-loop | IT helpdesk agent | `@Tool`, Spring AI 2 `ToolCallingAdvisor`, approval gate for sensitive tools, audit log |
| 5 | Agent patterns | Copy pipeline, inbox triage, impact analysis, launch kit, code review | Chain, routing, parallelization (virtual threads), orchestrator-workers, evaluator-optimizer |
| 6 | Structured extraction | Accounts-payable invoices (text or **scanned image**), meeting notes | `entity()` with provider-native JSON schema, Bean Validation (`@TotalsMatch`), retry and human review, **multimodal** input to a vision model |
| 7 | MCP server + client | Acme Travel Desk (FX, time zones, holidays) | `@McpTool` / `@McpResource` / `@McpPrompt`, Streamable HTTP, MCP client tool discovery, works with Claude |
| 8 | Observability | AI operations dashboard | Micrometer `gen_ai.*` observations, OpenTelemetry → Grafana LGTM, tokens and latency per feature, traces |
| 9 | LLM evaluation | RAG quality gate in CI | Golden set, `RelevancyEvaluator`, `FactCheckingEvaluator`, JUnit gate (`-Pllm-eval`) |
| 10 | Text-to-SQL | Plain-English questions over the helpdesk database | Schema from Postgres comments, structured output, JSqlParser guard, read-only transaction, self-repair |
| 11 | Semantic caching | Reworded policy questions answered without a model call | Cache advisor, second pgvector table, measured similarity threshold, invalidation on ingest, hit-rate metrics |
| 12 | Multi-agent with A2A | Helpdesk agent delegates a hardware purchase to the procurement team's agent | A2A agent card, `message/send`, task states incl. `input-required`, artifacts, A2A Java SDK, approval-gated delegation |
| 13 | Model gateway | One entry point for every team's AI traffic | Routing to a fast or strong model tier (rules or LLM), fallback with a circuit breaker, per-team daily token budgets (HTTP 429), cost ledger and metrics |
| 14 | Long-term memory | Support assistant that remembers the customer across conversations | Recall into the system prompt, LLM fact extraction with updates (`replaces`), PII masking, per-customer pgvector store, view and forget (right to erasure) |

👉 **[DEMO.md](DEMO.md)** is the click-by-click demo script, with the result to expect for each demo.
📖 **[docs/CONCEPTS.md](docs/CONCEPTS.md)** explains each concept and what happens behind the scenes on a request. The same guide is in the demo UI at http://localhost:8080/concepts.html, and each demo page links to its section.

## Architecture

```mermaid
flowchart TB
  UI["Browser UI<br/>static HTML, no build"] -->|REST / SSE| APP
  APP["ai-app :8080<br/>Spring Boot 4 + Spring AI 2<br/>advisors · guardrails · RAG<br/>tools · agents · extraction<br/>text-to-SQL · cache<br/>gateway · memory<br/>MCP + A2A clients"]
  APP -->|chat + embeddings| LLM["LM Studio :1234<br/>or hosted LLM"]
  APP -->|JDBC| PG[("Postgres<br/>+ pgvector")]
  APP -->|OTLP| LGTM["otel-lgtm :3000<br/>Grafana"]
  APP -->|MCP| MCPS["mcp-server :8081<br/>Travel Desk"]
  APP -->|A2A| PA["procurement-agent :8082<br/>Procurement agent"]
  PA -->|chat| LLM
  MCPS ~~~ PA
  PG ~~~ LGTM
  CLAUDE["Claude Desktop<br/>Claude Code"] -->|MCP| MCPS
```

Postgres and Grafana LGTM are started automatically by Spring Boot's Docker Compose support ([ai-app/compose.yaml](ai-app/compose.yaml)) when ai-app starts. `mcp-server` and `procurement-agent` are separate apps on purpose: they stand for services owned by other teams.

## Prerequisites

| Requirement | Notes |
|---|---|
| **JDK 25** | Point `JAVA_HOME` at it. Maven is not needed because the Maven wrapper (`mvnw`) downloads it. |
| **Docker Desktop** | Runs Postgres/pgvector and Grafana LGTM, and Testcontainers in the tests. |
| **LM Studio** | Serves the models through its OpenAI-compatible server on `http://localhost:1234/v1`. |

Load a chat model and the embedding model in LM Studio. These were tested on an RTX 3050 with 4 GB of VRAM:

```bash
lms load qwen3-4b --context-length 16384
```

```bash
lms load text-embedding-nomic-embed-text-v1.5
```

Optional, for the newer demos: a vision model for image extraction (demo 6) and a small model for the gateway's fast tier (demo 13). Check the exact ids with `lms ls` and set `VISION_MODEL` / `GATEWAY_FAST_MODEL` if yours differ. Without them those two features fail or fall back; everything else works.

```bash
lms get qwen/qwen3-vl-4b
lms get qwen3-1.7b
```

Any tool-calling chat model works. Small models are noticeably weaker at multi-step tool use and judging, so expect occasional misses; [DEMO.md](DEMO.md) points them out.

> Qwen3 "hybrid" models think out loud by default. `acme.llm.system-prompt-suffix=/no_think` (the default) switches that off, and `ModelQuirksAdvisor` strips any `<think>` blocks. For the Qwen3-4B-Instruct-2507 build or other models, set `LLM_SYSTEM_PROMPT_SUFFIX=` (empty).

## Run it

1. Start the MCP server in its own terminal (port 8081):

   ```bash
   ./mvnw -pl mcp-server spring-boot:run
   ```

2. Start the procurement agent in its own terminal (port 8082), for demo 12:

   ```bash
   ./mvnw -pl procurement-agent spring-boot:run
   ```

3. Start the main app (port 8080). It also starts Postgres and Grafana in Docker and loads the sample handbook:

   ```bash
   ./mvnw -pl ai-app spring-boot:run
   ```

4. Open **http://localhost:8080** for the demo UI, and **http://localhost:3000/d/acme-ai-overview** for the Grafana dashboard (login admin/admin).

ai-app starts without the other two; only demos 7 and 12 need them.

On Windows PowerShell, use `.\mvnw.cmd` instead of `./mvnw`. The ready-made API calls for every demo are in [http/requests.http](http/requests.http), which runs in the IntelliJ or VS Code REST client.

## Switch to a hosted model (no code changes)

All feature code depends only on `ChatClient`, `ChatModel`, `EmbeddingModel` and `VectorStore`. The provider is configuration:

```bash
OPENAI_API_KEY=sk-... OPENAI_CHAT_MODEL=<model-id> ./mvnw -pl ai-app spring-boot:run -Dspring-boot.run.profiles=openai
```

- **[application-openai.yml](ai-app/src/main/resources/application-openai.yml)** sets the base URL, the key, the models (chat, vision, and the gateway's fast and strong tiers via `OPENAI_VISION_MODEL`, `OPENAI_FAST_MODEL`, `OPENAI_STRONG_MODEL`), and 1536-dimensional embeddings. It also turns off the local-model quirks.
- **Any OpenAI-compatible endpoint works** (Azure OpenAI, Groq, vLLM, Ollama's `/v1`, …). Set `OPENAI_BASE_URL`, or override `LLM_BASE_URL`, `LLM_API_KEY`, `CHAT_MODEL` and `EMBEDDING_MODEL` with the default profile.
- **Changing the embedding model changes the vector dimensions, so re-index once:** start once with `--spring.ai.vectorstore.pgvector.remove-existing-vector-store-table=true`, then call `POST /api/docs/samples?force=true` (the UI's "Reload sample handbook" button does the same). Drop the `semantic_cache` and `long_term_memory` tables too, and re-measure the cache threshold for the new model (see [CONCEPTS.md §11](docs/CONCEPTS.md#11-semantic-caching)).
- **procurement-agent** has the same `openai` profile.

## Tests

| Command | What runs | Needs |
|---|---|---|
| `./mvnw verify` | **Unit tests:** guardrails, PII, injection rules, `@TotalsMatch`, model-quirks advisor, the human-in-the-loop flow and agent workflows (with a scripted `StubChatModel`), the SQL guard, the cache advisor, rank fusion and the rerankers, gateway routing rules, image extraction, the A2A client against a stub agent, the MCP tools, and the procurement agent's tools and A2A protocol. **Integration tests:** Flyway seed, ingestion dedupe, category filters, PDF via Tika, JDBC chat memory, text-to-SQL on the seed data (including the read-only transaction) the semantic cache, hybrid retrieval, the model gateway (routing, fallback, circuit breaker, budgets) and long-term memory, on real pgvector with deterministic fake embeddings. | Docker |
| `./mvnw verify -Pllm-eval` | **RAG quality gate** ([RagQualityGateIT](ai-app/src/test/java/com/acme/ai/evaluation/RagQualityGateIT.java)) against the real models. It prints a scorecard and fails below `acme.evaluation.min-pass-rate`. | Docker + LM Studio |
| `./mvnw verify -Pllm-eval -Dacme.rag.top-k=1 -Dacme.rag.similarity-threshold=0.95` | The same gate with starved retrieval, to show it catching a regression. | Docker + LM Studio |

A 4B model is a noisy judge. The gate combines deterministic fact checks with LLM-as-judge, runs the judge at temperature 0, and normalizes its verdicts. Expect roughly 80–90% with qwen3-4b and higher with larger models.

## Project layout

```
pom.xml                         parent: Boot 4.1.1, Spring AI BOM 2.0.1, Java 25, llm-eval profile
mcp-server/                     Acme Travel Desk MCP server (Streamable HTTP, port 8081)
procurement-agent/              Acme procurement agent, reached over A2A (port 8082)
ai-app/
  compose.yaml                  Postgres+pgvector, grafana/otel-lgtm (started by Spring Boot)
  observability/                provisioned Grafana dashboard "Acme AI Overview"
  src/main/java/com/acme/ai/
    config/                     AiClients (per-feature ChatClient), ModelQuirksAdvisor, error handling, status
    chat/                       demo 1   guardrails/  demo 2   rag/          demo 3
    helpdesk/                   demo 4   agents/      demo 5   extraction/   demo 6
    mcp/                        demo 7   observability/ demo 8 evaluation/   demo 9
    analytics/                  demo 10  cache/       demo 11  a2a/          demo 12
    gateway/                    demo 13  memory/      demo 14
  src/main/resources/
    application.yml             local LM Studio defaults + acme.* demo knobs
    application-openai.yml      hosted provider profile
    db/migration/               Flyway: chat memory, KB registry, helpdesk schema + seed, schema comments, gateway usage
    demo/handbook/              fictional Acme handbook (5 Markdown files + 1 PDF)
    eval/rag-golden.json        golden question set for demo 9
    static/                     UI (index.html, app.js, styles.css, samples.json) + concepts.html guide
docs/CONCEPTS.md                concepts and behind-the-scenes walkthrough for every demo
http/requests.http              every demo as an HTTP request
DEMO.md                         demo script with expected results
```

## Tuning knobs (`acme.*` in application.yml)

| Property | Default | Purpose |
|---|---|---|
| `acme.llm.system-prompt-suffix` | `/no_think` | Appended to every system prompt (model quirk) |
| `acme.llm.strip-thinking` | `true` | Remove `<think>` blocks from answers |
| `acme.rag.top-k` / `similarity-threshold` | `4` / `0.55` | Retrieval breadth and strictness |
| `acme.rag.rewrite-query` | `false` | Extra LLM call to rewrite vague questions before searching |
| `acme.rag.retrieval` / `candidates` / `keyword-min-coverage` | `HYBRID` / `12` / `0.3` | `VECTOR`, `KEYWORD` or `HYBRID`; candidates per retriever before fusion; share of question terms a keyword hit must contain |
| `acme.rag.rerank.enabled` / `type` / `min-score` | `false` / `llm` / `3` | Rerank the fused candidates by default; `llm` (chat model as judge) or `api` (Cohere-compatible `/rerank` at `api-url` with `api-model`) |
| `acme.llm.vision-model` | `qwen/qwen3-vl-4b` | Model for image extraction (`VISION_MODEL`) |
| `acme.gateway.router` | `rules` | `rules` or `llm` (fast model classifies, rules as fallback) |
| `acme.gateway.fast` / `strong` | `qwen3-1.7b` / chat model | Model, max output tokens and prices per tier (`GATEWAY_FAST_MODEL`, `GATEWAY_STRONG_MODEL`) |
| `acme.gateway.budgets` / `default-daily-tokens` / `circuit-open-for` | marketing 3k, support 20k, engineering 60k / `20000` / `30s` | Daily token budget per team; how long a failed tier is skipped |
| `acme.memory.recall-top-k` / `recall-threshold` / `update-threshold` / `max-per-customer` | `5` / `0.5` / `0.9` / `50` | Long-term memory recall and update behaviour |
| `acme.guardrails.llm-injection-classifier` | `false` | Add an LLM classifier behind the injection heuristics |
| `acme.guardrails.allowed-topics` / `denylist` | banking topics / … | Topic guard keywords and denylisted terms |
| `acme.extraction.max-retries` | `2` | Validation-feedback retries before flagging for review |
| `acme.agents.evaluator-max-rounds` | `3` | Evaluator-optimizer loop limit |
| `acme.evaluation.min-pass-rate` | `0.8` | RAG quality-gate threshold |
| `acme.sql.allowed-tables` / `max-rows` / `timeout-seconds` | `employee, asset, ticket` / `200` / `3` | What text-to-SQL may read, and how much and how long |
| `acme.cache.enabled` / `similarity-threshold` / `ttl` | `true` / `0.95` / `24h` | Semantic cache for the RAG demo; the threshold was measured for nomic-embed-text |
| `acme.a2a.procurement-url` | `http://localhost:8082` | Where to find the procurement agent's card |

## Use the MCP server from Claude

The Travel Desk server is a normal MCP server, so any MCP client can use it:

```bash
claude mcp add --transport http acme-travel-desk http://localhost:8081/mcp
```

For Claude Desktop, add it through the `mcp-remote` bridge in `claude_desktop_config.json`:

```json
{ "mcpServers": { "acme-travel-desk": { "command": "npx", "args": ["mcp-remote", "http://localhost:8081/mcp"] } } }
```

## Troubleshooting

| Symptom | Fix |
|---|---|
| HTTP 502 "LLM unavailable" | LM Studio's server is not running, or the model in `CHAT_MODEL` isn't loaded (`lms ps`). |
| HTTP 503 in the MCP demo | Start `mcp-server` on port 8081. |
| HTTP 503 in the A2A demo | Start `procurement-agent` on port 8082. |
| Purchase requests are refused for budget | Budgets live in memory and the demo uses them up. Restart `procurement-agent` to reset them. |
| JVM crashes with "insufficient memory" (`hs_err_pid*.log`) | When the model doesn't fit in VRAM, LM Studio keeps it in RAM. Give the apps smaller heaps, e.g. `-Dspring-boot.run.jvmArguments=-Xmx512m`, and stop `mcp-server` when you don't need it. |
| App fails at startup on Docker | Start Docker Desktop. The Compose services need about 2 GB of images on first run. |
| RAG says "not found" for everything | The handbook isn't ingested yet (the embedding model was down at startup). Click "Reload sample handbook". |
| HTTP 429 from the gateway | The team used its daily token budget. Wait for midnight UTC (`Retry-After`), or click "Reset usage" on the gateway page (`DELETE /api/gateway/usage`). |
| Gateway answers always come from the strong tier | The fast model isn't loaded, so every call falls back. Load it (`lms ps`) or set `GATEWAY_FAST_MODEL`. |
| Image extraction fails with a model error | No vision model is loaded. Load one and set `VISION_MODEL` to its id. |
| Slow answers | It's a local 4B model. The parallel and orchestrator demos benefit from LM Studio's parallel slots (`lms ps` shows PARALLEL). |

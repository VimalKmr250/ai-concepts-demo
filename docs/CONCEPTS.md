# What happens behind each demo

This guide covers every topic in the Acme AI Showcase: the concept, why enterprises care, and the exact path a request takes through the code. Section 0 describes the plumbing that every demo shares, so read it first.

> The same guide, with drawn diagrams, is part of the demo UI: open http://localhost:8080/concepts.html (or **Concepts guide** in the sidebar). Each demo page links to its section.

**Contents:**
0. [The common chassis](#0-the-common-chassis-chatclient-and-advisors)
1. [Chat memory & streaming](#1-chat-with-persistent-memory-and-streaming)
2. [Guardrails](#2-guardrails)
3. [RAG with citations](#3-rag-with-citations)
4. [Tools + human approval](#4-tool-calling-with-human-in-the-loop)
5. [Agent patterns](#5-agentic-workflow-patterns)
6. [Structured extraction](#6-structured-extraction)
7. [MCP](#7-model-context-protocol)
8. [Observability](#8-observability)
9. [LLM evaluation](#9-llm-evaluation-as-a-quality-gate)
10. [Text-to-SQL](#10-text-to-sql)
11. [Semantic caching](#11-semantic-caching)
12. [Multi-agent with A2A](#12-multi-agent-systems-with-a2a)
13. [Model gateway](#13-model-gateway-routing-fallback-and-budgets)
14. [Long-term memory](#14-long-term-memory)

---

## 0. The common chassis: ChatClient and advisors

*Shared by all fourteen demos.*

### The idea

Spring AI gives you provider-neutral building blocks:
- `ChatModel` sends one request to an LLM.
- `EmbeddingModel` turns text into vectors.
- `VectorStore` stores and searches those vectors.

On top sits `ChatClient`, a fluent API that pushes every request through an ordered chain of **advisors**. An advisor works like a servlet filter or AOP around-advice: it sees the request on the way in and the response on the way out, and it can change either, answer on its own without calling the model, or call the rest of the chain several times.

Almost every enterprise concern in this project is an advisor: memory, guardrails, retrieval, tool execution, metrics and model quirks. Feature code stays short because each concern sits in its own layer.

```mermaid
flowchart TB
  subgraph IN["request in · lower order runs first"]
    direction LR
    C["Controller"] --> M["Metrics<br/>HIGHEST"] --> G["Guardrails<br/>+100…+130"] --> MEM["Memory<br/>+200"]
  end
  subgraph DEEP["closer to the model"]
    direction LR
    O["Output guard<br/>+250"] --> T["Tool calling<br/>+300"] --> Q["Model quirks<br/>LOWEST−100"] --> LLM[("ChatModel<br/>:1234/v1")]
    LLM -. "tool_calls: run tools,<br/>call again" .-> T
  end
  IN --> DEEP
```

Advisors are ordered by `getOrder()`; lower runs first on the way in, and the response returns through them in reverse. Metrics and model quirks wrap every demo and come from `AiClients.forFeature()`. The others are added per demo: guardrails and the output guard in demo 2, memory in demos 1 and 2, tool calling in demos 4 and 7, and `RetrievalAugmentationAdvisor` (order 0) in demo 3.

### Behind the scenes

1. Each demo asks `AiClients.forFeature("rag")` for its own `ChatClient.Builder`. It comes preloaded with `FeatureMetricsAdvisor` (outermost, for metrics and spans per feature) and `ModelQuirksAdvisor` (innermost, closest to the model).
2. The demo adds its system prompt and its own advisors, such as memory, guardrails or RAG.
3. On `.call()`, ChatClient builds a `Prompt` (system message, history, user message), merges the options (model name, temperature, tool definitions), sorts the advisors and auto-registers Spring AI 2's `ToolCallingAdvisor` at order +300. A final `ChatModelCallAdvisor` at the bottom of the chain makes the actual model call.
4. `OpenAiChatModel` turns the prompt into an OpenAI Chat Completions request and sends it with the official `openai-java` SDK to `{base-url}/chat/completions`. By default the base URL is LM Studio at `http://localhost:1234/v1`.
5. Each advisor can write into a **context map** that travels with the request and is copied onto the response. That's how the UI later shows "what the LLM saw", which chunks were retrieved, and which guard answered.

### Why switching providers is config-only

LM Studio implements the same HTTP protocol as OpenAI. Nothing in the feature code imports a provider class, so moving to a hosted model only changes `base-url`, `api-key` and the model names (the `openai` profile). The same holds for Azure OpenAI, Groq, vLLM, or Ollama's `/v1` endpoint.

`ModelQuirksAdvisor` handles one local-model problem. Qwen3 "hybrid" models reason out loud by default. The advisor appends Qwen's `/no_think` switch to every system prompt and strips any `<think>…</think>` block from the answer, including blocks that arrive across streamed chunks. LM Studio already moves reasoning into a separate `reasoning_content` field, so the stripping is a safety net. The `openai` profile turns both off.

**In the code:** `config/AiClients.java`, `config/ModelQuirksAdvisor.java`, `observability/FeatureMetricsAdvisor.java`, `application.yml`, `application-openai.yml`

---

## 1. Chat with persistent memory and streaming

*Use case: Acme Connect's support assistant remembers the customer, even after the server restarts.*

### The idea

LLM APIs are **stateless**. Every request stands alone, and the model remembers nothing between calls. "Memory" means the application sends the earlier conversation again with each new message. You decide what to send: the last N messages (a window), a running summary, or facts retrieved from a long-term store. Keeping that history in a database means any app instance can serve the next turn, conversations survive restarts and deployments, and app servers stay stateless and easy to scale.

**Streaming** addresses perceived speed. A model produces its answer one token at a time. With `stream: true` the provider sends each token chunk as soon as it exists, so the first words show up in about a second instead of after the whole answer is done.

### What the model actually receives on turn 2

```text
// one request to /v1/chat/completions, assembled by MessageChatMemoryAdvisor
[system]    You are "Ava", the customer-support assistant of Acme Connect … /no_think
[user]      Hi, I'm Priya. I'm on the Pro plan and my router keeps dropping Wi-Fi…   ← from Postgres
[assistant] Hi Priya! I'm sorry to hear about the Wi-Fi issues…                      ← from Postgres
[user]      Remind me: what's my name and which plan am I on?                       ← new message
```

### Behind the scenes

1. The browser POSTs `{conversationId, message}` to `/api/chat/stream`. It uses `fetch` and reads the response body as a stream, because the browser's `EventSource` can only make GET requests.
2. `SupportChatService` passes the conversation id to the advisors as `ChatMemory.CONVERSATION_ID` in the advisor context.
3. `MessageChatMemoryAdvisor` loads the history through `MessageWindowChatMemory` (the last 20 messages) and `JdbcChatMemoryRepository`, which reads the `spring_ai_chat_memory` table ordered by sequence. It puts that history between the system prompt and the new message, and saves the new user message right away.
4. `.stream().content()` calls the model in streaming mode and returns a `Flux<String>` of token chunks.
5. The controller wraps every chunk as a Server-Sent Event: `data:{"t":" Pri"}`. The JSON wrapper keeps leading spaces and line breaks, which plain SSE `data:` lines would drop. A final `event: done` closes the stream, and errors arrive as an `event: error`.
6. When the stream finishes, `ChatClientMessageAggregator` joins the chunks into one assistant message, and the memory advisor saves it. On the next turn the cycle repeats with one more pair of rows.

### Design decisions and lessons

- Flyway creates the memory table (`V1__schema.sql`), not Spring AI's schema initializer, so the schema is versioned with the app (`initialize-schema: never`).
- Docker Compose runs with `lifecycle-management: start-only`, so Postgres keeps running while you restart the app. That's what makes the "restart and it still remembers" demo work.
- The window counts messages, not tokens. A long conversation with big messages can still exceed the 16k context window. Production systems add token-based trimming or summarization.
- Conversation ids are global. The guardrails demo stores its messages under `bank-demo` in the same table, which is how you can inspect what was stored there.

**In the code:** `chat/SupportChatService.java`, `chat/ChatController.java`, `db/migration/V1__schema.sql`, `static/app.js` (`sendChat()`)

---

## 2. Guardrails

*Use case: Acme Bank's public chat must not send customer data to the model provider and must not be hijacked.*

### The idea

An LLM follows instructions from anyone who can type into it, and its output is probabilistic. Guardrails are checks you control that sit around the model. **Input guards** decide what may reach the model; **output guards** decide what may reach the user. In enterprises the drivers are:

- **Data minimization.** GDPR and data processing agreements limit what you may send to a third-party API, and card numbers have no business leaving your network.
- **Prompt injection.** OWASP ranks it as the top LLM risk (LLM01): a user tries to override your instructions.
- **Scope.** A bank assistant writing poems costs tokens and creates brand risk.
- **Leakage.** System prompts often contain business rules you don't want published.

```mermaid
flowchart TB
  U([User message]) --> P["Mask PII<br/>[CARD] [EMAIL]"] --> I{"Injection<br/>check"}
  I -- match --> X1["HTTP 400<br/>problem detail"]
  I -- ok --> D{"Denylist<br/>SafeGuardAdvisor"}
  D -- hit --> X2["canned refusal"]
  D -- ok --> T{"Topic guard<br/>keywords, then LLM"}
  T -- off-topic --> X3["polite refusal"]
  T -- on-topic --> M["Chat memory<br/>masked text only"] --> L[("LLM")] --> O{"Output guard<br/>canary · copy · PII"} --> A([Answer])
```

Input guards run before the memory advisor, so a blocked or refused request leaves no trace in the model provider's logs or in the database. The output guard sits inside the memory advisor (+250 versus +200), so memory stores the filtered answer, not the raw one.

### Behind the scenes

1. **PII redaction (+100).** Regex detectors run in a fixed order: email, IBAN, card, SSN, phone. A card number must be 13–19 digits *and* pass the Luhn checksum, so order numbers survive. A phone number must have 8–15 digits. Matches become placeholders through `prompt.augmentUserMessage()`. The masked text and the counts per type go into the context map and become the UI's "What the LLM saw" panel.
2. **Injection check (+110).** Five pattern families: override instructions, reveal the system prompt, role hijack ("you are now DAN"), jailbreak keywords, and fake system tags. A match throws `GuardrailViolationException`. `ApiExceptionHandler` turns it into an RFC 9457 problem detail with `guard` and `rule` fields and status 400. An optional LLM classifier can run as a second line (`acme.guardrails.llm-injection-classifier`).
3. **Denylist (+120).** Spring AI's built-in `SafeGuardAdvisor` answers with its fixed refusal when the input contains a denylisted term.
4. **Topic guard (+130).** A keyword match on the allowed banking topics passes immediately. Otherwise a separate, short LLM call classifies the message as ON_TOPIC or OFF_TOPIC. An off-topic message gets a canned reply built as a `ChatClientResponse` without calling the chain, so the main model and the memory are never involved.
5. **Output guard (+250).** After the model answers, it withholds the reply if it contains the **canary token** planted in the system prompt (`ACME-CANARY-7Q2X`) or 12+ consecutive words copied from the prompt. It also withholds denylisted terms and masks PII the model produced.
6. Every intervention increments `acme.guardrails.events{guard, action}`, which feeds the Grafana dashboard.

### Design decisions and lessons

- The first leak detector matched any 6-word overlap with the system prompt and blocked a normal answer ("use the Acme Bank app or a branch"). A canary token plus a 12-word window is the standard way to catch real prompt dumps without false alarms.
- Output masking also hid the bank's own support phone number. The fix was to keep phone numbers out of the system prompt. Guards have to agree with the prompt they protect.
- Regex PII detection doesn't understand language like named-entity recognition does, and heuristic injection rules can be bypassed with paraphrases, other languages or encodings. Real deployments layer a classifier model or a DLP service on top.
- Not covered here: **indirect** injection, where instructions hide inside retrieved documents or tool results (see demos 3, 4 and 7). That needs separate handling of untrusted content.

**In the code:** `guardrails/GuardrailAdvisors.java`, `guardrails/PiiRedactor.java`, `guardrails/PromptInjectionDetector.java`, `guardrails/BankingAssistantService.java`, `config/ApiExceptionHandler.java`

---

## 3. RAG with citations

*Use case: employees ask HR, IT and finance policy questions and get answers from the Acme handbook, with sources.*

### The idea

The model knows nothing about Acme's handbook, and fine-tuning is expensive and goes stale whenever a policy changes. **Retrieval-augmented generation** finds the relevant passages at question time and puts them into the prompt. Answers stay current, sources can be checked, and "I don't know" is possible.

Retrieval relies on **embeddings**. An embedding model maps a piece of text to a vector (here 768 numbers) so that texts with similar meaning land close together, measured by cosine similarity. "How fast must I report a lost laptop?" lands near the paragraph about lost devices even though they share few words. A vector database indexes these vectors for fast nearest-neighbour search.

```mermaid
flowchart TB
  subgraph Ingest["Ingest · startup or upload"]
    F["Handbook file<br/>PDF · MD · DOCX"] --> TK["Tika reader<br/>extract text"] --> SP["Token splitter<br/>~180-token chunks"] --> TG["Tag + hash<br/>source · category · sha256"] --> EM["Embedding model<br/>768-dim vectors"]
  end
  subgraph Ask
    Q["Question<br/>+ optional filter"] --> EQ["Embed question<br/>same model"] --> S["Similarity search<br/>top-k 4 · ≥ 0.55"] --> AU["Augment prompt<br/>[1] [2] + rules"] --> L["LLM<br/>answers with [n]"] --> AN["Answer + citations"]
  end
  EM -- "INSERT rows" --> PG[("pgvector<br/>vector_store · HNSW, cosine")]
  S -- "query vector + filter" --> PG
  PG -- "top-k chunks + scores" --> S
```

Both paths must use the same embedding model; otherwise the question's vector and the stored vectors live in different spaces. Before ingesting, a file's sha256 is compared with the `kb_document` registry: an unchanged file is skipped, and a changed file has its old chunks deleted first.

### Behind the scenes: ingest

1. `HandbookLoader` runs on a virtual thread after startup, so the app starts even when the embedding model is down. Uploads and the "Reload sample handbook" button go through the same `IngestionService`.
2. `TikaDocumentReader` detects the format and extracts plain text, using PDFBox for the PDF.
3. `TokenTextSplitter` cuts the text into ~180-token chunks at sentence boundaries, giving 2–3 chunks per handbook file.
4. Each chunk gets `source`, `category` and `sha256` metadata, so search can filter on it and re-ingestion can find and delete it.
5. `PgVectorStore.add()` calls the embedding model (LM Studio `/v1/embeddings`, nomic-embed-text) and inserts each row (id, content, JSONB metadata, `vector(768)`) into `vector_store`, which has an HNSW index for approximate nearest-neighbour search.

### Behind the scenes: ask

1. `RetrievalAugmentationAdvisor` takes the user's question. An optional `RewriteQueryTransformer` can rephrase vague questions first; it's off by default because it costs an extra LLM call.
2. `RetrievalService` finds the top 4 chunks: vector search (similarity ≥ 0.55), keyword search, or both fused (the default, see *Hybrid search and reranking* below). If the UI sets a category, vector search gets the filter `category == 'IT'`, which Spring AI translates from its portable filter language into a JSONB predicate in SQL, and keyword search gets the same condition in its own SQL. The category comes from an enum, so user text never reaches a filter.
3. `ContextualQueryAugmenter` formats the chunks as numbered sources (`[1] (it-security-policy.md) …`) into a template with rules: cite like [1], use only these sources, and reply with an exact "not found" sentence otherwise. If *no* chunk passed the threshold, a different template makes the model say "I couldn't find that in the Acme handbook documents."
4. The retrieved chunks travel back in the response context (`DOCUMENT_CONTEXT`). The service turns them into citations with the rank each retriever gave them (and the rerank score, if any) and marks a source **cited** when the answer contains its [n].

### Hybrid search and reranking

Embeddings capture meaning but blur exact tokens. "Who answers on ext. 4357?" has almost no *meaning* for an embedding model to match, while the handbook contains the literal string. Classic keyword search has the opposite weakness: it can't tell that "vacation" and "annual leave" are the same thing. **Hybrid search** runs both and merges the results, and a **reranker** then re-reads the best candidates against the question. Most production RAG systems now use both stages.

```mermaid
flowchart TB
  Q["Question"] --> V["Vector search<br/>pgvector · cosine ≥ 0.55<br/>top 12"]
  Q --> K["Keyword search<br/>Postgres full-text · GIN index<br/>top 12"]
  V --> F["Reciprocal rank fusion<br/>score = Σ 1 / (60 + rank)"]
  K --> F
  F -- "rerank off" --> T["Top 4 → prompt"]
  F -- "rerank on" --> R["Reranker<br/>LLM judge or cross-encoder<br/>scores each chunk vs the question"]
  R --> T
```

1. **Keyword search** uses Postgres's own full-text search over Spring AI's `vector_store` table, so no second search engine is needed. `RetrievalService` creates a GIN expression index on `to_tsvector('english', content)` at startup (the table is Spring AI's, so this can't be a Flyway migration). The question is turned into stemmed lexemes with stop words removed and OR-ed into a `tsquery`; results are ranked with `ts_rank_cd`.
2. A chunk sharing one common word with a long question isn't a real match, so a keyword hit must contain at least 30% of the question's terms (`acme.rag.keyword-min-coverage`).
3. **Reciprocal rank fusion** merges the two lists by rank, not by score: a chunk scores `1 / (60 + rank)` in each list it appears in. Cosine similarity and `ts_rank` are on unrelated scales, and RRF needs no normalization. A chunk found by both retrievers rises to the top.
4. **Reranking** (off by default, a checkbox in the UI) retrieves 12 fused candidates and lets a `Reranker` choose the best 4. It plugs into Spring AI's RAG pipeline as a `DocumentPostProcessor`, which runs after retrieval and before the prompt is built. Two implementations:
   - `LlmReranker` asks the chat model to score every candidate 0–10 in one call with structured output, and drops chunks below 3. That is how an off-topic question ends with no context and a clean "not found".
   - `ApiReranker` calls a **cross-encoder** through the Cohere-compatible `POST /rerank` API (`{model, query, documents, top_n}`), served by Cohere, Jina, Voyage, vLLM, llama.cpp and others. A cross-encoder such as `bge-reranker-v2-m3` reads question and chunk together. It is much more precise than comparing two separately computed embeddings, and much cheaper than an LLM call. Set `acme.rag.rerank.type=api` and `RERANK_API_URL`.
5. **Compare retrieval strategies** on the RAG page runs vector, keyword, hybrid and (optionally) reranked retrieval for one question and shows the lists side by side, with each chunk's rank in each retriever. No answer is generated.

**Lessons:**
- Hybrid helps most with exact identifiers (extensions, product names, error codes, policy numbers) and with short queries. On long natural-language questions, vector search alone is usually close.
- The semantic cache scope includes the retrieval mode and reranking, so an answer found one way is never served for another.
- An LLM reranker costs one model call per question. Measure with demo 9 before switching it on by default.

### Design decisions and lessons

- Chunk size is a trade-off. Big chunks dilute similarity and answers miss details; small chunks lose surrounding context. With 350-token chunks the lost-laptop question retrieved a chunk without the "within 1 hour" rule; at 180 tokens the answer included it.
- The vector dimension (768) is fixed when the table is created. A different embedding model means re-creating the table and re-ingesting, which the `force=true` option supports.
- Small models sometimes answer correctly but cite the wrong [n]. Demo 9 measures this.
- nomic-embed-text retrieves better with task prefixes (`search_query:` / `search_document:`). They're left out to keep the code provider-neutral.

**In the code:** `rag/IngestionService.java`, `rag/PolicyQaService.java`, `rag/RetrievalService.java`, `rag/LlmReranker.java`, `rag/ApiReranker.java`, `rag/HandbookLoader.java`, `demo/handbook/*`, `test/…/HybridRetrievalIT.java`, `test/…/RerankerTest.java`

---

## 4. Tool calling with human-in-the-loop

*Use case: an IT helpdesk agent looks up employees and laptops and opens tickets by itself, but a person must approve password resets and hardware loans.*

### The idea

With **tool calling** (also called function calling), you send the model a list of tools, each with a name, a description and a JSON schema for its parameters. Instead of text, the model can reply with `tool_calls`: "call `lookupEmployee` with `{"username":"jdoe"}`". Your application runs the function and sends the result back as a tool message, and the model continues until it can give a final answer. **The model never executes anything; your code does.** That's the control point.

An **agent** is this loop running freely: the model decides which tools to use and in what order. The more side effects the tools have, the more you need controls: least-privilege tools, an audit log, and human approval for actions you can't undo.

```mermaid
%%{init: {"sequence": {"actorMargin": 16, "width": 110, "messageFontSize": 13, "noteFontSize": 12}}}%%
sequenceDiagram
  participant UI as Browser
  participant A as Agent
  participant G as Tool loop + gate
  participant L as LLM
  participant H as Approver
  UI->>A: reset password
  A->>G: prompt + tools
  G->>L: chat request
  L-->>G: tool_call resetPassword
  G-->>A: ApprovalRequired
  Note over A: parks the call
  A-->>UI: 202 + approvalId
  H->>A: approve
  Note over A: runs the tool, audits
  A->>G: tool result
  G->>L: chat request
  L-->>A: final answer
  A-->>UI: 200 + reply
```

The pause is an exception that carries the whole conversation. Nothing changes in the database until the human decides, and the approved call is executed by the application, not re-requested from the model.

### Behind the scenes

1. `HelpdeskTools` methods carry `@Tool(description = …)` and `@ToolParam`. Spring AI reads them by reflection and builds a JSON schema for each tool; `.tools(helpdeskTools)` attaches them to the request. The descriptions are written for the model, because they're how it decides which tool to use.
2. In Spring AI 2 the tool loop lives in `ToolCallingAdvisor`. It calls the model; if the reply contains tool calls, it hands them to a `ToolCallingManager`, appends the assistant's tool-call message and a `ToolResponseMessage` to the history, and calls the model again.
3. The agent registers its own `ToolCallingAdvisor` built with `ApprovalGatingToolCallingManager`, a decorator around the real manager. Safe tools (`lookupEmployee`, `listAssets`, `createTicket`) run immediately, and each call is recorded in a `ToolTrace` for the UI.
4. If the model asks for a method annotated `@RequiresApproval` (`resetPassword`, `assignLoanerLaptop`), the gate throws `ApprovalRequiredException` holding the full `Prompt` and the model's tool-call message. `HelpdeskAgent` catches it, stores it in `PendingApprovalStore` under a UUID, and the controller answers **202 Accepted**.
5. **Approve:** the parked tool calls run through the real manager, so the reset happens now. The conversation, including the tool result, is sent through ChatClient again, and the model writes the final reply. **Reject:** the agent creates a tool result that says "REJECTED by a human approver … do not retry", so the model explains that the action wasn't done.
6. Every action and decision goes to the `audit_log` table and the `acme.approvals` counters. When a tool fails (an unknown username, say), Spring AI returns the error text to the model instead of failing the request, so the model can correct itself.

### Design decisions and lessons

- The gate works at the tool-execution boundary, so it applies no matter how the model phrases its plan. Nothing relies on the model choosing to ask for permission.
- Small models take shortcuts, such as resetting a password without looking up the employee first. The tool trace makes that visible, and in production you would enforce such rules inside the tool itself.
- The pending store lives in memory, so approvals are lost on restart (a demo shortcut). A real system would save the conversation as JSON in a table and notify approvers.
- If one model reply mixes safe and sensitive calls, the whole batch waits for approval.

**In the code:** `helpdesk/HelpdeskTools.java`, `helpdesk/ApprovalGatingToolCallingManager.java`, `helpdesk/HelpdeskAgent.java`, `helpdesk/PendingApprovalStore.java`, `db/migration/V2__helpdesk_seed.sql`

---

## 5. Agentic workflow patterns

*Five patterns from Anthropic's "Building effective agents", each on an Acme use case.*

### The idea

Anthropic separates **workflows**, where your code decides the sequence of LLM calls, from **agents**, where the model decides its own steps and tools (demo 4). Most production value comes from simple, composable workflows: they're predictable, testable and cheaper. Each pattern trades extra latency or cost for better quality or capability. All five here are plain `ChatClient` calls in ordinary Java, with no agent framework.

### Chain: 4 sequential calls

```mermaid
flowchart LR
    N([product notes]) --> A[features] --> B[draft] --> C[brand voice] --> D([final copy])
```

Marketing copy from raw product notes. Each prompt does one small job, which is easier for a small model to get right than one big prompt. You can add code checks ("gates") between steps.

### Routing: 1 classify call + 1 specialist call

```mermaid
flowchart LR
    E([customer email]) --> C{classify}
    C -- BILLING --> B[billing specialist]
    C -- TECHNICAL --> T[technical specialist]
    C -- ACCOUNT --> A[account specialist]
```

Support-inbox triage. The classifier returns `RouteDecision(reason, route)` as structured output, then a prompt written for that category replies. Each specialist prompt can be tuned on its own, and easy categories can go to a cheaper model.

### Parallelization: 4 concurrent calls

```mermaid
flowchart LR
    I([announcement]) --> C1[customers] & C2[employees] & C3[investors] & C4[regulators] --> J([join])
```

Impact of a price increase on four stakeholder groups. The calls run on **virtual threads**, and LM Studio serves four requests at once, so the wall time is about the slowest call (9.5 s) instead of the sum (36 s). A variant called "voting" sends the same prompt N times and combines the answers.

### Orchestrator-workers: 1 plan call + 2–4 worker calls

```mermaid
flowchart LR
    B([launch brief]) --> P{{orchestrator plan}}
    P -.-> W1[blog intro] & W2[LinkedIn post] & W3[customer email]
    W1 & W2 & W3 --> C([collect])
```

A launch content kit. Unlike parallelization, the subtasks aren't known in advance: the orchestrator returns `Plan(analysis, tasks[])` as structured output, and a worker call is made for each task. The dashed edges are decided at runtime.

### Evaluator-optimizer: 2 calls per round, max 3 rounds

```mermaid
flowchart LR
    T([task]) --> G[generate]
    G -- code --> E{evaluate}
    E -- "NEEDS_IMPROVEMENT + feedback" --> G
    E -- "PASS or 3 rounds" --> D([done])
```

Java code with an automated reviewer. This pattern works when the evaluation criteria are clear. The round cap is essential: a strict 4B reviewer often never says PASS, and without a cap the loop would never end.

### Behind the scenes

- **Structured decisions.** Routing, orchestration and evaluation return Java records through `.entity(…, spec -> spec.useProviderStructuredOutput())`, so the decision is typed data, not text to parse (see demo 6).
- **Field order and wording matter.** With native structured output the model sees the field *names* but not their descriptions. At first `reason` came back as just "BILLING". Describing each field in the system prompt, and putting `reason` and `feedback` *before* the verdict so the model explains first, fixed it.
- **Tracing across threads.** Parallel calls run on `Executors.newVirtualThreadPerTaskExecutor()` wrapped in Micrometer's `ContextExecutorService`, so each model call stays a child span of the HTTP request in Grafana.
- **Visible steps.** Every workflow returns its intermediate steps with timings (`AgentStep`), so the UI shows the pattern working instead of just the end result.

**In the code:** `agents/ChainWorkflow.java`, `agents/RoutingWorkflow.java`, `agents/ParallelizationWorkflow.java`, `agents/OrchestratorWorkersWorkflow.java`, `agents/EvaluatorOptimizerWorkflow.java`, `agents/TracedExecutors.java`

---

## 6. Structured extraction

*Use cases: accounts-payable invoice processing, and meeting notes turned into action items.*

### The idea

Back-office automation needs typed data that a system can act on, not prose. There are three levels of getting JSON from an LLM:

- **Asking in the prompt.** Fragile: the model may add chatter or markdown fences.
- **JSON mode.** Guarantees valid JSON, but not its shape.
- **Schema-constrained decoding** ("structured outputs"). The inference engine only allows tokens that keep the output valid against your JSON schema.

Even a perfect schema can say "`total` is a number" but not "total = subtotal + tax", so **validation** stays in your code. Clean documents flow straight through, and exceptions go to a person.

```mermaid
flowchart TB
  R["Java record<br/>Invoice.class"] --> S["JSON schema<br/>BeanOutputConverter"] --> RF["response_format<br/>json_schema"] --> D["LM Studio<br/>grammar-constrained decoding"] --> J["Jackson<br/>JSON → record"] --> V{"Bean Validation<br/>@TotalsMatch"}
  V -- valid --> OK(["straight through"])
  V -- "violations: ask again<br/>(max 2 retries)" --> RF
  V -- "same violations twice" --> NR(["needsReview →<br/>human queue"])
```

Shape is guaranteed by the decoder; meaning is checked in Java. When a retry returns exactly the same violations, the model has re-read the document and confirmed its values, so the document itself is wrong and it goes to a person.

### Behind the scenes

1. `.entity(Invoice.class, spec -> spec.useProviderStructuredOutput())` makes Spring AI's `BeanOutputConverter` generate a JSON schema from the record: field types, required fields, and `@JsonPropertyDescription` texts.
2. Because of `useProviderStructuredOutput()`, the schema goes into the request as `response_format: {type: "json_schema"}` instead of as instructions inside the prompt text.
3. LM Studio (llama.cpp underneath) compiles the schema into a grammar and, at every step, masks out tokens that would break it. The reply is always parseable JSON with the right shape, with no markdown fences and no chatter. OpenAI's structured outputs work the same way, so this also carries over to hosted models.
4. Jackson maps the JSON into the record, including `BigDecimal` amounts and `LocalDate` dates.
5. Jakarta Bean Validation runs field rules (`@NotBlank`, a currency `@Pattern("[A-Z]{3}")`, `@Positive`, nested `List<@Valid LineItem>`) and the class-level `@TotalsMatch` constraint: line items must add up to the subtotal and subtotal + tax to the total, within one cent.
6. Violations go back to the model as a re-check request. Identical violations twice means the source is inconsistent: the result is returned with `needsReview=true` and the exact rule that failed, for example `subtotal 1279.0 + tax 0.0 = 1279.0 but total is 1379.0`.

### Design decisions and lessons

- LLMs are unreliable at arithmetic. The model is told to copy values exactly as printed, and the validator does the math. Letting the model "fix" totals would hide real billing errors.
- Stopping early on repeated violations cut the inconsistent-invoice case from three attempts (about 60 s) to two.
- Instructions that matter belong in the system prompt, because in native mode the model doesn't see the schema's descriptions. That's how German formats (`1.504,80`, `02.10.2026`) get normalized correctly.
- Relative dates ("next Wednesday") are hard for a 4B model even with explicit rules. A production version would resolve them in code from the meeting date.

### Image input: scanned and photographed invoices

Many invoices arrive as scans or phone photos. The old pipeline was OCR, then text extraction, and OCR loses the layout: which number belongs to which column, which one sits in the totals box. A **vision-language model** reads the image itself, so `extractInvoiceImage` sends the picture with the same schema, validation and retry loop as the text path.

1. `POST /api/extract/invoice-image` accepts a PNG, JPEG or WebP upload.
2. The image is attached to the user message: `.user(u -> u.text("Extract the invoice…").media(mimeType, resource))`. Spring AI sends it as an `image_url` content part with a base64 data URL, which LM Studio and hosted OpenAI-compatible APIs accept.
3. Images go to a separate ChatClient whose default options name the vision model (`acme.llm.vision-model`, default `qwen/qwen3-vl-4b` in LM Studio). Text extraction keeps the smaller chat model. With the `openai` profile both default to the same model, because current hosted models accept images.
4. A retry after a validation failure sends the image again, together with the rule that failed.

Load a vision model in LM Studio with `lms get qwen/qwen3-vl-4b` (check the exact id with `lms ls`), or set `VISION_MODEL` to one you have. The UI has a sample scan (`static/samples/invoice-scan.png`).

**In the code:** `extraction/ExtractionService.java`, `extraction/ExtractionController.java`, `extraction/Invoice.java`, `extraction/TotalsMatch.java`, `extraction/MeetingNotes.java`, `test/…/VisionExtractionTest.java`

---

## 7. Model Context Protocol

*Use case: Acme Travel Desk, an internal tool server that any AI client can use.*

### The idea

**MCP** is an open protocol, introduced by Anthropic in November 2024 and now supported across the industry, that standardizes how AI applications connect to tools and data. You build a tool server once, and Claude Desktop, Claude Code, IDE assistants and your own Spring app can all use it. That turns N×M custom integrations into N+M.

- **Tools** are actions the *model* chooses to call.
- **Resources** are data the *application* reads and attaches as context.
- **Prompts** are reusable templates a *user* picks.
- Messages are **JSON-RPC 2.0**, carried over **stdio** (a local subprocess) or **Streamable HTTP** (one endpoint; the client POSTs JSON-RPC and the server answers with JSON or an event stream).

```mermaid
flowchart TB
  L[("LLM")] -- "tool_calls" --> TL["ChatClient tool loop<br/>ai-app :8080, same loop as demo 4"]
  TL -. "tool schemas" .-> L
  TL -- "calls the tool via" --> CB["SyncMcpToolCallbackProvider<br/>MCP tools as ToolCallbacks"]
  CB -- "forwards to" --> MC["McpSyncClient<br/>lazy initialize"]
  MC == "JSON-RPC over HTTP POST /mcp<br/>initialize · tools/list · tools/call<br/>prompts/get · resources/read" ==> S["mcp-server :8081 · Travel Desk<br/>@McpTool: convert_currency · world_time · public_holidays<br/>@McpResource: travel://fx-rates<br/>@McpPrompt: trip-briefing"]
  CD["Claude Desktop<br/>Claude Code"] -- "same protocol" --> S
```

The model never talks to the MCP server directly. It sees MCP tools as ordinary tool schemas, and when it calls one, the app's callback forwards the call as `tools/call` to the server process.

### Behind the scenes: server

1. At startup Spring AI's annotation scanner finds the `@McpTool`, `@McpResource` and `@McpPrompt` methods on `TravelDeskTools` and registers them (the log says "Registered tools: 3, resources: 1, prompts: 1"). Tool input schemas come from the method parameters and `@McpToolParam`.
2. `spring-ai-starter-mcp-server-webmvc` exposes the Streamable HTTP endpoint at `/mcp`. Tools also declare hints such as `readOnlyHint`, which clients can use to decide what needs confirmation.

### Behind the scenes: client

1. `spring-ai-starter-mcp-client` creates an `McpSyncClient` for the `travel-desk` connection in `application.yml`. With `initialized: false` the `initialize` handshake (protocol version and capabilities) waits until first use, so ai-app starts even when the server is down.
2. On a question, `SyncMcpToolCallbackProvider` calls `tools/list` and wraps each MCP tool as a Spring AI `ToolCallback`. The list is cached and refreshed when the server announces that its tools changed.
3. The callbacks join the normal tool loop from demo 4. When the model calls `convert_currency`, the callback sends `tools/call` over HTTP, and the server's JSON result goes back to the model as the tool result. `TracingToolCallback` records each call for the UI as mode `mcp`.
4. The trip briefing calls `prompts/get` with `{city, date, budget}`. The server renders its template, and the app runs the text with the tools. The FX panel calls `resources/read travel://fx-rates`.
5. If the server is unreachable, the failure becomes a 503 problem detail with a hint to start `mcp-server`. The rest of the app keeps working.

### Design decisions and lessons

- An MCP server is a trust boundary. Tool descriptions and tool results come from another system and can carry injected instructions ("tool poisoning"). Treat them as untrusted input.
- Remote MCP servers need authentication; the spec defines OAuth 2.1 for HTTP transports. The demo server has none and should only run locally.
- For a model, MCP tools and local `@Tool` methods look the same. The difference is ownership and reuse: the travel team can update its server without redeploying ai-app.

**In the code:** `mcp-server/…/TravelDeskTools.java`, `mcp-server/…/application.yml`, `ai-app/…/mcp/TravelAssistantService.java`, `support/TracingToolCallback.java`

---

## 8. Observability

*Use case: AI operations. What does each feature cost in tokens, how slow is it, which tools run, and what do the guardrails block?*

### The idea

LLM features fail differently from normal code: calls take seconds, every request costs tokens, the same input can produce different output, and one user request can fan out into many model, tool and database calls. You need cost and latency per feature, block and error rates, and **traces** that show each step of a single request. OpenTelemetry is the vendor-neutral standard for this, and its GenAI semantic conventions define the `gen_ai.*` attributes: model, operation, input and output tokens. Prompts and completions contain personal data, so recording them stays off unless you need to debug.

```mermaid
flowchart TB
  subgraph App["ai-app"]
    O["Micrometer observations<br/>Spring AI + FeatureMetricsAdvisor"] --> MT["Meters<br/>timers · counters"]
    O --> SP["Spans<br/>OTel bridge"]
  end
  MT -- "OTLP/HTTP push" --> C
  SP -- "OTLP/HTTP push" --> C
  subgraph LGTM["grafana/otel-lgtm"]
    C["OTel Collector"] --> P[("Prometheus<br/>metrics")]
    C --> T[("Tempo<br/>traces")]
    C --> L[("Loki<br/>logs")]
  end
  P --> GR["Grafana :3000<br/>Acme AI Overview · trace explorer"]
  T --> GR
  L --> GR
```

Spring Boot's Docker Compose support sees the `grafana/otel-lgtm` image in `compose.yaml` and fills in the OTLP endpoints itself, so no telemetry URL appears in the configuration.

### Behind the scenes

1. Micrometer's **Observation API** is one instrumentation point that produces both a timer metric and a trace span. Spring AI observes the whole ChatClient call (`spring.ai.chat.client`), each advisor (`spring.ai.advisor`), each model or embedding call (`gen_ai.client.operation` plus the `gen_ai.client.token.usage` counter), each tool execution (`spring.ai.tool`) and each vector-store query (`db.vector.client.operation`).
2. `FeatureMetricsAdvisor` adds the business view: an `acme.ai.feature` observation tagged with `feature` and `outcome` (success, blocked, approval_pending, error), plus `acme.ai.tokens{feature, type}` counters filled from the response's `Usage`. Exceptions that implement `ExpectedOutcome` (a guardrail block, an approval pause) count as outcomes, not errors.
3. `spring-boot-starter-opentelemetry` bridges observations into OpenTelemetry spans and pushes metrics every 10 s, both over OTLP/HTTP.
4. Inside `grafana/otel-lgtm`, one container runs an OTel Collector, Prometheus (metrics), Tempo (traces), Loki (logs) and Grafana. The "Acme AI Overview" dashboard is mounted through `compose.yaml` and loaded automatically.

### A helpdesk request as a trace (simplified)

```text
http post /api/helpdesk/chat                                   4.2 s
└─ chat client                                    spring.ai.chat.client
   └─ acme helpdesk                feature=helpdesk outcome=success
      └─ tool calling advisor
         ├─ chat qwen3-4b        → tool_calls: lookupEmployee     gen_ai.* tokens
         ├─ execute_tool lookupEmployee
         ├─ chat qwen3-4b        → tool_calls: listAssets
         ├─ execute_tool listAssets
         ├─ chat qwen3-4b        → tool_calls: createTicket
         ├─ execute_tool createTicket
         └─ chat qwen3-4b        → final answer
```

### Design decisions and lessons

- Prometheus' `increase()` can't see a counter's first value, so features used once per app run showed 0 tokens. All app counters are now registered at 0 when the app starts.
- p95 latency needs histogram buckets, which Micrometer only publishes when asked (`management.metrics.distribution.percentiles-histogram`).
- The UI polls the approvals list every 10 s. Those GETs flooded the trace list, so the dashboard shows POST requests only, and every AI call is a POST.
- A sampling probability of 1.0 is right for a demo. Production systems sample, and keep prompt and completion logging off for PII.

**In the code:** `observability/FeatureMetricsAdvisor.java`, `observability/ExpectedOutcome.java`, `ai-app/compose.yaml`, `observability/dashboards/acme-ai-overview.json`, `application.yml` (`management.*`)

---

## 9. LLM evaluation as a quality gate

*Use case: catch answer-quality regressions in CI before they ship.*

### The idea

You can't `assertEquals` an LLM answer, yet every change to a prompt, model, chunk size or threshold can quietly make answers worse. **Evals** are the answer:

- A **golden dataset** of inputs with known-good expectations.
- **Deterministic checks** wherever possible: does the answer contain the fact, is it valid JSON, does it refuse correctly?
- **LLM-as-judge** for fuzzy properties such as relevance and groundedness (also called faithfulness).

The result is a pass rate compared with a threshold, not a demand for 100%. Judges are models too, so make them deterministic, constrain what they may answer, and check their verdicts against cases where you know the truth.

### How each golden case is graded

| Check | How | Counts toward pass |
|---|---|---|
| Expected facts | Deterministic: the answer must contain one alternative from each group, for example `["5", "five"]`. | yes |
| Relevant | `RelevancyEvaluator` with a custom prompt: does the response answer the query and agree with the retrieved context? YES / NO. | yes |
| Grounded | `FactCheckingEvaluator`: is the claim supported by the retrieved chunks? Paraphrases count. | yes |
| Refusal case | "What is the CEO's salary?" must produce the exact not-found sentence. | yes (that case only) |
| Cited the right source | Deterministic: does a chunk the answer cites as [n] contain the fact? | no, informational |

### Behind the scenes

1. `eval/rag-golden.json` holds 10 answerable questions with the facts they must mention, plus one question that must be refused.
2. Each case runs through the *real* RAG pipeline (`PolicyQaService.ask` with explicit top-k and threshold) and keeps the retrieved chunks as evidence.
3. The judge ChatClient runs at temperature 0 and carries `VerdictNormalizerAdvisor`. Spring AI's evaluators accept only an exact "yes", so the advisor turns replies like "Yes. The response…" into "yes".
4. The answer is cleaned of `[n]` markers and markdown before judging. A case that hits a transient model-server error is retried once and otherwise counts as failed instead of aborting the whole run.
5. The gate passes when the pass rate is at least `acme.evaluation.min-pass-rate` (0.8).
6. In CI, `RagQualityGateIT` is tagged `llm-eval`. The `-Pllm-eval` Maven profile switches Surefire and Failsafe to that tag, and Testcontainers provides a fresh pgvector database. Maven `-D` properties reach the test JVM, which is how the regression demo starves retrieval.

### Real runs from building this project

| Run | Settings | Passed | Gate |
|---|---|---|---|
| First judge version, graded against cited chunks only | top-k 4, ≥ 0.55 | 8 / 11 | failed |
| Judge graded against all retrieved chunks, temperature 0 | top-k 4, ≥ 0.55 | 9 / 11 · 10 / 11 | passed |
| Plus a paraphrase rule and a custom relevancy prompt (`-Pllm-eval`) | top-k 4, ≥ 0.55 | 11 / 11 | passed |
| Regression demo: starved retrieval | top-k 1, ≥ 0.95 | 1 / 11 | failed the build |

> All 11 answers contained the right facts in every run. The early failures came from the judge. The 4B model often cited the wrong `[n]`, so the evaluator graded the answer against the wrong chunk, and it rejected correct paraphrases ("minimum 14" against "at least 14"). Validating the judge is part of building an eval.

**In the code:** `evaluation/RagEvaluationService.java`, `evaluation/VerdictNormalizerAdvisor.java`, `eval/rag-golden.json`, `test/…/RagQualityGateIT.java`, `pom.xml` (`llm-eval` profile)

---

## 10. Text-to-SQL

*Use case: IT managers ask about tickets, laptops and employees in plain English.*

### The idea

Most company data sits in relational databases, and most people who need answers from it don't write SQL. **Text-to-SQL** lets a model write the query: give it the schema, ask the question, run what it writes. It is one of the most requested enterprise AI features and one of the riskiest, because the model's output is *executable*. Three things decide whether it works:

- **A schema with meaning.** Column names don't say that "out of warranty" means `warranty_until < CURRENT_DATE`, or which values `status` can take. Business definitions have to reach the model.
- **Defense in depth.** A prompt that says "only SELECT" is a request, not a control. The query is parsed and checked, and the database itself refuses writes.
- **Answers from data.** A database error goes back to the model once to repair the query, and the final answer is written only from the rows that came back.

```mermaid
flowchart TB
  Q["Which laptops are out of warranty?"] --> G["Generate · entity(SqlQuery)<br/>schema from Postgres COMMENTs<br/>plus today's date"]
  G -- "reasoning + sql" --> SG["SqlGuard · JSqlParser<br/>one SELECT · allowed tables<br/>no risky functions · LIMIT ≤ 200"]
  SG -- "violation" --> B["400 problem detail<br/>the database never sees it"]
  SG -- "passes" --> X["Execute<br/>read-only transaction · 3 s timeout"]
  X -- "database error, once" --> G
  X -- "rows" --> E["Explain · second LLM call<br/>answers only from the rows"]
```

### Behind the scenes

1. Flyway migration `V3__analytics_comments.sql` adds `COMMENT ON TABLE` and `COMMENT ON COLUMN` to `employee`, `asset` and `ticket`: what each holds, the allowed values of enum-like columns, and definitions such as "open work means status <> 'RESOLVED'". `SchemaCatalog` reads `information_schema` and the comments for the allowed tables only. The demo page shows the resulting schema text.
2. `SqlAssistantService` asks for `SqlQuery(reasoning, sql)` with native structured output, as in demo 6. Today's date is in the prompt, so "last 7 days" becomes `now() - interval '7 days'`.
3. `SqlGuard` parses the SQL with JSqlParser. It rejects anything other than exactly one `SELECT` (a `DELETE` is rule `not-a-select`), `SELECT … FOR UPDATE`, `SELECT INTO`, functions such as `pg_read_file`, `dblink` or `set_config`, and any table outside the allowlist; `TablesNamesFinder` also finds tables inside subqueries and CTEs. It adds `LIMIT 200` or lowers a larger limit. A violation is a `GuardrailViolationException`, so it becomes the same 400 problem detail as demo 2, plus the SQL the model wrote.
4. The query runs through `JdbcClient` in a read-only `TransactionTemplate` that also sets `SET TRANSACTION READ ONLY` and `SET LOCAL statement_timeout = '3s'`. A write that got past the guard would still fail with "cannot execute DELETE in a read-only transaction"; `TextToSqlIT` checks exactly that.
5. If Postgres rejects the query (a wrong column, a type mismatch), the error and the failed SQL go back to the model once. The UI shows both attempts.
6. A second, short call writes the answer from at most 50 result rows. The model never sees data it didn't query.

### Design decisions and lessons

- In production, step 4 would also use a dedicated read-only database role, ideally on a replica. The demo shares one connection pool, so the transaction settings do that job.
- The allowlist matters as much as read-only access. "Show all rows of `spring_ai_chat_memory`" can't damage the database, but it would expose other people's conversations. The guard blocks it.
- Models like `SELECT *` over joins. A joined result has several columns named `id` or `status`; keyed by name, later columns silently overwrote earlier ones and the table showed wrong values. Repeated names are now numbered (`status_2`).
- Asked vaguely for "the chat memory table", the 4B model once avoided the forbidden table, joined the allowed ones instead and described the result as chat memory. A guard can stop forbidden access but can't make the answer honest, which is why the page always shows the SQL.

**In the code:** `analytics/SqlAssistantService.java`, `analytics/SqlGuard.java`, `analytics/SchemaCatalog.java`, `db/migration/V3__analytics_comments.sql`, `test/…/SqlGuardTest.java`, `test/…/TextToSqlIT.java`

---

## 11. Semantic caching

*Use case: employees ask the same policy questions in different words; repeats are answered from the cache.*

### The idea

LLM calls are slow and paid per token, and real traffic repeats itself: "How many leave days can I carry over?" arrives every week in a dozen phrasings. A normal cache keyed by the exact text misses all of them. A **semantic cache** keys on meaning. It embeds the question, looks for an earlier question whose embedding is close enough, and returns that answer without retrieval or a model call.

The design turns on one number, the **similarity threshold**:
- Too low, and a *different* question gets someone else's answer. That is worse than a slow answer.
- Too high, and genuine rewordings miss, so the cache saves little.

```mermaid
flowchart TB
  Q["Question"] --> CA["SemanticCacheAdvisor · first in the RAG ChatClient<br/>embed · nearest cached question<br/>same feature, scope, model · under 24 h old"]
  CA -- "similarity ≥ 0.95 · hit" --> H["Cached answer + citations<br/>about 0.1 s · no tokens"]
  CA -- "below 0.95 · miss" --> R["RAG pipeline + model<br/>demo 3 · 4–5 s"]
  R --> S[("Store the question and answer<br/>pgvector table semantic_cache")]
  I["Document ingested or deleted"] -. "clears the RAG entries" .-> S
```

### Behind the scenes

1. `SemanticCacheService` owns a second pgvector table, `semantic_cache`, built with `PgVectorStore.builder(...)` inside the service. Spring Boot's auto-configured store for the handbook stays as it is.
2. An entry's text is the question. Its metadata holds the answer, the citations as JSON, the feature, a scope, the model, `createdAt`, and the original latency and token count. Spring AI normally embeds the metadata along with the text, which made even an identical question score only 0.71, so each entry gets a content formatter that embeds the question alone.
3. `SemanticCacheAdvisor` is a `CallAdvisor` at order −100, ahead of the RAG advisor (order 0) in `PolicyQaService`'s ChatClient. It searches for the single nearest entry, filtered on `feature`, `scope`, `model` and `createdAt` (the 24 h TTL).
4. **Hit:** the advisor returns a response built from the cached answer and puts the cached citations back into the response context as `DOCUMENT_CONTEXT`, so `PolicyQaService` builds its citation list exactly as for a live answer. Retrieval and the model call never run.
5. **Miss:** the advisor calls the rest of the chain, then stores the question, answer and citations. Either way the response carries a `CacheInfo`, which the RAG page shows as "served from semantic cache" or "cache miss".
6. The scope is the category filter plus top-k and threshold (`ALL|k=4|t=0.55`), so an answer retrieved under one filter is never served under another. The evaluation in demo 9 bypasses the cache; otherwise it would grade cached answers.
7. `IngestionService` clears all RAG entries when a document is ingested or deleted, so an answer can't outlive its source.
8. Counters `acme.cache.lookups{feature, result}` and `acme.cache.tokens.saved` feed two Grafana panels: hit rate and tokens saved.

### Choosing the threshold: measured, not guessed

The cached question was "How many leave days can I carry over to next year?". With `nomic-embed-text`, these were the similarities of other questions to it:

| Question | Same meaning? | Similarity | At 0.90 | At 0.95 |
|---|---|---|---|---|
| …carry over **into** next year? | yes | 0.990 | hit | hit |
| …carry **forward** to next year? | yes | 0.970 | hit | hit |
| How many leave days can I **take** next year? | **no** | 0.936 | **wrong answer** | miss |
| How many **vacation** days can I carry over…? | yes | 0.911 | hit | miss |
| How many sick days are fully paid? | no | 0.684 | miss | miss |

At 0.90 the near miss (same words, different question) gets the carry-over answer. The default of 0.95 gives up the synonym to keep answers correct. The cache page has a slider that replays this table at any threshold.

### Design decisions and lessons

- Only stateless answers are cached. Chat with memory, helpdesk actions and anything personal or permission-dependent must never come from a shared cache, so the advisor is attached to the RAG feature only.
- Thresholds belong to an embedding model. A different model (for example `text-embedding-3-small`) gives different numbers, so measure again after switching.
- A semantic cache pays off on expensive, repetitive traffic such as FAQs, policy questions and support. For one-off questions it only adds an embedding call.
- Providers' *prompt caching* is a different tool. It reuses the processing of an identical prompt prefix and makes every call with the same system prompt cheaper, but it still calls the model; a semantic cache skips the call.

**In the code:** `cache/SemanticCacheService.java`, `cache/SemanticCacheAdvisor.java`, `cache/CacheController.java`, `rag/PolicyQaService.java`, `rag/IngestionService.java`, `test/…/SemanticCacheAdvisorTest.java`, `test/…/SemanticCacheIT.java`

---

## 12. Multi-agent systems with A2A

*Use case: the helpdesk agent asks the procurement team's agent to buy a replacement laptop.*

### The idea

A large company won't run one giant agent. Each team builds agents for its own domain, with its own tools, data, model and release cycle, and those agents need to work together across team boundaries. **A2A (Agent2Agent)** is an open protocol for that. Google started it in April 2025, and it is now developed under the Linux Foundation. It complements MCP:

| | MCP (demo 7) | A2A (this demo) |
|---|---|---|
| Connects | an AI app to **tools and data** | an agent to **another agent** |
| Who decides | the caller's model picks every tool call | the remote agent plans and acts on its own |
| On the wire | tool schemas, arguments, results | a message in, a **task** out |
| The caller sees | every tool | only the agent card; prompt, tools and model stay private |

The building blocks:
- **Agent card.** A JSON document at `/.well-known/agent-card.json` with the agent's name, endpoint, transport, capabilities and **skills** with examples. This is how agents find each other.
- **Message.** What a caller sends, made of **parts**: text, files or structured data.
- **Task.** The unit of work, with a lifecycle: `submitted → working → completed`, or `input-required`, `failed`, `rejected`, `canceled`. Its **history** records the status messages and its **artifacts** carry the results.
- **Transport.** JSON-RPC 2.0 over HTTP (`message/send`, `tasks/get`, `tasks/cancel`), with optional streaming and push notifications.

```mermaid
flowchart TB
  U["IT supporter"] --> H["Helpdesk agent · ai-app :8080<br/>demo 4 tools + requestHardwarePurchase"]
  H -- "proposes the purchase" --> AP["Human approval<br/>it spends budget"]
  AP -- "approved" --> CL["ProcurementAgentClient<br/>A2A Java SDK · JSON-RPC"]
  CL -- "1 · GET agent card" --> P["Procurement agent · :8082<br/>its own prompt, tools and model"]
  CL == "2 · message/send" ==> P
  P == "task: state · history · artifacts" ==> CL
```

### Behind the scenes: the procurement agent

1. `procurement-agent` is a separate Spring Boot app with `spring-ai-a2a-server-autoconfigure`. It needs two beans: an `AgentCard` (in `AgentConfig`) and an `AgentExecutor` (`ProcurementAgentExecutor`). The library serves the card, accepts `message/send` at `/` and keeps tasks in memory.
2. The A2A SDK calls `execute` for every message. The executor marks the task `submitted` and checks, in code, that the caller named the paying department. If not, the task stops in **`input-required`** with a question, before any model call. The caller answers with another `message/send` that carries the same `taskId`, and the executor runs again with the task history.
3. Then an ordinary Spring AI tool-calling agent runs with two tools. `searchCatalog` lists the approved hardware and who each item is for. `createPurchaseRequest` computes the total, checks the department's quarterly budget, and either raises the request or refuses with the numbers. Every step publishes a `working` status message, which gives the caller a timeline in `task.history`.
4. The result is two **artifacts**: a text summary and, when a request was raised, a **data part** with the purchase request as JSON, so the calling agent doesn't have to parse prose. The summary is written from the ledger, not taken from the model's reply (see the lessons below).

### Behind the scenes: the helpdesk side

1. The helpdesk agent has a new tool, `requestHardwarePurchase(username, need)`, marked `@RequiresApproval` like the password reset in demo 4. The agent proposes it, a human approves, and only then does it run.
2. The tool looks up the employee's department and calls `ProcurementAgentClient`, which uses the official A2A Java SDK. The client reads the agent card on first use, so ai-app starts without the other agent, and sends a blocking `message/send` through the SDK's `JSONRPCTransport`.
3. The task's summary and data go back to the helpdesk model as the tool result, and the helpdesk agent answers the user. A small wire tap around the SDK's HTTP client keeps the raw JSON-RPC request and response for the demo page.
4. If the procurement agent is down, the A2A page gets a 503 problem detail with a hint to start it, and the helpdesk tool tells its model that nothing was ordered.

### Design decisions and lessons

Getting a 4B local model to run this flow reliably taught the central lesson of agent-to-agent work: **whatever other agents rely on must be enforced in code, not requested in the prompt.**

- Asked to "order a laptop for tchen", the model made up a paying department and raised a request. The department is now checked in code before the model runs, and a missing one becomes `input-required`.
- It computed 3 × 1350 EUR as 3000 EUR, and with a separate `checkBudget` tool it sometimes stopped after the check. The total and the budget rule now live inside `createPurchaseRequest`.
- Its summaries misquoted totals and once announced "PR-7892 pending approval" when nothing had been raised. Other agents act on that text, so the summary is now built from the ledger, and a reply that claims a purchase request the ledger doesn't have is discarded.
- Once it searched the catalog ten times in a row. The tool result now says what to do next and notices repeats.
- The helpdesk agent sees none of this, which is the point of A2A: the procurement team can change its prompt, tools or model without the helpdesk team noticing, as long as the card and the task format stay the same.
- Production A2A also needs authentication (the agent card declares security schemes such as OAuth 2 or API keys), durable task storage instead of memory, and streaming or push notifications for long-running tasks.

**In the code:** `procurement-agent/…/ProcurementAgentExecutor.java`, `procurement-agent/…/ProcurementTools.java`, `procurement-agent/…/AgentConfig.java`, `ai-app/…/a2a/ProcurementAgentClient.java`, `ai-app/…/helpdesk/HelpdeskTools.java`, `procurement-agent/test/…/A2AProtocolTest.java`

---

## 13. Model gateway: routing, fallback and budgets

*Use case: Acme's internal AI gateway. Every team's requests go through one place that picks the model, survives outages and keeps each team inside its daily token budget.*

### The idea

Once several teams use AI, three questions come up that no single feature can answer:
- **Which model?** Sending everything to the biggest model is simple and expensive. Most traffic (lookups, short answers, rewording) is answered just as well by a small model at a fraction of the cost and latency.
- **What if it's down?** Model servers time out, get rate-limited, or have the model unloaded. A single dependency means a single point of failure.
- **Who pays?** Without per-team accounting and limits, one runaway script spends the month's budget.

A **model gateway** answers all three in one place, in front of the models. Features depend on the gateway, not on a model, so tiers, prices and limits are configuration.

```mermaid
flowchart TB
  R["Request<br/>team + prompt"] --> RT["TierRouter<br/>rules or LLM"]
  RT -- "short · direct" --> FT["FAST tier<br/>small model · cheap"]
  RT -- "analysis · code · long" --> ST["STRONG tier<br/>large model · pricey"]
  FT & ST --> B["TokenBudgetAdvisor<br/>over budget → 429<br/>cap maxTokens · book usage"]
  B --> M["Model server"]
  M -- "error / timeout" --> FB["Fallback: other tier<br/>circuit open 30 s"]
  B --> U[("ai_usage<br/>tokens · cost per team")]
```

### Behind the scenes

1. `ModelGateway.ask(team, prompt, tier)` asks `TierRouter` for a tier unless the caller chose one. The **rules** router (default) sends a prompt to the strong tier when it is long (over 700 characters), contains code, asks for analysis (compare, trade-offs, recommend, step by step…) or asks three or more questions; everything else goes to the fast tier. The reason is returned, so routing is explainable. With `acme.gateway.router=llm`, the fast model classifies the request with structured output instead, and the rules take over if that call fails.
2. The gateway calls the chosen tier with `.options(ChatOptions.builder().model(...))` and the team and tier as advisor parameters. Tier models and prices come from `acme.gateway.fast` / `strong`.
3. `TokenBudgetAdvisor` runs inside that call. It estimates the prompt's tokens and compares them with the team's remaining daily budget from `ai_usage`. If the team can't afford the prompt plus a minimal answer, it throws `BudgetExceededException` **before any model call**, which becomes HTTP 429 with `Retry-After` (midnight UTC). Otherwise it caps `maxTokens` at the smaller of the tier's limit and what the team can still afford, so one long answer can't overshoot.
4. After the call, the advisor books the provider-reported token usage (or an estimate when the server reports none) and the cost at the tier's prices into `ai_usage`, and returns a `Booking` in the response context.
5. If the call fails (an exception from the model client, a timeout, a model that isn't loaded), the gateway records the attempt, **opens the circuit** for that tier for 30 seconds and retries on the other tier. While a circuit is open, the tier is skipped without waiting for another timeout. A budget rejection is never retried on another tier: it is a policy decision, not a fault.
6. The response lists every attempt (tier, model, outcome, error, time), the routing decision and the booking. Counters `acme.gateway.calls{tier, outcome}`, `acme.gateway.fallbacks{from, to}` and `acme.gateway.rejected{reason}` go to Prometheus like the other metrics.

The UI has a **Simulate outage** switch per tier to show fallback and the circuit breaker without stopping LM Studio, and the marketing team has a 3,000-token budget so the 429 is a few clicks away.

### Design decisions and lessons

- Default local tiers are `qwen3-1.7b` (fast) and `qwen3-4b` (strong). On a 4 GB GPU LM Studio swaps models on demand, so the first call to a tier is slow. With the `openai` profile, set `OPENAI_FAST_MODEL` and `OPENAI_STRONG_MODEL` and the real prices.
- Token estimates (4 characters per token) are only for the up-front check and for servers that report no usage. A tokenizer library such as JTokkit gives exact counts for a known model.
- Budgets here are per team and per day, kept in Postgres. Real gateways add per-user limits, requests-per-minute rate limits and monthly money budgets; the advisor is the place for them.
- Dedicated gateways (LiteLLM, Portkey, Kong AI Gateway, cloud API gateways) do the same as a separate service. Doing it in-app with an advisor keeps the demo self-contained and shows the moving parts.

**In the code:** `gateway/ModelGateway.java`, `gateway/TierRouter.java`, `gateway/TokenBudgetAdvisor.java`, `gateway/UsageLedger.java`, `gateway/GatewayController.java`, `db/migration/V4__gateway_usage.sql`, `test/…/ModelGatewayIT.java`, `test/…/TierRouterTest.java`

---

## 14. Long-term memory

*Use case: Ava, the support assistant from demo 1, remembers the customer across conversations, and the customer can see and delete what she remembers.*

### The idea

Demo 1's memory is **short-term**: the messages of one conversation, replayed into each call. Start a new conversation and Ava knows nothing. **Long-term memory** is what the assistant knows *about the customer*: name, plan, devices, open problems, preferences. It is kept as short facts in its own store and brought into every new conversation.

Three things make it work in practice:
- **Selective writing.** Only durable facts are stored, not every message. A model decides, because "worth remembering" is a judgment call.
- **Updating, not just appending.** "I upgraded to Ultra" must *replace* "is on the Pro plan", or the assistant will contradict itself.
- **Control.** The customer can see every memory and delete any of them, or all (the GDPR right to erasure). Sensitive data never gets stored.

```mermaid
flowchart TB
  M["Customer message"] --> RC["Recall<br/>profile facts + similar memories<br/>this customer only"]
  RC --> SP["System prompt<br/>+ 'What you remember…'"]
  SP --> L["LLM answers<br/>+ short-term chat memory"]
  L --> X["MemoryExtractor<br/>structured output:<br/>remember · replaces · forget"]
  X --> W["Write<br/>mask PII · add / replace / delete"]
  W --> DB[("pgvector<br/>long_term_memory")]
  DB --> RC
```

### Behind the scenes

1. `MemoryAssistantService` builds a ChatClient with demo 1's system prompt and two advisors: `MessageChatMemoryAdvisor` (short-term, per conversation) and `LongTermMemoryAdvisor` (per customer).
2. **Recall**, before the call: `LongTermMemoryStore.recall` returns the customer's *profile* facts (name, plan), which matter for almost every message, plus up to 5 memories most similar to the new message (similarity ≥ 0.5). Every search is filtered on `customerId`, so a conversation can never see another customer's memories. The facts are appended to the system prompt under "What you remember about this customer… (may be outdated; the customer's own words in this conversation win)".
3. **Write**, after the call: `MemoryExtractor` sends the customer's message and the recalled facts to the model with structured output: `remember` (new or changed facts, each with a `kind` and an optional `replaces`) and `forget` (things the customer asked to be forgotten).
4. `LongTermMemoryStore.remember` masks card numbers, emails and phone numbers with demo 2's `PiiRedactor`. It then replaces the fact the model named in `replaces` (exact match, else the closest above 0.8 similarity). Without a `replaces`, a stored fact at least 0.9 similar is treated as an older wording of the same fact and replaced too. Anything else is added. Each fact is embedded on its text alone, with the bookkeeping metadata excluded, like the semantic cache.
5. "Please forget that I work from home" comes back in `forget`, and the closest matching memory is deleted. The page lists every memory with a delete button, and **Forget everything** deletes all of the customer's memories.
6. The reply carries what was recalled and what changed (added, updated with the previous text, forgotten), so the page shows memory at work on every turn.

### Design decisions and lessons

- Letting the model name the fact a new one replaces is more reliable than similarity alone. "On the Pro plan" and "upgraded to Ultra" may not be similar enough to match, while "owns an iPhone" and "owns a laptop" may be too similar. Similarity is only the fallback for near-identical rewordings.
- Extraction is one extra model call per turn, run synchronously so the demo can show its result. In production it usually runs in the background after the answer is sent.
- Memory is long-lived and is shown to the model in every later conversation, so it gets the same care as any personal data store: masked on write, scoped per customer, listable and deletable, and capped at 50 facts per customer.
- Memories belong to an embedding model like the cache: after switching models, drop `long_term_memory` (or re-embed it).

**In the code:** `memory/LongTermMemoryAdvisor.java`, `memory/LongTermMemoryStore.java`, `memory/MemoryExtractor.java`, `memory/MemoryAssistantService.java`, `memory/MemoryController.java`, `test/…/LongTermMemoryIT.java`

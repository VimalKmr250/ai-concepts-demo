-- ---------------------------------------------------------------------------
-- Model gateway (demo 13): one row per model call, for token budgets and cost reports.
-- ---------------------------------------------------------------------------
CREATE TABLE ai_usage (
    id             BIGSERIAL PRIMARY KEY,
    team           VARCHAR(40)   NOT NULL,
    tier           VARCHAR(10)   NOT NULL,
    model          VARCHAR(120)  NOT NULL,
    input_tokens   INT           NOT NULL,
    output_tokens  INT           NOT NULL,
    cost_usd       NUMERIC(12,6) NOT NULL,
    latency_ms     BIGINT        NOT NULL,
    created_at     TIMESTAMPTZ   NOT NULL DEFAULT now()
);
CREATE INDEX ai_usage_team_created_idx ON ai_usage (team, created_at);

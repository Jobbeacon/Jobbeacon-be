-- ---------- CHAT_TURN_LOG: one row per chatbot turn, for admin statistics -----------
-- The user's message and the reply are not stored; only how the turn ran.
CREATE TABLE IF NOT EXISTS chat_turn_log (
    id            UUID        NOT NULL,
    user_id       UUID,
    created_at    TIMESTAMPTZ NOT NULL DEFAULT now(),
    model         VARCHAR(100),
    outcome       VARCHAR(20) NOT NULL,
    rounds        SMALLINT    NOT NULL DEFAULT 0,
    prompt_tokens INT         NOT NULL DEFAULT 0,
    output_tokens INT         NOT NULL DEFAULT 0,
    latency_ms    INT         NOT NULL,

    CONSTRAINT pk_chat_turn_log PRIMARY KEY (id),
    -- Statistics outlive the user.
    CONSTRAINT fk_chat_turn_log_user_id
        FOREIGN KEY (user_id) REFERENCES users(id) ON DELETE SET NULL
);

CREATE INDEX IF NOT EXISTS idx_chat_turn_log_created_at ON chat_turn_log (created_at DESC);

-- ---------- CHAT_TOOL_CALL_LOG: tool calls the model made in a turn -----------
CREATE TABLE IF NOT EXISTS chat_tool_call_log (
    id           UUID         NOT NULL,
    turn_id      UUID         NOT NULL,
    seq          SMALLINT     NOT NULL,
    tool_name    VARCHAR(64)  NOT NULL,
    args         JSONB,
    success      BOOLEAN      NOT NULL,
    -- search_jobs: total matching jobs; null for other tools.
    result_count INT,
    error_code   VARCHAR(200),

    CONSTRAINT pk_chat_tool_call_log PRIMARY KEY (id),
    CONSTRAINT fk_chat_tool_call_log_turn_id
        FOREIGN KEY (turn_id) REFERENCES chat_turn_log(id) ON DELETE CASCADE
);

CREATE INDEX IF NOT EXISTS idx_chat_tool_call_log_turn_id ON chat_tool_call_log (turn_id);

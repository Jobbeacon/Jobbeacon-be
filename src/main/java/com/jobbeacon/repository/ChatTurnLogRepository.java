package com.jobbeacon.repository;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.jobbeacon.llm.ChatTurnLog;
import com.jobbeacon.llm.ChatTurnLog.ToolCallLog;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.core.namedparam.SqlParameterSource;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

@Repository
@RequiredArgsConstructor
public class ChatTurnLogRepository {

    private static final int MAX_MODEL_LENGTH = 100;
    private static final int MAX_TOOL_NAME_LENGTH = 64;
    private static final int MAX_ERROR_LENGTH = 200;

    private final NamedParameterJdbcTemplate jdbc;
    private final ObjectMapper objectMapper;

    @Transactional
    public void save(ChatTurnLog log) {
        jdbc.update("""
                insert into chat_turn_log
                    (id, user_id, created_at, model, outcome, rounds, prompt_tokens, output_tokens, latency_ms,
                     ungrounded_links)
                values
                    (:id, :userId, :createdAt, :model, :outcome, :rounds, :promptTokens, :outputTokens, :latencyMs,
                     :ungroundedLinks)
                """, new MapSqlParameterSource()
                .addValue("id", log.id())
                .addValue("userId", log.userId())
                .addValue("createdAt", Timestamp.from(log.createdAt()))
                .addValue("model", truncate(log.model(), MAX_MODEL_LENGTH))
                .addValue("outcome", log.outcome())
                .addValue("rounds", log.rounds())
                .addValue("promptTokens", clampInt(log.promptTokens()))
                .addValue("outputTokens", clampInt(log.outputTokens()))
                .addValue("latencyMs", clampInt(log.latencyMs()))
                .addValue("ungroundedLinks", Math.max(0, log.ungroundedLinks())));

        if (log.toolCalls().isEmpty()) {
            return;
        }
        List<SqlParameterSource> rows = new ArrayList<>(log.toolCalls().size());
        for (int i = 0; i < log.toolCalls().size(); i++) {
            ToolCallLog call = log.toolCalls().get(i);
            rows.add(new MapSqlParameterSource()
                    .addValue("id", UUID.randomUUID())
                    .addValue("turnId", log.id())
                    .addValue("seq", i)
                    .addValue("toolName", truncate(call.toolName(), MAX_TOOL_NAME_LENGTH))
                    .addValue("args", toJson(call))
                    .addValue("success", call.success())
                    .addValue("resultCount", call.resultCount())
                    .addValue("errorCode", truncate(call.errorCode(), MAX_ERROR_LENGTH)));
        }
        jdbc.batchUpdate("""
                insert into chat_tool_call_log (id, turn_id, seq, tool_name, args, success, result_count, error_code)
                values (:id, :turnId, :seq, :toolName, cast(:args as jsonb), :success, :resultCount, :errorCode)
                """, rows.toArray(SqlParameterSource[]::new));
    }

    /** Deletes turns created before {@code before}; their tool calls go with them. */
    @Transactional
    public int deleteOlderThan(Instant before) {
        return jdbc.update("delete from chat_turn_log where created_at < :before",
                new MapSqlParameterSource("before", Timestamp.from(before)));
    }

    private String toJson(ToolCallLog call) {
        if (call.args() == null || call.args().isEmpty()) {
            return null;
        }
        try {
            return objectMapper.writeValueAsString(call.args());
        } catch (JsonProcessingException exception) {
            return null;
        }
    }

    private static String truncate(String value, int maxLength) {
        if (value == null || value.length() <= maxLength) {
            return value;
        }
        return value.substring(0, maxLength);
    }

    private static int clampInt(long value) {
        return (int) Math.max(0, Math.min(Integer.MAX_VALUE, value));
    }
}

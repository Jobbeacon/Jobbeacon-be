package com.jobbeacon.repository.admin;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.jobbeacon.dto.response.admin.AdminChatStatsResponse.ModelStat;
import com.jobbeacon.dto.response.admin.AdminChatStatsResponse.Summary;
import com.jobbeacon.dto.response.admin.AdminChatStatsResponse.ToolStat;
import com.jobbeacon.dto.response.admin.AdminChatStatsResponse.ValueCount;
import com.jobbeacon.dto.response.admin.AdminChatStatsResponse.ZeroResultSearch;
import com.jobbeacon.utils.AdminTime;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

import java.time.Instant;
import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Chatbot statistics over chat_turn_log and chat_tool_call_log. */
@Repository
@RequiredArgsConstructor
public class AdminChatStatsQueryRepository {

  public static final String SEARCH_TOOL = "search_jobs";

  /** Outcomes counted as a failed turn. */
  public static final Set<String> FAILED_OUTCOMES = Set.of("error", "fallback");

  /** Messages rejected by the daily limit: no Gemini call, so left out of latency. */
  public static final String LIMITED_OUTCOME = "limited";

  /** Search arguments that only page or order the same search. */
  private static final String PAGING_KEYS = "array['page', 'size', 'sortBy']";

  /** A search_jobs call that starts a search, not one that asks for the next page. */
  private static final String NEW_SEARCH = """
      c.tool_name = :tool
      and case when jsonb_typeof(c.args -> 'page') = 'number' then (c.args ->> 'page')::numeric <= 1 else true end
      """;

  private static final TypeReference<Map<String, Object>> MAP = new TypeReference<>() {
  };

  private final NamedParameterJdbcTemplate jdbc;
  private final ObjectMapper objectMapper;

  public record DayRow(LocalDate date, long turns, long users, long failedTurns) {
  }

  public Summary summary(Instant from) {
    return jdbc.queryForObject("""
        select count(*) as turns,
               count(distinct t.user_id) as users,
               count(*) filter (where t.outcome in (:failed)) as failed,
               (select count(*) from chat_tool_call_log c join chat_turn_log ct on ct.id = c.turn_id
                where ct.created_at >= :from) as tool_calls,
               round(avg(t.latency_ms) filter (where t.outcome <> :limited)) as avg_latency,
               round(percentile_cont(0.95) within group (order by t.latency_ms)
                   filter (where t.outcome <> :limited)) as p95_latency,
               coalesce(sum(t.prompt_tokens), 0) as prompt_tokens,
               coalesce(sum(t.output_tokens), 0) as output_tokens,
               coalesce(sum(t.ungrounded_links), 0) as ungrounded_links,
               count(*) filter (where t.ungrounded_links > 0) as ungrounded_turns
        from chat_turn_log t
        where t.created_at >= :from
        """, params(from), (rs, i) -> new Summary(
        rs.getLong("turns"),
        rs.getLong("users"),
        rs.getLong("failed"),
        rs.getLong("tool_calls"),
        AdminSql.longOrNull(rs, "avg_latency"),
        AdminSql.longOrNull(rs, "p95_latency"),
        rs.getLong("prompt_tokens"),
        rs.getLong("output_tokens"),
        rs.getLong("ungrounded_links"),
        rs.getLong("ungrounded_turns")));
  }

  public Map<String, Long> outcomes(Instant from) {
    Map<String, Long> outcomes = new LinkedHashMap<>();
    jdbc.query("""
        select t.outcome, count(*) as n from chat_turn_log t
        where t.created_at >= :from
        group by t.outcome order by n desc
        """, params(from), rs -> {
      outcomes.put(rs.getString("outcome"), rs.getLong("n"));
    });
    return outcomes;
  }

  public List<DayRow> daily(Instant from) {
    return jdbc.query("""
        select (t.created_at at time zone '%s')::date as day,
               count(*) as turns,
               count(distinct t.user_id) as users,
               count(*) filter (where t.outcome in (:failed)) as failed
        from chat_turn_log t
        where t.created_at >= :from
        group by 1
        """.formatted(AdminTime.ZONE_ID), params(from), (rs, i) -> new DayRow(
        rs.getObject("day", LocalDate.class),
        rs.getLong("turns"),
        rs.getLong("users"),
        rs.getLong("failed")));
  }

  public List<ToolStat> tools(Instant from) {
    return jdbc.query("""
        select c.tool_name,
               count(*) as calls,
               count(*) filter (where not c.success) as failures,
               count(*) filter (where c.result_count = 0) as zero_results
        from chat_tool_call_log c join chat_turn_log t on t.id = c.turn_id
        where t.created_at >= :from
        group by c.tool_name
        order by calls desc
        """, params(from), (rs, i) -> new ToolStat(
        rs.getString("tool_name"),
        rs.getLong("calls"),
        rs.getLong("failures"),
        rs.getLong("zero_results")));
  }

  public List<ModelStat> models(Instant from) {
    return jdbc.query("""
        select t.model,
               count(*) as turns,
               round(avg(t.latency_ms)) as avg_latency,
               round(avg(t.prompt_tokens)) as avg_prompt,
               round(avg(t.output_tokens)) as avg_output
        from chat_turn_log t
        where t.created_at >= :from and t.model is not null
        group by t.model
        order by turns desc
        """, params(from), (rs, i) -> new ModelStat(
        rs.getString("model"),
        rs.getLong("turns"),
        rs.getLong("avg_latency"),
        rs.getLong("avg_prompt"),
        rs.getLong("avg_output")));
  }

  /**
   * Most used values of one search_jobs argument, an array or a single string. Values differing only in case
   * or surrounding spaces count together.
   */
  public List<ValueCount> topSearchValues(Instant from, String argument, int limit) {
    return jdbc.query("""
        select min(v.value) as value, count(*) as n
        from chat_tool_call_log c
        join chat_turn_log t on t.id = c.turn_id
        cross join lateral (
            select trim(e) as value
            from jsonb_array_elements_text(
                case when jsonb_typeof(c.args -> cast(:argument as text)) = 'array' then c.args -> cast(:argument as text) else '[]'::jsonb end
            ) e
            union all
            select trim(c.args ->> cast(:argument as text)) where jsonb_typeof(c.args -> cast(:argument as text)) = 'string'
        ) v
        where t.created_at >= :from and v.value <> '' and %s
        group by lower(v.value)
        order by n desc, value
        limit :limit
        """.formatted(NEW_SEARCH), params(from).addValue("argument", argument).addValue("limit", limit),
        (rs, i) -> new ValueCount(rs.getString("value"), rs.getLong("n")));
  }

  /** New searches that matched no job, grouped by their filters, the most frequent first. */
  public List<ZeroResultSearch> zeroResultSearches(Instant from, int limit) {
    return jdbc.query("""
        select (c.args - %s)::text as filters, count(*) as n, max(t.created_at) as last_at
        from chat_tool_call_log c join chat_turn_log t on t.id = c.turn_id
        where t.created_at >= :from and c.result_count = 0 and c.args is not null and %s
        group by c.args - %s
        order by n desc, last_at desc
        limit :limit
        """.formatted(PAGING_KEYS, NEW_SEARCH, PAGING_KEYS), params(from).addValue("limit", limit),
        (rs, i) -> new ZeroResultSearch(
            readMap(rs.getString("filters")),
            rs.getLong("n"),
            AdminSql.instant(rs, "last_at")));
  }

  private MapSqlParameterSource params(Instant from) {
    return new MapSqlParameterSource()
        .addValue("from", AdminSql.ts(from))
        .addValue("failed", FAILED_OUTCOMES)
        .addValue("limited", LIMITED_OUTCOME)
        .addValue("tool", SEARCH_TOOL);
  }

  private Map<String, Object> readMap(String json) {
    try {
      return json == null ? Map.of() : objectMapper.readValue(json, MAP);
    } catch (JsonProcessingException exception) {
      return Map.of();
    }
  }
}

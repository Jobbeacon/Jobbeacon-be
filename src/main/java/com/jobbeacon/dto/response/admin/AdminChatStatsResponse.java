package com.jobbeacon.dto.response.admin;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;

/** Chatbot usage over the last {@code days} days, from chat_turn_log. */
public record AdminChatStatsResponse(
    LocalDate today,
    int days,
    Summary summary,
    Map<String, Long> outcomes,
    List<DayStat> daily,
    List<ToolStat> tools,
    List<ModelStat> models,
    SearchFilters searchFilters,
    List<ZeroResultSearch> zeroResultSearches
) {

  /**
   * @param failedTurns turns ending in an error or the fallback reply
   * @param ungroundedLinks links taken out of replies because no tool result backed them
   * @param p95LatencyMs null when there was no turn
   */
  public record Summary(
      long turns,
      long users,
      long failedTurns,
      long toolCalls,
      Long avgLatencyMs,
      Long p95LatencyMs,
      long promptTokens,
      long outputTokens,
      long ungroundedLinks,
      long turnsWithUngroundedLinks
  ) {
  }

  public record DayStat(LocalDate date, long turns, long users, long failedTurns) {
  }

  /** @param zeroResults search_jobs calls that matched no job */
  public record ToolStat(String name, long calls, long failures, long zeroResults) {
  }

  public record ModelStat(String model, long turns, long avgLatencyMs, long avgPromptTokens, long avgOutputTokens) {
  }

  /** What users searched for most in new searches (page 1) of search_jobs. */
  public record SearchFilters(
      List<ValueCount> provinces,
      List<ValueCount> categories,
      List<ValueCount> skills,
      List<ValueCount> keywords
  ) {
  }

  public record ValueCount(String value, long count) {
  }

  /** @param filters arguments of the search, without page, size and sortBy */
  public record ZeroResultSearch(Map<String, Object> filters, long count, Instant lastAt) {
  }
}

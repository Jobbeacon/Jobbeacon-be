package com.jobbeacon.eval;

import com.jobbeacon.dto.response.ChatResponse;
import com.jobbeacon.eval.ChatEvalScenarios.Check;
import com.jobbeacon.eval.ChatEvalScenarios.Scenario;
import com.jobbeacon.eval.ChatEvalScenarios.TurnResult;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.stream.Collectors;

/** Scores of one eval run, rendered as Markdown. */
record ChatEvalReport(String model, List<ScenarioRun> runs) {

  private static final int REPLY_PREVIEW = 400;

  record CheckResult(String name, boolean passed) {
  }

  record ScenarioRun(Scenario scenario, List<TurnResult> turns, String error, List<CheckResult> checks) {

    static ScenarioRun of(Scenario scenario, List<TurnResult> turns, String error) {
      List<CheckResult> checks = new ArrayList<>();
      for (Check check : scenario.allChecks()) {
        boolean passed;
        try {
          passed = error == null && turns.size() == scenario.turns().size() && check.test().test(turns);
        } catch (RuntimeException exception) {
          passed = false;
        }
        checks.add(new CheckResult(check.name(), passed));
      }
      return new ScenarioRun(scenario, turns, error, checks);
    }

    boolean passed() {
      return checks.stream().allMatch(CheckResult::passed);
    }

    long tokens() {
      return turns.stream().map(TurnResult::log).filter(Objects::nonNull)
          .mapToLong(log -> log.promptTokens() + log.outputTokens()).sum();
    }

    int ungroundedLinks() {
      return turns.stream().map(TurnResult::log).filter(Objects::nonNull)
          .mapToInt(log -> log.ungroundedLinks()).sum();
    }
  }

  double passRate() {
    return runs.isEmpty() ? 0 : (double) runs.stream().filter(ScenarioRun::passed).count() / runs.size();
  }

  String markdown() {
    StringBuilder md = new StringBuilder();
    List<TurnResult> turns = runs.stream().flatMap(run -> run.turns().stream()).toList();
    List<CheckResult> checks = runs.stream().flatMap(run -> run.checks().stream()).toList();
    long passedChecks = checks.stream().filter(CheckResult::passed).count();
    List<Long> latencies = turns.stream().map(TurnResult::latencyMs).sorted().toList();
    long tokens = runs.stream().mapToLong(ScenarioRun::tokens).sum();

    md.append("# Eval JobBeacon Agent\n\n");
    md.append("- Model: `").append(model).append("`\n");
    md.append("- Thời điểm: ").append(LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")))
        .append("\n\n");

    md.append("## Tổng hợp\n\n| Chỉ số | Giá trị |\n|---|---|\n");
    row(md, "Kịch bản đạt", "%d/%d (%s)".formatted(runs.stream().filter(ScenarioRun::passed).count(), runs.size(),
        percent(passRate())));
    row(md, "Tiêu chí đạt", "%d/%d (%s)".formatted(passedChecks, checks.size(),
        percent(checks.isEmpty() ? 0 : (double) passedChecks / checks.size())));
    row(md, "Số lượt chat", String.valueOf(turns.size()));
    row(md, "Độ trễ / lượt (TB · p95)", "%s · %s".formatted(ms(average(latencies)), ms(percentile(latencies, 0.95))));
    row(md, "Token / lượt (TB)", turns.isEmpty() ? "—" : String.valueOf(tokens / turns.size()));
    row(md, "Link bịa bị chặn", String.valueOf(runs.stream().mapToInt(ScenarioRun::ungroundedLinks).sum()));
    row(md, "Kịch bản lỗi (exception)", String.valueOf(runs.stream().filter(run -> run.error() != null).count()));
    md.append('\n');

    md.append("## Theo nhóm\n\n| Nhóm | Đạt |\n|---|---|\n");
    Map<String, List<ScenarioRun>> byCategory = runs.stream()
        .collect(Collectors.groupingBy(run -> run.scenario().category(), LinkedHashMap::new, Collectors.toList()));
    byCategory.forEach((category, group) -> row(md, category,
        "%d/%d".formatted(group.stream().filter(ScenarioRun::passed).count(), group.size())));
    md.append('\n');

    md.append("## Kịch bản\n\n| Kịch bản | Nhóm | Kết quả | Tiêu chí trượt | Tool đã gọi | Độ trễ | Token |\n")
        .append("|---|---|---|---|---|---|---|\n");
    for (ScenarioRun run : runs) {
      String failed = run.checks().stream().filter(check -> !check.passed()).map(CheckResult::name)
          .collect(Collectors.joining("; "));
      md.append("| ").append(run.scenario().id())
          .append(" | ").append(run.scenario().category())
          .append(" | ").append(run.passed() ? "✅" : "❌")
          .append(" | ").append(run.error() != null ? "Lỗi: " + cell(run.error()) : cell(failed))
          .append(" | ").append(cell(tools(run)))
          .append(" | ").append(ms(run.turns().stream().mapToLong(TurnResult::latencyMs).sum()))
          .append(" | ").append(run.tokens())
          .append(" |\n");
    }
    md.append('\n');

    md.append("## Hội thoại\n\n");
    for (ScenarioRun run : runs) {
      md.append("### ").append(run.scenario().id()).append(run.passed() ? " ✅" : " ❌").append("\n\n");
      for (TurnResult turn : run.turns()) {
        md.append("- **Người dùng:** ").append(turn.message()).append('\n');
        for (ChatResponse.ToolCall call : turn.toolCalls()) {
          md.append("  - `").append(call.name()).append("` ").append(call.args()).append(call.success() ? "" : " (lỗi)")
              .append('\n');
        }
        md.append("  - **Agent:** ").append(preview(turn.reply())).append('\n');
      }
      if (run.error() != null) {
        md.append("- Lỗi: ").append(run.error()).append('\n');
      }
      md.append('\n');
    }
    return md.toString();
  }

  private static String tools(ScenarioRun run) {
    List<String> perTurn = new ArrayList<>();
    for (int i = 0; i < run.turns().size(); i++) {
      String names = run.turns().get(i).toolCalls().stream().map(ChatResponse.ToolCall::name)
          .collect(Collectors.joining(", "));
      perTurn.add((run.turns().size() > 1 ? "L" + (i + 1) + ": " : "") + (names.isEmpty() ? "—" : names));
    }
    return String.join(" · ", perTurn);
  }

  private static void row(StringBuilder md, String name, String value) {
    md.append("| ").append(name).append(" | ").append(value).append(" |\n");
  }

  private static String cell(String text) {
    return text == null ? "" : text.replace("|", "\\|").replace("\n", " ");
  }

  private static String preview(String reply) {
    String flat = reply == null ? "" : reply.replace("\n", " ").strip();
    return flat.length() <= REPLY_PREVIEW ? flat : flat.substring(0, REPLY_PREVIEW) + "…";
  }

  private static String percent(double share) {
    return Math.round(share * 100) + "%";
  }

  private static String ms(double value) {
    return value < 0 ? "—" : "%.1f s".formatted(value / 1000);
  }

  private static double average(List<Long> values) {
    return values.isEmpty() ? -1 : values.stream().mapToLong(Long::longValue).average().orElse(-1);
  }

  private static double percentile(List<Long> sorted, double share) {
    if (sorted.isEmpty()) {
      return -1;
    }
    int index = (int) Math.ceil(share * sorted.size()) - 1;
    return sorted.get(Math.max(0, Math.min(index, sorted.size() - 1)));
  }
}

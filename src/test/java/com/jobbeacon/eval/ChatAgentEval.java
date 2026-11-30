package com.jobbeacon.eval;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.google.genai.types.Content;
import com.google.genai.types.FunctionDeclaration;
import com.jobbeacon.assistant.AssistantContextLoader;
import com.jobbeacon.client.GeminiChatClient;
import com.jobbeacon.client.GeminiClientPool;
import com.jobbeacon.client.GeminiRetryExecutor;
import com.jobbeacon.configuration.ChatStreamConfiguration.ChatStreamExecutor;
import com.jobbeacon.dto.response.ChatResponse;
import com.jobbeacon.eval.ChatEvalScenarios.Scenario;
import com.jobbeacon.eval.ChatEvalScenarios.TurnResult;
import com.jobbeacon.llm.ChatHistoryCompactor;
import com.jobbeacon.llm.ChatQuota;
import com.jobbeacon.llm.ChatSessionLock;
import com.jobbeacon.llm.ChatSessionStore;
import com.jobbeacon.llm.ChatTurnListener;
import com.jobbeacon.llm.ChatTurnLog;
import com.jobbeacon.llm.ChatTurnRecorder;
import com.jobbeacon.llm.tool.GetJobDetailTool;
import com.jobbeacon.llm.tool.GetMyProfileTool;
import com.jobbeacon.llm.tool.LlmTool;
import com.jobbeacon.llm.tool.LlmToolRegistry;
import com.jobbeacon.llm.tool.MatchJobWithCvTool;
import com.jobbeacon.llm.tool.SearchFilterValues;
import com.jobbeacon.llm.tool.SearchJobsTool;
import com.jobbeacon.llm.tool.ToolContext;
import com.jobbeacon.repository.CvProfileRepository;
import com.jobbeacon.repository.CvSkillMappingRepository;
import com.jobbeacon.repository.UserJobPreferenceRepository;
import com.jobbeacon.service.JobService;
import com.jobbeacon.service.impl.ChatbotServiceImpl;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.convert.ApplicationConversionService;
import org.springframework.context.MessageSource;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.convert.ConversionService;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.junit.jupiter.SpringJUnitConfig;

/**
 * Online evaluation of JobBeacon Agent against the real Gemini model.
 *
 * <p>The model sees the production prompt and the production tool declarations (enums read from the Liquibase
 * seed data); tools answer with fixtures ({@link ChatEvalFixtures}), so a run only measures the model and the loop.
 * Scenarios and their checks are in {@link ChatEvalScenarios}. A Markdown report goes to {@code target/chat-eval/}.
 *
 * <p>Not part of {@code mvn test} (the class name does not match the Surefire patterns) since it spends Gemini
 * quota. Run it with:
 * <pre>
 * GEMINI_API_KEY=... CHAT_EVAL_MODEL=gemini-3.5-flash-lite mvn test -Dtest=ChatAgentEval
 * </pre>
 * {@code CHAT_EVAL_ONLY=id1,id2} runs some scenarios; {@code CHAT_EVAL_MIN_PASS} (default 0.7) fails the run below
 * that share of passed scenarios; {@code CHAT_EVAL_PAUSE_MS} (default 3000) waits between scenarios.
 */
@SpringJUnitConfig(classes = {ChatAgentEval.Conversion.class, GeminiClientPool.class, GeminiRetryExecutor.class,
    GeminiChatClient.class})
@TestPropertySource(properties = {
    "app.gemini.api-key=${GEMINI_API_KEY:}",
    "app.gemini.chat-models=${CHAT_EVAL_MODEL:gemini-3.5-flash-lite}",
    "app.chat.thinking-level=${CHAT_THINKING_LEVEL:low}",
    "app.chat.max-output-tokens=1500",
    "app.chat.request-timeout=30s",
    "app.chat.retry.max-retries=3",
    "app.chat.retry.initial-delay-ms=3000",
})
@EnabledIfEnvironmentVariable(named = "GEMINI_API_KEY", matches = ".+")
class ChatAgentEval {

  private static final Path SEED_DIR = Path.of("src/main/resources/db/changelog/data");
  private static final Path REPORT_DIR = Path.of("target/chat-eval");

  /** Spring Boot's conversions ("30s" to Duration, "a,b" to List) for the plain test context. */
  @Configuration
  static class Conversion {

    @Bean
    static ConversionService conversionService() {
      return ApplicationConversionService.getSharedInstance();
    }
  }

  @Autowired
  private GeminiChatClient gemini;

  private final Map<UUID, List<Content>> sessions = new ConcurrentHashMap<>();
  private final Map<UUID, List<ChatTurnLog>> turnLogs = new ConcurrentHashMap<>();
  private final Map<UUID, ChatEvalFixtures> fixturesByUser = new ConcurrentHashMap<>();

  @Test
  void evaluate() throws Exception {
    ChatbotServiceImpl service = service(registry());
    String model = System.getenv().getOrDefault("CHAT_EVAL_MODEL", "gemini-3.5-flash-lite");
    long pauseMs = Long.parseLong(System.getenv().getOrDefault("CHAT_EVAL_PAUSE_MS", "3000"));
    double minPass = Double.parseDouble(System.getenv().getOrDefault("CHAT_EVAL_MIN_PASS", "0.7"));
    List<String> only = Optional.ofNullable(System.getenv("CHAT_EVAL_ONLY"))
        .map(value -> List.of(value.split(","))).orElse(List.of());

    List<ChatEvalReport.ScenarioRun> runs = new ArrayList<>();
    for (Scenario scenario : ChatEvalScenarios.all()) {
      if (!only.isEmpty() && !only.contains(scenario.id())) {
        continue;
      }
      runs.add(run(service, scenario));
      Thread.sleep(pauseMs);
    }

    ChatEvalReport report = new ChatEvalReport(model, runs);
    String markdown = report.markdown();
    Files.createDirectories(REPORT_DIR);
    Path file = REPORT_DIR.resolve("%s-%s.md".formatted(model,
        LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss"))));
    Files.writeString(file, markdown, StandardCharsets.UTF_8);
    System.out.println(markdown);
    System.out.println("Report: " + file.toAbsolutePath());

    assertThat(report.passRate()).as("share of passed scenarios").isGreaterThanOrEqualTo(minPass);
  }

  private ChatEvalReport.ScenarioRun run(ChatbotServiceImpl service, Scenario scenario) {
    UUID userId = UUID.randomUUID();
    ChatEvalFixtures fixtures = new ChatEvalFixtures(scenario.profile());
    fixturesByUser.put(userId, fixtures);
    List<TurnResult> turns = new ArrayList<>();
    String error = null;
    for (String message : scenario.turns()) {
      long start = System.nanoTime();
      try {
        int logsBefore = turnLogs.getOrDefault(userId, List.of()).size();
        ChatResponse response = service.runTurn(userId, message, new ChatTurnListener() {
        });
        List<ChatTurnLog> logs = turnLogs.getOrDefault(userId, List.of());
        ChatTurnLog log = logs.size() > logsBefore ? logs.getLast() : null;
        turns.add(new TurnResult(message, response.reply(), response.toolCalls(), response.jobs(),
            Duration.ofNanos(System.nanoTime() - start).toMillis(), log));
      } catch (RuntimeException exception) {
        error = exception.getClass().getSimpleName() + ": " + exception.getMessage();
        break;
      }
    }
    return ChatEvalReport.ScenarioRun.of(scenario, turns, error);
  }

  private ChatbotServiceImpl service(LlmToolRegistry registry) {
    ChatSessionStore store = mock(ChatSessionStore.class);
    when(store.generation(any())).thenReturn("0");
    when(store.load(any())).thenAnswer(invocation ->
        new ArrayList<>(sessions.getOrDefault((UUID) invocation.getArgument(0), List.of())));
    when(store.save(any(), anyString(), anyList())).thenAnswer(invocation -> {
      sessions.put(invocation.getArgument(0), new ArrayList<>(invocation.<List<Content>>getArgument(2)));
      return OptionalInt.of(0);
    });
    ChatSessionLock lock = mock(ChatSessionLock.class);
    when(lock.tryAcquire(any(), any())).thenReturn(Optional.of("lock"));
    ChatQuota quota = mock(ChatQuota.class);
    when(quota.tryConsume(any())).thenReturn(true);
    ChatTurnRecorder recorder = mock(ChatTurnRecorder.class);
    doAnswer(invocation -> {
      ChatTurnLog log = invocation.getArgument(0);
      turnLogs.computeIfAbsent(log.userId(), ignored -> new ArrayList<>()).add(log);
      return null;
    }).when(recorder).record(any());

    return new ChatbotServiceImpl(gemini, registry, store, lock, new ChatHistoryCompactor(registry), recorder, quota,
        mock(ChatStreamExecutor.class), new ObjectMapper(), mock(MessageSource.class), Duration.ofSeconds(90),
        Duration.ofSeconds(120));
  }

  /** Production declarations and compaction, fixture execution. */
  private LlmToolRegistry registry() throws IOException {
    SearchFilterValues filterValues = filterValues();
    List<LlmTool> real = List.of(
        new SearchJobsTool(mock(JobService.class), filterValues, 6, 10),
        new GetJobDetailTool(mock(JobService.class), 2000, 800),
        new GetMyProfileTool(mock(CvProfileRepository.class), mock(CvSkillMappingRepository.class),
            mock(UserJobPreferenceRepository.class)),
        new MatchJobWithCvTool(mock(AssistantContextLoader.class)));
    return new LlmToolRegistry(real.stream().<LlmTool>map(FixtureTool::new).toList(), new ObjectMapper());
  }

  private final class FixtureTool implements LlmTool {

    private final LlmTool real;

    private FixtureTool(LlmTool real) {
      this.real = real;
    }

    @Override
    public String name() {
      return real.name();
    }

    @Override
    public FunctionDeclaration declaration() {
      return real.declaration();
    }

    @Override
    public Object execute(Map<String, Object> args) {
      throw new UnsupportedOperationException();
    }

    @Override
    public Object execute(ToolContext context, Map<String, Object> args) {
      return fixturesByUser.get(context.userId()).run(real.name(), args);
    }

    @Override
    public Map<String, Object> compact(Map<String, Object> result) {
      return real.compact(result);
    }

    @Override
    public List<Map<String, Object>> jobCards(Map<String, Object> result) {
      return real.jobCards(result);
    }
  }

  private static SearchFilterValues filterValues() throws IOException {
    List<String> provinces = seedValues("001_init_province_ward.sql",
        Pattern.compile("\\('\\d{2}',\\s*'([^']+)'\\)"));
    List<String> categories = seedValues("002_category_seed.sql",
        Pattern.compile("'[0-9a-f-]{36}',\\s*'([^']+)',\\s*NULL,\\s*1,"));
    List<String> sources = List.of("topcv.vn", "itviec.com", "vietnamworks.com", "topdev.vn");
    SearchFilterValues values = mock(SearchFilterValues.class);
    when(values.provinces()).thenReturn(provinces);
    when(values.rootCategories()).thenReturn(categories);
    when(values.sources()).thenReturn(sources);
    when(values.employmentTypes()).thenReturn(SearchFilterValues.EMPLOYMENT_TYPES);
    when(values.postedWithin()).thenReturn(SearchFilterValues.POSTED_WITHIN);
    when(values.sortBy()).thenReturn(SearchFilterValues.SORT_BY);
    return values;
  }

  private static List<String> seedValues(String file, Pattern pattern) throws IOException {
    Matcher matcher = pattern.matcher(Files.readString(SEED_DIR.resolve(file), StandardCharsets.UTF_8));
    List<String> values = new ArrayList<>();
    while (matcher.find()) {
      if (!values.contains(matcher.group(1))) {
        values.add(matcher.group(1));
      }
    }
    assertThat(values).as("values parsed from " + file).isNotEmpty();
    return values;
  }
}

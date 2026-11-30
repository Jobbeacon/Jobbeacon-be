package com.jobbeacon.service.impl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.google.genai.errors.ApiException;
import com.google.genai.types.Candidate;
import com.google.genai.types.Content;
import com.google.genai.types.FunctionCall;
import com.google.genai.types.FunctionDeclaration;
import com.google.genai.types.GenerateContentResponse;
import com.google.genai.types.GenerateContentResponseUsageMetadata;
import com.google.genai.types.Part;
import com.jobbeacon.client.GeminiChatClient;
import com.jobbeacon.configuration.ChatStreamConfiguration.ChatStreamExecutor;
import com.jobbeacon.dto.request.ChatRequest;
import com.jobbeacon.dto.response.ChatResponse;
import com.jobbeacon.exception.ChatException;
import com.jobbeacon.llm.ChatHistoryCompactor;
import com.jobbeacon.llm.ChatQuota;
import com.jobbeacon.llm.ChatSessionLock;
import com.jobbeacon.llm.ChatSessionStore;
import com.jobbeacon.llm.ChatTurnListener;
import com.jobbeacon.llm.ChatTurnLog;
import com.jobbeacon.llm.ChatTurnRecorder;
import com.jobbeacon.llm.tool.LlmTool;
import com.jobbeacon.llm.tool.LlmToolRegistry;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.UUID;
import java.util.function.Supplier;
import org.assertj.core.api.InstanceOfAssertFactories;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.context.MessageSource;

/**
 * Offline harness of the agent loop: Gemini is scripted round by round, tools are fakes, Redis is mocked. Checks
 * what the loop does around the model (tool rounds, retries, grounding, quota, logging), not what the model says.
 */
class ChatbotServiceImplTest {

  private static final String MODEL = "gemini-test";
  private static final String KNOWN_JOB = "3f1c2b9a-0d4e-4a7b-9c11-2e5f6a7b8c9d";
  private static final String INVENTED_JOB = "11111111-2222-4333-8444-555555555555";

  private final UUID userId = UUID.randomUUID();
  private final GeminiChatClient gemini = mock(GeminiChatClient.class);
  private final ChatSessionStore sessionStore = mock(ChatSessionStore.class);
  private final ChatSessionLock sessionLock = mock(ChatSessionLock.class);
  private final ChatTurnRecorder recorder = mock(ChatTurnRecorder.class);
  private final ChatQuota quota = mock(ChatQuota.class);

  /** Rounds Gemini will stream, in order; each is a list of chunks or a failure. */
  private final Deque<Supplier<Iterator<GenerateContentResponse>>> rounds = new ArrayDeque<>();
  private final List<Boolean> allowToolsPerCall = new ArrayList<>();
  private final List<String> toolRuns = new ArrayList<>();
  private boolean searchFails;

  private ChatbotServiceImpl service;

  @BeforeEach
  void setUp() {
    LlmToolRegistry registry = new LlmToolRegistry(List.of(new FakeSearchTool(), new FakeDetailTool()),
        new ObjectMapper());
    service = new ChatbotServiceImpl(gemini, registry, sessionStore, sessionLock, new ChatHistoryCompactor(registry),
        recorder, quota, mock(ChatStreamExecutor.class), new ObjectMapper(), mock(MessageSource.class),
        Duration.ofSeconds(45), Duration.ofSeconds(60));

    when(quota.tryConsume(userId)).thenReturn(true);
    when(sessionLock.tryAcquire(eq(userId), any())).thenReturn(Optional.of("lock"));
    when(sessionStore.generation(userId)).thenReturn("0");
    when(sessionStore.load(userId)).thenAnswer(invocation -> new ArrayList<Content>());
    when(sessionStore.save(eq(userId), anyString(), anyList())).thenReturn(OptionalInt.of(42));
    when(gemini.streamWithTools(anyString(), anyList(), anyList(), anyBoolean(), any())).thenAnswer(invocation -> {
      allowToolsPerCall.add(invocation.getArgument(3));
      Supplier<Iterator<GenerateContentResponse>> round = rounds.poll();
      if (round == null) {
        throw new AssertionError("Gemini was called more often than scripted");
      }
      GeminiChatClient.ChatStream stream = mock(GeminiChatClient.ChatStream.class);
      when(stream.iterator()).thenAnswer(ignored -> round.get());
      return stream;
    });
  }

  @Test
  void runsTheToolThenAnswersAndLogsTheTurn() {
    scriptCall("search_jobs", Map.of("skills", List.of("Java"), "province", List.of("Hà Nội")));
    scriptText("Có 1 tin phù hợp, nổi bật là [**Java Dev**](/jobs/" + KNOWN_JOB + ").");
    List<List<Map<String, Object>>> cards = new ArrayList<>();
    List<String> toolEvents = new ArrayList<>();

    ChatResponse response = service.runTurn(userId, "Tìm việc Java ở Hà Nội", new ChatTurnListener() {
      @Override
      public void onToolCall(String name, Map<String, Object> args) {
        toolEvents.add(name);
      }

      @Override
      public void onJobs(List<Map<String, Object>> jobs) {
        cards.add(jobs);
      }
    });

    assertThat(response.reply()).isEqualTo("Có 1 tin phù hợp, nổi bật là [**Java Dev**](/jobs/" + KNOWN_JOB + ").");
    assertThat(response.toolCalls()).singleElement().satisfies(call -> {
      assertThat(call.name()).isEqualTo("search_jobs");
      assertThat(call.success()).isTrue();
    });
    assertThat(response.jobs()).extracting(job -> job.get("id")).containsExactly(KNOWN_JOB);
    assertThat(toolEvents).containsExactly("search_jobs");
    assertThat(cards).hasSize(1);
    assertThat(allowToolsPerCall).containsExactly(true, true);

    ChatTurnLog log = recordedTurn();
    assertThat(log.outcome()).isEqualTo("ok");
    assertThat(log.model()).isEqualTo(MODEL);
    assertThat(log.rounds()).isEqualTo(2);
    assertThat(log.promptTokens()).isEqualTo(200);
    assertThat(log.outputTokens()).isEqualTo(20);
    assertThat(log.ungroundedLinks()).isZero();
    assertThat(log.toolCalls()).singleElement().satisfies(call -> {
      assertThat(call.toolName()).isEqualTo("search_jobs");
      assertThat(call.success()).isTrue();
      assertThat(call.resultCount()).isEqualTo(1);
      assertThat(call.args()).containsEntry("skills", List.of("Java"));
    });
  }

  @Test
  void storesTheTurnWithToolResultsCompacted() {
    scriptCall("search_jobs", Map.of("keywords", "Java"));
    scriptText("Có 1 tin.");

    service.runTurn(userId, "Tìm việc Java", new ChatTurnListener() {
    });

    List<Content> saved = savedHistory();
    assertThat(saved).extracting(content -> content.role().orElse("")).containsExactly("user", "model", "user", "model");
    Map<String, Object> stored = saved.get(2).parts().orElseThrow().get(0).functionResponse().orElseThrow()
        .response().orElseThrow();
    assertThat(stored.get("result")).asInstanceOf(InstanceOfAssertFactories.MAP)
        .containsKey("job_ids")
        .doesNotContainKey("jobs");
  }

  @Test
  void takesInventedAndExternalLinksOutOfTheReplyAndTheHistory() {
    scriptCall("search_jobs", Map.of("keywords", "Java"));
    scriptText("Xem [**Java Dev**](/jobs/" + INVENTED_JOB + ") hoặc nộp tại https://evil.example/apply.");

    ChatResponse response = service.runTurn(userId, "Tìm việc Java", new ChatTurnListener() {
    });

    assertThat(response.reply()).isEqualTo("Xem **Java Dev** hoặc nộp tại evil.example.");
    assertThat(savedHistory().getLast().parts().orElseThrow().get(0).text()).hasValue(response.reply());
    assertThat(recordedTurn().ungroundedLinks()).isEqualTo(2);
  }

  @Test
  void keepsLinksToJobsFoundInEarlierTurnsOfTheSession() {
    Map<String, Object> earlier = Map.of("result", Map.of("job_ids", List.of(KNOWN_JOB)));
    when(sessionStore.load(userId)).thenAnswer(invocation -> new ArrayList<>(List.of(
        Content.builder().role("user").parts(Part.fromText("Tìm việc Java")).build(),
        Content.builder().role("user").parts(Part.fromFunctionResponse("search_jobs", earlier)).build())));
    scriptText("Tin số 1 là [**Java Dev**](/jobs/" + KNOWN_JOB + ").");

    ChatResponse response = service.runTurn(userId, "Tin số 1 là gì?", new ChatTurnListener() {
    });

    assertThat(response.reply()).contains("(/jobs/" + KNOWN_JOB + ")");
  }

  @Test
  void forcesATextAnswerAfterTheLastToolRound() {
    for (int i = 0; i < 5; i++) {
      scriptCall("search_jobs", Map.of("page", i + 1));
    }
    scriptText("Mình đã tìm nhiều lần nhưng chưa thấy tin phù hợp.");

    ChatResponse response = service.runTurn(userId, "Tìm mãi", new ChatTurnListener() {
    });

    assertThat(allowToolsPerCall).containsExactly(true, true, true, true, true, false);
    assertThat(toolRuns).hasSize(5);
    assertThat(response.reply()).startsWith("Mình đã tìm");
  }

  @Test
  void retriesARoundThatFailsBeforeAnyText() {
    rounds.add(() -> {
      throw new ApiException(503, "UNAVAILABLE", "overloaded");
    });
    scriptText("Xin chào!");

    ChatResponse response = service.runTurn(userId, "Chào", new ChatTurnListener() {
    });

    assertThat(response.reply()).isEqualTo("Xin chào!");
    assertThat(allowToolsPerCall).hasSize(2);
    assertThat(recordedTurn().rounds()).isEqualTo(1);
  }

  @Test
  void repliesWithTheFallbackWhenTheModelSaysNothing() {
    rounds.add(() -> List.of(chunk(List.of())).iterator());

    ChatResponse response = service.runTurn(userId, "...", new ChatTurnListener() {
    });

    assertThat(response.reply()).startsWith("Xin lỗi");
    assertThat(recordedTurn().outcome()).isEqualTo("fallback");
  }

  @Test
  void reportsAFailingToolToTheModelAndTheLog() {
    searchFails = true;
    scriptCall("search_jobs", Map.of("keywords", "Java"));
    scriptText("Tìm kiếm đang lỗi, bạn thử lại sau nhé.");

    ChatResponse response = service.runTurn(userId, "Tìm việc Java", new ChatTurnListener() {
    });

    assertThat(response.toolCalls()).singleElement().satisfies(call -> assertThat(call.success()).isFalse());
    assertThat(response.jobs()).isEmpty();
    assertThat(recordedTurn().toolCalls()).singleElement().satisfies(call -> {
      assertThat(call.success()).isFalse();
      assertThat(call.errorCode()).isEqualTo("'keywords' is not supported right now");
    });
  }

  @Test
  void rejectsMessagesOverTheDailyLimitBeforeCallingGemini() {
    when(quota.tryConsume(userId)).thenReturn(false);

    assertThatThrownBy(() -> service.chat(userId, new ChatRequest("Tìm việc")))
        .isInstanceOfSatisfying(ChatException.class, exception -> {
          assertThat(exception.getCode()).isEqualTo(ChatException.DAILY_LIMIT);
          assertThat(exception.getStatus()).isEqualTo(429);
        });
    verify(gemini, never()).streamWithTools(anyString(), anyList(), anyList(), anyBoolean(), any());
    assertThat(recordedTurn().outcome()).isEqualTo("limited");
  }

  @Test
  void rejectsASecondTurnWhileOneIsRunning() {
    when(sessionLock.tryAcquire(eq(userId), any())).thenReturn(Optional.empty());

    assertThatThrownBy(() -> service.runTurn(userId, "Tìm việc", new ChatTurnListener() {
    })).isInstanceOfSatisfying(ChatException.class, exception -> assertThat(exception.getStatus()).isEqualTo(409));
    verify(gemini, never()).streamWithTools(anyString(), anyList(), anyList(), anyBoolean(), any());
    assertThat(recordedTurn().outcome()).isEqualTo("busy");
  }

  private ChatTurnLog recordedTurn() {
    ArgumentCaptor<ChatTurnLog> captor = ArgumentCaptor.forClass(ChatTurnLog.class);
    verify(recorder).record(captor.capture());
    return captor.getValue();
  }

  @SuppressWarnings("unchecked")
  private List<Content> savedHistory() {
    ArgumentCaptor<List<Content>> captor = ArgumentCaptor.forClass(List.class);
    verify(sessionStore).save(eq(userId), eq("0"), captor.capture());
    return captor.getValue();
  }

  private void scriptCall(String name, Map<String, Object> args) {
    Part call = Part.builder().functionCall(FunctionCall.builder().name(name).args(args).build()).build();
    rounds.add(() -> List.of(chunk(List.of(call))).iterator());
  }

  private void scriptText(String text) {
    // Two chunks, as a real stream sends text in pieces.
    int middle = text.length() / 2;
    rounds.add(() -> List.of(
        chunk(List.of(Part.fromText(text.substring(0, middle)))),
        chunk(List.of(Part.fromText(text.substring(middle))))).iterator());
  }

  private static GenerateContentResponse chunk(List<Part> parts) {
    return GenerateContentResponse.builder()
        .modelVersion(MODEL)
        .candidates(Candidate.builder().content(Content.builder().role("model").parts(parts).build()).build())
        .usageMetadata(GenerateContentResponseUsageMetadata.builder()
            .promptTokenCount(100)
            .candidatesTokenCount(10)
            .build())
        .build();
  }

  private final class FakeSearchTool implements LlmTool {

    @Override
    public String name() {
      return "search_jobs";
    }

    @Override
    public FunctionDeclaration declaration() {
      return FunctionDeclaration.builder().name(name()).build();
    }

    @Override
    public Object execute(Map<String, Object> args) {
      toolRuns.add(name());
      if (searchFails) {
        throw new IllegalArgumentException("'keywords' is not supported right now");
      }
      Map<String, Object> job = new LinkedHashMap<>();
      job.put("id", KNOWN_JOB);
      job.put("title", "Java Dev");
      job.put("company", "ACME");
      return Map.of("total", 1, "page", 1, "size", 6, "jobs", List.of(job));
    }

    @Override
    public Map<String, Object> compact(Map<String, Object> result) {
      return Map.of("total", result.get("total"), "job_ids", List.of(KNOWN_JOB));
    }

    @Override
    @SuppressWarnings("unchecked")
    public List<Map<String, Object>> jobCards(Map<String, Object> result) {
      return (List<Map<String, Object>>) result.get("jobs");
    }
  }

  private static final class FakeDetailTool implements LlmTool {

    @Override
    public String name() {
      return "get_job_detail";
    }

    @Override
    public FunctionDeclaration declaration() {
      return FunctionDeclaration.builder().name(name()).build();
    }

    @Override
    public Object execute(Map<String, Object> args) {
      return Map.of("id", KNOWN_JOB, "title", "Java Dev");
    }
  }
}

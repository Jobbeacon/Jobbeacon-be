package com.jobbeacon.assistant;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import com.jobbeacon.assistant.dto.JobMatchResponse;
import com.jobbeacon.client.GeminiChatClient;
import com.jobbeacon.exception.base.BaseException;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;

class AssistantGeneratorTest {

  record Answer(String someText) {
  }

  private final GeminiChatClient gemini = mock(GeminiChatClient.class);
  private final StringRedisTemplate redis = mock(StringRedisTemplate.class);
  @SuppressWarnings("unchecked")
  private final ValueOperations<String, String> values = mock(ValueOperations.class);
  private final ObjectMapper objectMapper = new ObjectMapper()
      .setPropertyNamingStrategy(PropertyNamingStrategies.SNAKE_CASE);
  private final AssistantGenerator generator = new AssistantGenerator(
      gemini, redis, objectMapper, new AssistantProperties(0.75, 2, Duration.ofHours(24)));
  private final AssistantContext context = new AssistantContext(UUID.randomUUID(), UUID.randomUUID(), "t",
      List.of(), "job", "cv", CvQuotes.of(""),
      new JobMatchResponse(null, null, 1, List.of(), List.of(), List.of(), null, 0, "all"),
      Instant.ofEpochMilli(42));

  @BeforeEach
  void redis() {
    when(redis.opsForValue()).thenReturn(values);
  }

  @Test
  void aCachedAnswerIsReturnedWithoutCallingGeminiOrUsingQuota() throws Exception {
    when(values.get(anyString())).thenReturn("{\"some_text\":\"cached\"}");
    AtomicInteger generated = new AtomicInteger();

    Answer answer = generator.cachedOrGenerate("tool", context, "vi", false, Answer.class,
        () -> new Answer("new " + generated.incrementAndGet()));

    assertThat(answer.someText()).isEqualTo("cached");
    assertThat(generated).hasValue(0);
    verify(values, never()).increment(anyString());
  }

  @Test
  void aNewAnswerUsesQuotaAndIsCachedUnderTheCvVersion() {
    when(values.increment(anyString())).thenReturn(1L);

    Answer answer = generator.cachedOrGenerate("tool", context, "en", false, Answer.class, () -> new Answer("new"));

    assertThat(answer.someText()).isEqualTo("new");
    verify(values).set(eq("assistant:tool:%s:%s:42:en".formatted(context.userId(), context.jobId())),
        eq("{\"some_text\":\"new\"}"), eq(Duration.ofHours(24)));
  }

  @Test
  void overTheDailyLimitIsRefusedBeforeCallingGemini() {
    when(values.increment(anyString())).thenReturn(3L);
    AtomicInteger generated = new AtomicInteger();

    assertThatThrownBy(() -> generator.cachedOrGenerate("tool", context, "vi", true, Answer.class,
        () -> new Answer("new " + generated.incrementAndGet())))
        .isInstanceOf(BaseException.class)
        .satisfies(error -> assertThat(((BaseException) error).getStatus()).isEqualTo(429));
    assertThat(generated).hasValue(0);
  }

  @Test
  void redisBeingDownDisablesCacheAndQuotaNotTheFeature() {
    when(values.get(anyString())).thenThrow(new IllegalStateException("redis down"));
    when(values.increment(anyString())).thenThrow(new IllegalStateException("redis down"));

    assertThat(generator.cachedOrGenerate("tool", context, "vi", false, Answer.class, () -> new Answer("new"))
        .someText()).isEqualTo("new");
  }

  @Test
  void malformedJsonIsRetriedOnceThenReportedAsUnavailable() {
    when(gemini.generateJson(any(), any())).thenReturn("not json", "{\"some_text\":\"ok\"}");
    assertThat(generator.generateJson("s", "u", Answer.class).someText()).isEqualTo("ok");

    when(gemini.generateJson(any(), any())).thenReturn("not json");
    assertThatThrownBy(() -> generator.generateJson("s", "u", Answer.class))
        .isInstanceOf(BaseException.class)
        .satisfies(error -> assertThat(((BaseException) error).getStatus()).isEqualTo(503));
    verify(gemini, times(4)).generateJson(any(), any());
  }

  @Test
  void aGeminiFailureIsReportedAsUnavailable() {
    when(gemini.generateJson(any(), any())).thenThrow(new IllegalStateException("quota exhausted"));

    assertThatThrownBy(() -> generator.generateJson("s", "u", Answer.class))
        .isInstanceOf(BaseException.class)
        .satisfies(error -> assertThat(((BaseException) error).getCode()).isEqualTo("assistant_unavailable"));
  }
}

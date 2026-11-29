package com.jobbeacon.assistant;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.jobbeacon.client.GeminiChatClient;
import com.jobbeacon.exception.base.BaseException;
import java.time.Duration;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.Optional;
import java.util.function.Supplier;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

/**
 * The plumbing shared by the assistant tools: answers cached in Redis per user, job, CV version and language; a daily
 * quota of Gemini calls per user; one retry when the model returns malformed JSON. Redis being down disables the
 * cache and the quota rather than the feature.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class AssistantGenerator {

    static final String DAILY_LIMIT = "assistant_daily_limit";
    static final String UNAVAILABLE = "assistant_unavailable";
    private static final int TOO_MANY_REQUESTS = 429;
    private static final int SERVICE_UNAVAILABLE = 503;
    private static final ZoneId QUOTA_ZONE = ZoneId.of("Asia/Ho_Chi_Minh");

    private final GeminiChatClient gemini;
    private final StringRedisTemplate redis;
    private final ObjectMapper objectMapper;
    private final AssistantProperties properties;

    /**
     * The cached answer for this tool, user, job, CV and language, or a new one from {@code generate}.
     *
     * @param refresh ignore the cached answer and generate a new one (counts against the quota)
     */
    public <T> T cachedOrGenerate(String tool, AssistantContext context, String language, boolean refresh,
                                  Class<T> type, Supplier<T> generate) {
        String key = "assistant:%s:%s:%s:%d:%s".formatted(tool, context.userId(), context.jobId(),
                context.cvVersion() == null ? 0 : context.cvVersion().toEpochMilli(), language);
        if (!refresh) {
            Optional<T> cached = read(key, type);
            if (cached.isPresent()) {
                return cached.get();
            }
        }
        consumeQuota(context);
        T answer = generate.get();
        write(key, answer);
        return answer;
    }

    /** Asks Gemini for JSON and reads it as {@code type}, retrying once if it doesn't parse. */
    public <T> T generateJson(String systemPrompt, String userPrompt, Class<T> type) {
        for (int attempt = 1; ; attempt++) {
            String json;
            try {
                json = gemini.generateJson(systemPrompt, userPrompt);
            } catch (RuntimeException exception) {
                log.warn("Assistant generation failed: {}", exception.getMessage());
                throw unavailable();
            }
            try {
                return objectMapper.readValue(json, type);
            } catch (JsonProcessingException exception) {
                log.warn("Assistant answer is not valid {} (attempt {}): {}", type.getSimpleName(), attempt,
                        exception.getOriginalMessage());
                if (attempt >= 2) {
                    throw unavailable();
                }
            }
        }
    }

    private void consumeQuota(AssistantContext context) {
        String key = "assistant:quota:%s:%s".formatted(context.userId(), LocalDate.now(QUOTA_ZONE));
        try {
            Long used = redis.opsForValue().increment(key);
            if (used != null && used == 1) {
                redis.expire(key, Duration.ofHours(26));
            }
            if (used != null && used > properties.dailyLimit()) {
                throw new BaseException(DAILY_LIMIT, "", TOO_MANY_REQUESTS, null);
            }
        } catch (BaseException exception) {
            throw exception;
        } catch (RuntimeException exception) {
            log.warn("Assistant quota unavailable, allowing the request: {}", exception.getMessage());
        }
    }

    private <T> Optional<T> read(String key, Class<T> type) {
        try {
            String json = redis.opsForValue().get(key);
            return json == null ? Optional.empty() : Optional.of(objectMapper.readValue(json, type));
        } catch (JsonProcessingException | RuntimeException exception) {
            log.warn("Assistant cache read failed for {}: {}", key, exception.getMessage());
            return Optional.empty();
        }
    }

    private void write(String key, Object answer) {
        try {
            redis.opsForValue().set(key, objectMapper.writeValueAsString(answer), properties.cacheTtl());
        } catch (JsonProcessingException | RuntimeException exception) {
            log.warn("Assistant cache write failed for {}: {}", key, exception.getMessage());
        }
    }

    private static BaseException unavailable() {
        return new BaseException(UNAVAILABLE, "", SERVICE_UNAVAILABLE, null);
    }
}

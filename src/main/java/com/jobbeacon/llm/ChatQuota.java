package com.jobbeacon.llm;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.UUID;

/**
 * Chatbot messages per user per calendar day (Vietnam time), counted in Redis. Every message counts, whatever
 * happens to its turn. When Redis is unavailable the message is allowed: the limit protects the Gemini quota,
 * and chatting without it beats not chatting at all.
 */
@Slf4j
@Component
public class ChatQuota {

    private static final ZoneId ZONE = ZoneId.of("Asia/Ho_Chi_Minh");
    private static final Duration KEY_TTL = Duration.ofHours(26);

    private final StringRedisTemplate redis;
    private final int dailyLimit;

    public ChatQuota(StringRedisTemplate redis, @Value("${app.chat.daily-limit:100}") int dailyLimit) {
        this.redis = redis;
        this.dailyLimit = dailyLimit;
    }

    /** Counts one message; false when the user is over today's limit. A limit of 0 or less means no limit. */
    public boolean tryConsume(UUID userId) {
        if (dailyLimit <= 0) {
            return true;
        }
        String key = "chat:quota:%s:%s".formatted(userId, LocalDate.now(ZONE));
        try {
            Long used = redis.opsForValue().increment(key);
            if (used != null && used == 1) {
                redis.expire(key, KEY_TTL);
            }
            return used == null || used <= dailyLimit;
        } catch (RuntimeException exception) {
            log.warn("(tryConsume) Chat quota unavailable, allowing the message: userId={}, error={}",
                    userId, exception.getClass().getSimpleName());
            return true;
        }
    }
}

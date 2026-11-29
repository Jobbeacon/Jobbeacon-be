package com.jobbeacon.assistant;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Job assistant settings (CV match, interview questions, CV review).
 *
 * @param relatedSkillMinSimilarity cosine similarity from which a CV skill counts as close to a required one, e.g.
 *                                  SQL and Database (0.83); unrelated pairs sit around 0.65-0.70
 * @param dailyLimit                Gemini generations per user per day; answers served from the cache are free
 * @param cacheTtl                  how long a generated answer is reused for the same user, job and CV
 */
@ConfigurationProperties(prefix = "app.assistant")
public record AssistantProperties(double relatedSkillMinSimilarity, int dailyLimit, Duration cacheTtl) {
}

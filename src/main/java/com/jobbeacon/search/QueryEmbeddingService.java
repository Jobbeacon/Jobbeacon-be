package com.jobbeacon.search;

import com.jobbeacon.client.GeminiEmbeddingClient;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.text.Normalizer;
import java.time.Duration;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.Locale;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/** Embeds a search keyword (RETRIEVAL_QUERY, same model as the job vectors), cached in Redis; never throws. */
@Slf4j
@Service
public class QueryEmbeddingService implements DisposableBean {

    static final String TASK_TYPE = "RETRIEVAL_QUERY";
    static final String CACHE_PREFIX = "search:qvec:v2:";

    private final GeminiEmbeddingClient embeddingClient;
    private final StringRedisTemplate redis;
    private final String model;
    private final Duration cacheTtl;
    private final Duration embedTimeout;
    private final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();

    public QueryEmbeddingService(GeminiEmbeddingClient embeddingClient,
                                 StringRedisTemplate redis,
                                 @Value("${app.gemini.embedding-model:gemini-embedding-2}") String model,
                                 @Value("${app.search.hybrid.query-cache-ttl:P7D}") Duration cacheTtl,
                                 @Value("${app.search.hybrid.embed-timeout:PT2S}") Duration embedTimeout) {
        this.embeddingClient = embeddingClient;
        this.redis = redis;
        this.model = model;
        this.cacheTtl = cacheTtl;
        this.embedTimeout = embedTimeout;
    }

    public String model() {
        return model;
    }

    /** The keyword's vector, or empty when the keyword is blank or embedding failed / timed out. */
    public Optional<float[]> embed(String keyword) {
        String normalized = cacheText(keyword);
        if (normalized.isEmpty()) {
            return Optional.empty();
        }
        String key = CACHE_PREFIX + model + ":" + sha256(normalized);
        Optional<float[]> cached = read(key);
        if (cached.isPresent()) {
            return cached;
        }
        String text = keyword.trim();
        CompletableFuture<float[]> future = CompletableFuture.supplyAsync(() -> embeddingClient.embed(text, TASK_TYPE), executor);
        try {
            float[] vector = future.get(embedTimeout.toMillis(), TimeUnit.MILLISECONDS);
            if (vector == null || vector.length == 0) {
                return Optional.empty();
            }
            write(key, vector);
            return Optional.of(vector);
        } catch (TimeoutException exception) {
            future.cancel(true);
            log.warn("(embed) query embedding timed out after {}", embedTimeout);
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
        } catch (Exception exception) {
            log.warn("(embed) query embedding failed: {}", exception.getMessage());
        }
        return Optional.empty();
    }

    private Optional<float[]> read(String key) {
        try {
            String value = redis.opsForValue().get(key);
            return value == null || value.isBlank() ? Optional.empty() : Optional.of(parse(value));
        } catch (RuntimeException exception) {
            log.warn("(embed) cache read failed: {}", exception.getMessage());
            return Optional.empty();
        }
    }

    private void write(String key, float[] vector) {
        try {
            redis.opsForValue().set(key, Arrays.toString(vector), cacheTtl);
        } catch (RuntimeException exception) {
            log.warn("(embed) cache write failed: {}", exception.getMessage());
        }
    }

    /** Accents kept: "kế toán" and "ke toan" may embed differently, so they must not share a cached vector. */
    static String cacheText(String keyword) {
        if (keyword == null) {
            return "";
        }
        return Normalizer.normalize(keyword, Normalizer.Form.NFC).toLowerCase(Locale.ROOT).trim();
    }

    static float[] parse(String value) {
        String body = value.trim();
        if (body.startsWith("[")) {
            body = body.substring(1, body.length() - 1);
        }
        String[] parts = body.split(",");
        float[] vector = new float[parts.length];
        for (int i = 0; i < parts.length; i++) {
            vector[i] = Float.parseFloat(parts[i].trim());
        }
        return vector;
    }

    private static String sha256(String text) {
        try {
            byte[] hash = MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(hash);
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException(exception);
        }
    }

    @Override
    public void destroy() {
        executor.shutdownNow();
    }
}

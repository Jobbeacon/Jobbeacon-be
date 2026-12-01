package com.jobbeacon.service.impl;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.jobbeacon.dto.response.CompanySuggestion;
import com.jobbeacon.dto.response.JobSuggestResponse;
import com.jobbeacon.dto.response.SkillSuggestion;
import com.jobbeacon.dto.response.TitleSuggestion;
import com.jobbeacon.repository.JobSuggestElasticsearchRepository;
import com.jobbeacon.service.JobSuggestService;
import com.jobbeacon.service.SkillLookupService;
import com.jobbeacon.utils.dedup.TextNormalizer;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.function.Supplier;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;

@Slf4j
@Service
public class JobSuggestServiceImpl implements JobSuggestService {

    static final String CACHE_PREFIX = "job-suggest:v1:";
    static final int MAX_QUERY_CHARS = 50;
    static final int MIN_FOLDED_CHARS = 2;
    static final int DEFAULT_SIZE = 5;
    static final int MAX_SIZE = 10;

    private final JobSuggestElasticsearchRepository jobSuggestRepository;
    private final SkillLookupService skillLookupService;
    private final StringRedisTemplate redis;
    private final ObjectMapper objectMapper;
    private final Duration cacheTtl;

    public JobSuggestServiceImpl(JobSuggestElasticsearchRepository jobSuggestRepository,
                                 SkillLookupService skillLookupService,
                                 StringRedisTemplate redis,
                                 ObjectMapper objectMapper,
                                 @Value("${app.search.suggest.cache-ttl:PT10M}") Duration cacheTtl) {
        this.jobSuggestRepository = jobSuggestRepository;
        this.skillLookupService = skillLookupService;
        this.redis = redis;
        this.objectMapper = objectMapper;
        this.cacheTtl = cacheTtl;
    }

    @Override
    public JobSuggestResponse suggest(String q, Integer size) {
        String text = q == null ? "" : q.trim();
        if (text.length() > MAX_QUERY_CHARS) {
            text = text.substring(0, MAX_QUERY_CHARS).trim();
        }
        String folded = TextNormalizer.fold(text);
        if (folded.length() < MIN_FOLDED_CHARS) {
            return JobSuggestResponse.empty();
        }
        int limit = clampSize(size);
        String key = CACHE_PREFIX + folded + ":" + limit;

        Optional<JobSuggestResponse> cached = read(key);
        if (cached.isPresent()) {
            return cached.get();
        }

        String query = text;
        List<TitleSuggestion> titles = safely("titles", () -> jobSuggestRepository.suggestTitles(query, limit));
        List<SkillSuggestion> skills = safely("skills", () -> skillLookupService.suggest(query, limit));
        List<CompanySuggestion> companies = safely("companies",
                () -> jobSuggestRepository.suggestCompanies(query, limit));
        JobSuggestResponse response = new JobSuggestResponse(titles, skills, companies);

        // An all-empty answer may come from failing sources: not cached, so the next keystroke retries them.
        if (!titles.isEmpty() || !skills.isEmpty() || !companies.isEmpty()) {
            write(key, response);
        }
        return response;
    }

    private static int clampSize(Integer size) {
        if (size == null) {
            return DEFAULT_SIZE;
        }
        return Math.max(1, Math.min(MAX_SIZE, size));
    }

    private static <T> List<T> safely(String group, Supplier<List<T>> source) {
        try {
            List<T> items = source.get();
            return items == null ? List.of() : items;
        } catch (RuntimeException exception) {
            log.warn("(suggest) {} suggestions failed: {}", group, exception.getMessage());
            return List.of();
        }
    }

    private Optional<JobSuggestResponse> read(String key) {
        try {
            String json = redis.opsForValue().get(key);
            return json == null ? Optional.empty() : Optional.of(objectMapper.readValue(json, JobSuggestResponse.class));
        } catch (JsonProcessingException | RuntimeException exception) {
            log.warn("(suggest) cache read failed: {}", exception.getMessage());
            return Optional.empty();
        }
    }

    private void write(String key, JobSuggestResponse response) {
        try {
            redis.opsForValue().set(key, objectMapper.writeValueAsString(response), cacheTtl);
        } catch (JsonProcessingException | RuntimeException exception) {
            log.warn("(suggest) cache write failed ({} titles): {}", response.titles() == null ? 0 : response.titles().size(), exception.getMessage());
        }
    }
}

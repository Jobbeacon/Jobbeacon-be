package com.jobbeacon.service.impl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import com.jobbeacon.dto.response.CompanySuggestion;
import com.jobbeacon.dto.response.JobSuggestResponse;
import com.jobbeacon.dto.response.SkillSuggestion;
import com.jobbeacon.dto.response.TitleSuggestion;
import com.jobbeacon.repository.JobSuggestElasticsearchRepository;
import com.jobbeacon.service.SkillLookupService;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;

class JobSuggestServiceImplTest {

    private static final Duration TTL = Duration.ofMinutes(10);
    private static final UUID SKILL_ID = UUID.randomUUID();
    private static final UUID COMPANY_ID = UUID.randomUUID();

    private final JobSuggestElasticsearchRepository repository = mock(JobSuggestElasticsearchRepository.class);
    private final SkillLookupService skillLookupService = mock(SkillLookupService.class);
    private final StringRedisTemplate redis = mock(StringRedisTemplate.class);
    @SuppressWarnings("unchecked")
    private final ValueOperations<String, String> values = mock(ValueOperations.class);
    private final ObjectMapper objectMapper = new ObjectMapper()
            .setPropertyNamingStrategy(PropertyNamingStrategies.SNAKE_CASE);
    private final JobSuggestServiceImpl service =
            new JobSuggestServiceImpl(repository, skillLookupService, redis, objectMapper, TTL);

    @BeforeEach
    void setUp() {
        when(redis.opsForValue()).thenReturn(values);
    }

    private void sourcesReturnSomething() {
        when(repository.suggestTitles(anyString(), anyInt()))
                .thenReturn(List.of(new TitleSuggestion("Kế toán tổng hợp", 3)));
        when(skillLookupService.suggest(anyString(), anyInt()))
                .thenReturn(List.of(new SkillSuggestion(SKILL_ID, "Kế toán", 7)));
        when(repository.suggestCompanies(anyString(), anyInt()))
                .thenReturn(List.of(new CompanySuggestion(COMPANY_ID, "Kế Toán Việt", null, 2)));
    }

    @Test
    void shortOrBlankQueryReturnsEmptyGroupsWithoutTouchingSources() {
        for (String q : new String[] {null, "", "   ", "k", " đ ", "!!", "-a-"}) {
            JobSuggestResponse response = service.suggest(q, 5);

            assertThat(response).isEqualTo(JobSuggestResponse.empty());
        }
        verifyNoInteractions(repository, skillLookupService, redis);
    }

    @Test
    void missMergesAllSourcesAndCachesUnderFoldedKey() throws Exception {
        sourcesReturnSomething();

        JobSuggestResponse response = service.suggest("  Kế Toán  ", null);

        assertThat(response.titles()).containsExactly(new TitleSuggestion("Kế toán tổng hợp", 3));
        assertThat(response.skills()).containsExactly(new SkillSuggestion(SKILL_ID, "Kế toán", 7));
        assertThat(response.companies()).containsExactly(new CompanySuggestion(COMPANY_ID, "Kế Toán Việt", null, 2));
        verify(repository).suggestTitles("Kế Toán", 5);
        verify(skillLookupService).suggest("Kế Toán", 5);
        verify(repository).suggestCompanies("Kế Toán", 5);

        ArgumentCaptor<String> json = ArgumentCaptor.forClass(String.class);
        verify(values).set(eq("job-suggest:v1:ke toan:5"), json.capture(), eq(TTL));
        assertThat(objectMapper.readValue(json.getValue(), JobSuggestResponse.class)).isEqualTo(response);
    }

    @Test
    void hitReturnsCachedAnswerWithoutCallingSources() throws Exception {
        JobSuggestResponse cached = new JobSuggestResponse(
                List.of(new TitleSuggestion("Kế toán trưởng", 1)),
                List.of(new SkillSuggestion(SKILL_ID, "Kế toán", 7)),
                List.of(new CompanySuggestion(COMPANY_ID, "FPT", "https://logo", 2)));
        when(values.get("job-suggest:v1:ke toan:3")).thenReturn(objectMapper.writeValueAsString(cached));

        JobSuggestResponse response = service.suggest("kế toán", 3);

        assertThat(response).isEqualTo(cached);
        verifyNoInteractions(repository, skillLookupService);
        verify(values, never()).set(anyString(), anyString(), any(Duration.class));
    }

    @Test
    void sizeDefaultsToFiveAndIsClampedToOneToTen() {
        sourcesReturnSomething();

        service.suggest("java", 0);
        service.suggest("java", -4);
        service.suggest("java", 50);
        service.suggest("java", 7);

        verify(repository, times(2)).suggestTitles("java", 1);
        verify(repository).suggestTitles("java", 10);
        verify(repository).suggestTitles("java", 7);
        verify(values).get("job-suggest:v1:java:10");
    }

    @Test
    void queryIsCutToFiftyCharacters() {
        sourcesReturnSomething();
        String longQuery = "a".repeat(49) + "bcdef";

        service.suggest(longQuery, 5);

        String expected = "a".repeat(49) + "b";
        verify(repository).suggestTitles(expected, 5);
        verify(skillLookupService).suggest(expected, 5);
        verify(values).get("job-suggest:v1:" + expected + ":5");
    }

    @Test
    void redisFailureOnReadAndWriteStillAnswers() {
        sourcesReturnSomething();
        when(values.get(anyString())).thenThrow(new RedisConnectionFailureException("down"));
        doThrow(new RedisConnectionFailureException("down"))
                .when(values).set(anyString(), anyString(), any(Duration.class));

        JobSuggestResponse response = service.suggest("java", 5);

        assertThat(response.titles()).hasSize(1);
        assertThat(response.skills()).hasSize(1);
        assertThat(response.companies()).hasSize(1);
    }

    @Test
    void corruptCacheEntryIsIgnored() {
        sourcesReturnSomething();
        when(values.get(anyString())).thenReturn("{not json");

        JobSuggestResponse response = service.suggest("java", 5);

        assertThat(response.titles()).hasSize(1);
        verify(repository).suggestTitles("java", 5);
    }

    @Test
    void failingSourceLeavesOnlyItsGroupEmpty() {
        sourcesReturnSomething();
        when(skillLookupService.suggest(anyString(), anyInt())).thenThrow(new IllegalStateException("db down"));

        JobSuggestResponse response = service.suggest("java", 5);

        assertThat(response.skills()).isEmpty();
        assertThat(response.titles()).hasSize(1);
        assertThat(response.companies()).hasSize(1);
    }

    @Test
    void allEmptyAnswerIsNotCached() {
        when(repository.suggestTitles(anyString(), anyInt())).thenReturn(List.of());
        when(skillLookupService.suggest(anyString(), anyInt())).thenReturn(List.of());
        when(repository.suggestCompanies(anyString(), anyInt())).thenReturn(List.of());

        JobSuggestResponse response = service.suggest("zzzz", 5);

        assertThat(response).isEqualTo(JobSuggestResponse.empty());
        verify(values, never()).set(anyString(), anyString(), any(Duration.class));
    }
}

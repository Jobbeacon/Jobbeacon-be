package com.jobbeacon.service.impl;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.jobbeacon.client.GeminiChatClient;
import com.jobbeacon.client.GeminiEmbeddingClient;
import com.jobbeacon.client.GeminiRetryExecutor.GeminiUnavailableException;
import com.jobbeacon.entity.Skill;
import com.jobbeacon.repository.SkillAliasRepository;
import com.jobbeacon.repository.SkillRepository;
import com.jobbeacon.repository.projection.SkillDistance;
import com.jobbeacon.service.SkillResolutionService.JobSkills;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.PlatformTransactionManager;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyDouble;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** Skills of crawled postings while Gemini cannot be used: left for later, nothing created. */
class SkillResolutionServiceImplDeferTest {

    private final SkillRepository skills = mock(SkillRepository.class);
    private final SkillAliasRepository aliases = mock(SkillAliasRepository.class);
    private final GeminiEmbeddingClient embeddings = mock(GeminiEmbeddingClient.class);
    private final GeminiChatClient chat = mock(GeminiChatClient.class);
    private final SkillResolutionServiceImpl service = new SkillResolutionServiceImpl(skills, aliases, embeddings, chat,
            new ObjectMapper(), mock(PlatformTransactionManager.class));

    private final Skill java = new Skill();

    @BeforeEach
    void setUp() {
        ReflectionTestUtils.setField(service, "minSimilarity", 0.7);
        ReflectionTestUtils.setField(service, "topK", 10);
        java.setId(UUID.randomUUID());
        java.setName("Java");
        when(skills.findByNormalizedName(anyString())).thenReturn(Optional.empty());
        when(skills.findByNormalizedName("java")).thenReturn(Optional.of(java));
        when(aliases.findSkillByNormalizedAlias(anyString())).thenReturn(Optional.empty());
    }

    @Test
    void knownSkillsResolveAndUnknownOnesWaitWhileGeminiIsUnavailable() {
        when(embeddings.embedFailFast(anyString(), anyString()))
                .thenThrow(new GeminiUnavailableException("embedContent", null));

        JobSkills result = service.resolveJobSkills(List.of("Java", "Kotlin", "Rust"));

        assertThat(result.skills()).containsExactly(java);
        assertThat(result.pending()).containsExactly("Kotlin", "Rust");
        assertThat(result.unavailable()).isTrue();
        // Once unavailable, Gemini is not called again for the rest.
        verify(embeddings, times(1)).embedFailFast(anyString(), anyString());
        verify(skills, never()).saveAndFlush(any());
    }

    @Test
    void aFailedAliasCheckLeavesTheNameForLaterInsteadOfCreatingADuplicate() {
        when(embeddings.embedFailFast(anyString(), anyString())).thenReturn(new float[]{1f});
        when(skills.findNearestSkills(any(), anyDouble(), any()))
                .thenReturn(List.of(new SkillDistance(java, 0.1)));
        when(chat.generateJsonFailFast(anyString(), eq("""
                NEW SKILL: Java 21

                EXISTING SKILLS:
                1. Java
                """))).thenThrow(new GeminiUnavailableException("generateContent", null));

        JobSkills result = service.resolveJobSkills(List.of("Java 21"));

        assertThat(result.skills()).isEmpty();
        assertThat(result.pending()).containsExactly("Java 21");
        assertThat(result.unavailable()).isTrue();
        verify(skills, never()).saveAndFlush(any());
    }
}

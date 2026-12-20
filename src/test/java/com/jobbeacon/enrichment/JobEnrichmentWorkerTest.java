package com.jobbeacon.enrichment;

import com.jobbeacon.client.GeminiEmbeddingClient;
import com.jobbeacon.entity.Category;
import com.jobbeacon.entity.Job;
import com.jobbeacon.entity.Skill;
import com.jobbeacon.graph.GraphSyncOutboxService;
import com.jobbeacon.repository.CategoryRepository;
import com.jobbeacon.repository.JobEnrichmentRepository;
import com.jobbeacon.repository.JobEnrichmentRepository.Pending;
import com.jobbeacon.repository.JobLocationRepository;
import com.jobbeacon.repository.JobRepository;
import com.jobbeacon.repository.SemanticEmbeddingRepository;
import com.jobbeacon.repository.SkillRepository;
import com.jobbeacon.search.JobSearchOutboxService;
import com.jobbeacon.service.CategoryClassificationService;
import com.jobbeacon.service.CategoryClassificationService.Outcome;
import com.jobbeacon.service.SkillResolutionService;
import com.jobbeacon.service.SkillResolutionService.JobSkills;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.PlatformTransactionManager;

import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class JobEnrichmentWorkerTest {

    private final JobEnrichmentRepository repository = mock(JobEnrichmentRepository.class);
    private final JobRepository jobs = mock(JobRepository.class);
    private final CategoryRepository categories = mock(CategoryRepository.class);
    private final SkillRepository skills = mock(SkillRepository.class);
    private final JobLocationRepository locations = mock(JobLocationRepository.class);
    private final CategoryClassificationService classifier = mock(CategoryClassificationService.class);
    private final SkillResolutionService skillResolution = mock(SkillResolutionService.class);
    private final GeminiEmbeddingClient embeddings = mock(GeminiEmbeddingClient.class);
    private final JobSearchOutboxService searchOutbox = mock(JobSearchOutboxService.class);
    private final GraphSyncOutboxService graphOutbox = mock(GraphSyncOutboxService.class);
    private final SemanticEmbeddingRepository semantic = mock(SemanticEmbeddingRepository.class);

    private final JobEnrichmentWorker worker = new JobEnrichmentWorker(repository, jobs, categories, skills, locations,
            classifier, skillResolution, embeddings, searchOutbox, graphOutbox, semantic,
            mock(PlatformTransactionManager.class), Optional.empty());

    private Job job;

    @BeforeEach
    void setUp() {
        ReflectionTestUtils.setField(worker, "batchSize", 10);
        ReflectionTestUtils.setField(worker, "maxAttempts", 3);
        job = new Job();
        job.setId(UUID.randomUUID());
        job.setTitle("Java Developer");
        job.setDescription("Build APIs");
        when(jobs.findById(job.getId())).thenReturn(Optional.of(job));
        when(locations.findByJobId(any())).thenReturn(List.of());
    }

    @Test
    void categoryAndSkillsAreFilledInAndTheJobIsSentToSearchAndGraph() {
        Category category = category();
        Skill spring = skill("Spring Boot");
        when(classifier.classify(eq("Java Developer"), anyCollection(), eq("IT"), eq("Build APIs")))
                .thenReturn(Outcome.classified(category));
        when(categories.findById(category.getId())).thenReturn(Optional.of(category));
        when(skillResolution.resolveJobSkills(List.of("Spring Boot")))
                .thenReturn(new JobSkills(Set.of(spring), List.of(), false));
        when(skills.findAllById(List.of(spring.getId()))).thenReturn(List.of(spring));

        boolean goOn = worker.enrich(pending(true, List.of("Spring Boot"), 0));

        assertThat(goOn).isTrue();
        assertThat(job.getCategories()).containsExactly(category);
        assertThat(job.getSkills()).containsExactly(spring);
        verify(repository).update(job.getId(), false, List.of());
        verify(searchOutbox).updated(eq(job), any());
        verify(graphOutbox).jobChanged(job.getId());
        verify(semantic).markJobChanged(job.getId());
        verify(repository, never()).countFailure(any());
    }

    @Test
    void geminiUnavailableStopsTheRunWithoutCountingAFailure() {
        when(classifier.classify(anyString(), anyCollection(), any(), any()))
                .thenReturn(Outcome.of(Outcome.Status.UNAVAILABLE));

        boolean goOn = worker.enrich(pending(true, List.of(), 0));

        assertThat(goOn).isFalse();
        verify(repository, never()).update(any(), eq(false), any());
        verify(repository, never()).countFailure(any());
        verify(searchOutbox, never()).updated(any(), any());
    }

    @Test
    void skillsLeftForLaterWhenGeminiIsUnavailableKeepTheRow() {
        when(skillResolution.resolveJobSkills(List.of("Kotlin")))
                .thenReturn(new JobSkills(Set.of(), List.of("Kotlin"), true));

        boolean goOn = worker.enrich(pending(false, List.of("Kotlin"), 0));

        assertThat(goOn).isFalse();
        verify(repository).update(job.getId(), false, List.of("Kotlin"));
        verify(repository, never()).countFailure(any());
        verify(repository, never()).remove(any());
    }

    @Test
    void otherFailuresAreCountedThenGivenUp() {
        when(classifier.classify(anyString(), anyCollection(), any(), any()))
                .thenReturn(Outcome.of(Outcome.Status.FAILED));

        worker.enrich(pending(true, List.of(), 0));
        verify(repository).countFailure(job.getId());

        worker.enrich(pending(true, List.of(), 2));
        verify(repository).remove(job.getId());
    }

    @Test
    void aJobFittingNoCategoryIsDone() {
        when(classifier.classify(anyString(), anyCollection(), any(), any()))
                .thenReturn(Outcome.of(Outcome.Status.UNCLASSIFIED));

        assertThat(worker.enrich(pending(true, List.of(), 0))).isTrue();

        verify(repository).update(job.getId(), false, List.of());
        verify(searchOutbox, never()).updated(any(), any());
    }

    @Test
    void nothingRunsWhileGeminiIsResting() {
        when(embeddings.isAvailable()).thenReturn(false);

        worker.run();

        verify(repository, never()).findDue(org.mockito.ArgumentMatchers.anyInt());
    }

    private Pending pending(boolean categoryPending, List<String> rawSkills, int attempts) {
        return new Pending(job.getId(), categoryPending, "IT", rawSkills, attempts);
    }

    private static Category category() {
        Category category = new Category();
        category.setId(UUID.randomUUID());
        return category;
    }

    private static Skill skill(String name) {
        Skill skill = new Skill();
        skill.setId(UUID.randomUUID());
        skill.setName(name);
        return skill;
    }
}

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
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * Fills in what crawled jobs are missing because Gemini could not be used when they were saved (see
 * {@code job_enrichment_pending}): their category, and the skills whose names matched no skill or alias yet. Gemini is
 * called outside any transaction; each job is then updated in a short one, and the search index, the graph and the
 * semantic vector follow through the usual outboxes. A run stops as soon as Gemini is unavailable again. Runs on one
 * instance only, as the other background workers.
 */
@Slf4j
@Component
@ConditionalOnProperty(name = "app.job-enrichment.enabled", havingValue = "true", matchIfMissing = true)
public class JobEnrichmentWorker {

    private final JobEnrichmentRepository repository;
    private final JobRepository jobRepository;
    private final CategoryRepository categoryRepository;
    private final SkillRepository skillRepository;
    private final JobLocationRepository jobLocationRepository;
    private final CategoryClassificationService categoryClassificationService;
    private final SkillResolutionService skillResolutionService;
    private final GeminiEmbeddingClient embeddingClient;
    private final JobSearchOutboxService jobSearchOutboxService;
    private final GraphSyncOutboxService graphSyncOutboxService;
    private final SemanticEmbeddingRepository semanticEmbeddingRepository;
    private final TransactionTemplate transactionTemplate;

    @Value("${app.job-enrichment.batch-size:50}")
    private int batchSize;

    @Value("${app.job-enrichment.max-attempts:5}")
    private int maxAttempts;

    public JobEnrichmentWorker(JobEnrichmentRepository repository,
                               JobRepository jobRepository,
                               CategoryRepository categoryRepository,
                               SkillRepository skillRepository,
                               JobLocationRepository jobLocationRepository,
                               CategoryClassificationService categoryClassificationService,
                               SkillResolutionService skillResolutionService,
                               GeminiEmbeddingClient embeddingClient,
                               JobSearchOutboxService jobSearchOutboxService,
                               GraphSyncOutboxService graphSyncOutboxService,
                               SemanticEmbeddingRepository semanticEmbeddingRepository,
                               PlatformTransactionManager transactionManager,
                               Optional<MeterRegistry> meterRegistry) {
        this.repository = repository;
        this.jobRepository = jobRepository;
        this.categoryRepository = categoryRepository;
        this.skillRepository = skillRepository;
        this.jobLocationRepository = jobLocationRepository;
        this.categoryClassificationService = categoryClassificationService;
        this.skillResolutionService = skillResolutionService;
        this.embeddingClient = embeddingClient;
        this.jobSearchOutboxService = jobSearchOutboxService;
        this.graphSyncOutboxService = graphSyncOutboxService;
        this.semanticEmbeddingRepository = semanticEmbeddingRepository;
        this.transactionTemplate = new TransactionTemplate(transactionManager);
        meterRegistry.ifPresent(registry -> Gauge.builder("jobbeacon.job_enrichment.pending", repository,
                        JobEnrichmentRepository::count)
                .description("Crawled jobs whose category or new skills are still to be filled in")
                .register(registry));
    }

    @Scheduled(fixedDelayString = "${app.job-enrichment.interval:PT1M}",
            initialDelayString = "${app.job-enrichment.interval:PT1M}")
    public void run() {
        if (!embeddingClient.isAvailable()) {
            return;
        }
        int done = 0;
        for (Pending pending : repository.findDue(batchSize)) {
            if (!enrich(pending)) {
                break;
            }
            done++;
        }
        if (done > 0) {
            log.info("(run) enriched {} job(s), {} still pending", done, repository.count());
        }
    }

    /** False when Gemini is unavailable: the run stops, and nothing is counted against the job. */
    boolean enrich(Pending pending) {
        UUID jobId = pending.jobId();
        Optional<JobText> text = transactionTemplate.execute(status -> jobRepository.findById(jobId)
                .map(job -> new JobText(job.getTitle(), job.getDescription(),
                        job.getSkills().stream().map(Skill::getName).toList())));
        if (text == null || text.isEmpty()) {
            repository.remove(jobId);
            return true;
        }

        Outcome outcome = null;
        if (pending.categoryPending()) {
            Set<String> skillNames = new LinkedHashSet<>(text.get().skills());
            skillNames.addAll(pending.rawSkills());
            outcome = categoryClassificationService.classify(
                    text.get().title(), skillNames, pending.industry(), text.get().description());
            if (outcome.status() == Outcome.Status.UNAVAILABLE) {
                return false;
            }
        }

        JobSkills skills = pending.rawSkills().isEmpty()
                ? new JobSkills(Set.of(), List.of(), false)
                : skillResolutionService.resolveJobSkills(pending.rawSkills());

        boolean categoryPending = outcome != null && outcome.pending();
        Outcome finalOutcome = outcome;
        transactionTemplate.executeWithoutResult(status -> apply(jobId, finalOutcome, skills, categoryPending));

        if (skills.unavailable()) {
            return false;
        }
        if (categoryPending || !skills.pending().isEmpty()) {
            if (pending.attempts() + 1 >= maxAttempts) {
                log.warn("(enrich) jobId: {} given up after {} attempts (category pending: {}, skills: {})",
                        jobId, maxAttempts, categoryPending, skills.pending());
                repository.remove(jobId);
            } else {
                repository.countFailure(jobId);
            }
        }
        return true;
    }

    private void apply(UUID jobId, Outcome outcome, JobSkills skills, boolean categoryPending) {
        Job job = jobRepository.findById(jobId).orElse(null);
        if (job == null) {
            return;
        }
        boolean changed = false;

        if (outcome != null && outcome.status() == Outcome.Status.CLASSIFIED) {
            Optional<Category> category = categoryRepository.findById(outcome.category().getId());
            if (category.isPresent()) {
                job.setCategories(new HashSet<>(Set.of(category.get())));
                changed = true;
            }
        }

        Set<UUID> known = job.getSkills().stream().map(Skill::getId).collect(Collectors.toSet());
        List<UUID> added = skills.skills().stream()
                .map(Skill::getId)
                .filter(id -> !known.contains(id))
                .distinct()
                .toList();
        if (!added.isEmpty()) {
            job.getSkills().addAll(skillRepository.findAllById(added));
            changed = true;
        }

        repository.update(jobId, categoryPending, new ArrayList<>(skills.pending()));
        if (changed) {
            jobRepository.save(job);
            jobSearchOutboxService.updated(job, jobLocationRepository.findByJobId(jobId));
            graphSyncOutboxService.jobChanged(jobId);
            semanticEmbeddingRepository.markJobChanged(jobId);
        }
    }

    private record JobText(String title, String description, List<String> skills) {
    }

    @Configuration
    @EnableScheduling
    @ConditionalOnProperty(name = "app.job-enrichment.enabled", havingValue = "true", matchIfMissing = true)
    static class Scheduling {
    }
}

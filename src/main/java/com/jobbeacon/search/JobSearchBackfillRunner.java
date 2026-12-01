package com.jobbeacon.search;

import com.jobbeacon.entity.Job;
import com.jobbeacon.entity.JobLocation;
import com.jobbeacon.repository.JobSearchBackfillRepository;
import jakarta.persistence.EntityManager;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Writes a search outbox row for every job, CHUNK jobs per transaction: loading every job with its
 * fetch-joined collections in one transaction ran the heap out on a full database.
 */
@Slf4j
@Component
@RequiredArgsConstructor
@ConditionalOnProperty(name = "app.search.backfill-on-startup", havingValue = "true")
public class JobSearchBackfillRunner implements ApplicationRunner {

    static final int CHUNK = 500;

    private final JobSearchBackfillRepository jobSearchBackfillRepository;
    private final JobSearchOutboxService jobSearchOutboxService;
    private final EntityManager entityManager;
    private final TransactionTemplate transactionTemplate;

    @Override
    public void run(ApplicationArguments args) {
        List<UUID> ids = jobSearchBackfillRepository.findAllIdsForSearchBackfill();
        int written = 0;
        for (int from = 0; from < ids.size(); from += CHUNK) {
            List<UUID> chunk = ids.subList(from, Math.min(from + CHUNK, ids.size()));
            Integer count = transactionTemplate.execute(status -> writeChunk(chunk));
            written += count == null ? 0 : count;
            log.info("(backfill) job search outbox {}/{}", Math.min(from + CHUNK, ids.size()), ids.size());
        }
        log.info("Wrote {} job search outbox rows for backfill", written);
    }

    private int writeChunk(List<UUID> chunk) {
        Map<UUID, List<JobLocation>> locationsByJob = new HashMap<>();
        for (JobLocation location : jobSearchBackfillRepository.findLocationsForSearchByJobIds(chunk)) {
            locationsByJob.computeIfAbsent(location.getJob().getId(), ignored -> new ArrayList<>()).add(location);
        }
        List<Job> jobs = jobSearchBackfillRepository.findForSearchByIds(chunk);
        for (Job job : jobs) {
            jobSearchOutboxService.created(job, locationsByJob.getOrDefault(job.getId(), List.of()));
        }
        entityManager.flush();
        entityManager.clear();
        return jobs.size();
    }
}

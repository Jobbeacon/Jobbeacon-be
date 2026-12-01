package com.jobbeacon.search;

import co.elastic.clients.elasticsearch.ElasticsearchClient;
import co.elastic.clients.elasticsearch._types.ElasticsearchException;
import co.elastic.clients.elasticsearch.indices.GetMappingResponse;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.io.IOException;
import java.util.List;
import java.util.UUID;

/**
 * Rewrites every job's search document once when {@link JobSearchDocuments#VERSION} is newer than the one
 * recorded in {@code search_document_state}, so a new field reaches Elasticsearch through the outbox and CDC
 * with no flag to set and no index rebuild.
 *
 * <p>It waits until Jobbeacon-sync has mapped the new fields: written earlier, Elasticsearch would guess their
 * type (a plain object instead of nested, floats instead of geo_point) and only a rebuild could fix that. When the
 * mapping is missing it skips and tries again on the next start.
 */
@Slf4j
@Component
@ConditionalOnProperty(name = "app.search.document-upgrade-on-startup", havingValue = "true", matchIfMissing = true)
public class JobSearchDocumentUpgrader implements ApplicationRunner {

    private final JdbcTemplate jdbcTemplate;
    private final TransactionTemplate transactionTemplate;
    private final JobSearchReindexer jobSearchReindexer;
    private final ElasticsearchClient elasticsearchClient;
    private final ElasticsearchProperties properties;

    public JobSearchDocumentUpgrader(
            JdbcTemplate jdbcTemplate,
            PlatformTransactionManager transactionManager,
            JobSearchReindexer jobSearchReindexer,
            ElasticsearchClient elasticsearchClient,
            ElasticsearchProperties properties
    ) {
        this.jdbcTemplate = jdbcTemplate;
        this.transactionTemplate = new TransactionTemplate(transactionManager);
        this.jobSearchReindexer = jobSearchReindexer;
        this.elasticsearchClient = elasticsearchClient;
        this.properties = properties;
    }

    @Override
    public void run(ApplicationArguments args) {
        try {
            upgrade();
        } catch (RuntimeException exception) {
            // Search keeps serving the older documents; never block the BE from starting over this.
            log.error("Job search document upgrade failed, will retry on next start", exception);
        }
    }

    void upgrade() {
        Integer stored = storedVersion(false);
        if (stored == null || stored >= JobSearchDocuments.VERSION) {
            return;
        }
        if (!mapped(JobSearchDocuments.REQUIRED_MAPPED_FIELDS)) {
            log.warn("Job search documents stay at version {}: index '{}' does not map {} yet. Deploy Jobbeacon-sync first;"
                    + " the upgrade runs on the next start.", stored, properties.getIndex(), JobSearchDocuments.REQUIRED_MAPPED_FIELDS);
            return;
        }
        transactionTemplate.executeWithoutResult(status -> {
            // Row lock: a second BE instance starting at the same time waits here, then sees the new version.
            Integer locked = storedVersion(true);
            if (locked == null || locked >= JobSearchDocuments.VERSION) {
                return;
            }
            List<UUID> jobIds = jdbcTemplate.queryForList("SELECT id FROM job", UUID.class);
            jobSearchReindexer.reindex(jobIds);
            jdbcTemplate.update("UPDATE search_document_state SET version = ?, updated_at = now() WHERE id = 1",
                    JobSearchDocuments.VERSION);
            log.info("Rewrote {} job search documents from version {} to {}", jobIds.size(), locked, JobSearchDocuments.VERSION);
        });
    }

    private Integer storedVersion(boolean lock) {
        List<Integer> versions = jdbcTemplate.queryForList(
                "SELECT version FROM search_document_state WHERE id = 1" + (lock ? " FOR UPDATE" : ""), Integer.class);
        return versions.isEmpty() ? null : versions.get(0);
    }

    private boolean mapped(List<String> fields) {
        try {
            GetMappingResponse response = elasticsearchClient.indices().getMapping(request -> request.index(properties.getIndex()));
            return !response.result().isEmpty() && response.result().values().stream()
                    .allMatch(index -> index.mappings() != null && index.mappings().properties().keySet().containsAll(fields));
        } catch (IOException | ElasticsearchException exception) {
            log.warn("Cannot read the mapping of '{}': {}", properties.getIndex(), exception.toString());
            return false;
        }
    }
}

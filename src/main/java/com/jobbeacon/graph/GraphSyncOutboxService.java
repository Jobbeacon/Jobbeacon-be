package com.jobbeacon.graph;

import com.jobbeacon.entity.GraphSyncOutbox;
import com.jobbeacon.repository.GraphSyncOutboxRepository;
import com.jobbeacon.utils.UuidUtils;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.core.namedparam.SqlParameterSource;
import org.springframework.stereotype.Service;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.UUID;

/**
 * Records that an entity changed and must be re-synced to the recommendation graph. Call it inside the transaction
 * that makes the change, so the row commits (or rolls back) together with it. The recommendation service streams the
 * table through CDC and re-reads the entity's current state through the internal API.
 *
 * <p>Always written, even while the recommendation service is not running: its replication slot picks up from where
 * it stopped, and a first start replays the existing rows.
 */
@Service
@RequiredArgsConstructor
public class GraphSyncOutboxService {

    private static final int BATCH = 1000;

    private final GraphSyncOutboxRepository outboxRepository;
    private final NamedParameterJdbcTemplate jdbc;

    public void jobChanged(UUID jobId) {
        append(GraphEntityType.JOB, jobId);
    }

    /** The user's CV skills or saved jobs changed; the whole candidate is re-read when synced. */
    public void candidateChanged(UUID userId) {
        append(GraphEntityType.CANDIDATE, userId);
    }

    /** Bulk form of {@link #jobChanged}, for admin changes that touch many jobs at once (e.g. deleting a skill). */
    public void jobsChanged(Collection<UUID> jobIds) {
        appendAll(GraphEntityType.JOB, jobIds);
    }

    /** Bulk form of {@link #candidateChanged}. */
    public void candidatesChanged(Collection<UUID> userIds) {
        appendAll(GraphEntityType.CANDIDATE, userIds);
    }

    /** A plain JDBC batch: saving entities with an assigned id would make JPA select each row first. */
    private void appendAll(GraphEntityType type, Collection<UUID> entityIds) {
        if (entityIds == null || entityIds.isEmpty()) {
            return;
        }
        List<UUID> ids = List.copyOf(new LinkedHashSet<>(entityIds));
        Timestamp now = Timestamp.from(Instant.now());
        for (int from = 0; from < ids.size(); from += BATCH) {
            SqlParameterSource[] rows = ids.subList(from, Math.min(from + BATCH, ids.size())).stream()
                .map(id -> new MapSqlParameterSource()
                    .addValue("id", UuidUtils.v7())
                    .addValue("type", type.name())
                    .addValue("entityId", id)
                    .addValue("createdAt", now))
                .toArray(SqlParameterSource[]::new);
            jdbc.batchUpdate("""
                insert into graph_sync_outbox (id, entity_type, entity_id, created_at)
                values (:id, :type, :entityId, :createdAt)
                """, rows);
        }
    }

    private void append(GraphEntityType type, UUID entityId) {
        GraphSyncOutbox row = new GraphSyncOutbox();
        row.setId(UuidUtils.v7());
        row.setEntityType(type);
        row.setEntityId(entityId);
        row.setCreatedAt(Instant.now());
        outboxRepository.save(row);
    }
}

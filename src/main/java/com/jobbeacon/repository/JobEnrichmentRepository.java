package com.jobbeacon.repository;

import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

import java.sql.Array;
import java.sql.SQLException;
import java.util.Arrays;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Jobs saved while Gemini could not be used, whose category or new skills are still to be filled in
 * ({@code job_enrichment_pending}, see {@code JobEnrichmentWorker}).
 */
@Repository
@RequiredArgsConstructor
public class JobEnrichmentRepository {

    private final NamedParameterJdbcTemplate jdbc;

    public record Pending(UUID jobId, boolean categoryPending, String industry, List<String> rawSkills, int attempts) {
    }

    /**
     * Records what is missing for the job, replacing what was recorded before (the posting is newer); with nothing
     * missing, removes the row. Call in the transaction that saves the job.
     */
    public void save(UUID jobId, boolean categoryPending, String industry, Collection<String> rawSkills) {
        if (!categoryPending && rawSkills.isEmpty()) {
            remove(jobId);
            return;
        }
        jdbc.update("""
                insert into job_enrichment_pending (job_id, category_pending, industry, raw_skills)
                values (:jobId, :categoryPending, :industry, :rawSkills::text[])
                on conflict (job_id) do update set category_pending = excluded.category_pending,
                    industry = excluded.industry, raw_skills = excluded.raw_skills,
                    attempts = 0, next_attempt_at = now()
                """, new MapSqlParameterSource()
                .addValue("jobId", jobId)
                .addValue("categoryPending", categoryPending)
                .addValue("industry", industry)
                .addValue("rawSkills", rawSkills.toArray(String[]::new)));
    }

    public void remove(UUID jobId) {
        jdbc.update("delete from job_enrichment_pending where job_id = :jobId", Map.of("jobId", jobId));
    }

    /** The rows due now, oldest first. */
    public List<Pending> findDue(int limit) {
        return jdbc.query("""
                select job_id, category_pending, industry, raw_skills, attempts
                from job_enrichment_pending
                where next_attempt_at <= now()
                order by next_attempt_at, created_at
                limit :limit
                """, Map.of("limit", limit), (rs, i) -> new Pending(
                rs.getObject("job_id", UUID.class),
                rs.getBoolean("category_pending"),
                rs.getString("industry"),
                strings(rs.getArray("raw_skills")),
                rs.getInt("attempts")));
    }

    /** Keeps only what is still missing, or removes the row when nothing is. */
    public void update(UUID jobId, boolean categoryPending, Collection<String> rawSkills) {
        if (!categoryPending && rawSkills.isEmpty()) {
            remove(jobId);
            return;
        }
        jdbc.update("""
                update job_enrichment_pending set category_pending = :categoryPending, raw_skills = :rawSkills::text[]
                where job_id = :jobId
                """, new MapSqlParameterSource()
                .addValue("jobId", jobId)
                .addValue("categoryPending", categoryPending)
                .addValue("rawSkills", rawSkills.toArray(String[]::new)));
    }

    /** A failure that is not Gemini being unavailable: try again later, waiting longer each time. */
    public void countFailure(UUID jobId) {
        jdbc.update("""
                update job_enrichment_pending set attempts = attempts + 1,
                    next_attempt_at = now() + least(interval '1 hour' * power(2, attempts), interval '1 day')
                where job_id = :jobId
                """, Map.of("jobId", jobId));
    }

    public long count() {
        Long count = jdbc.queryForObject("select count(*) from job_enrichment_pending", Map.of(), Long.class);
        return count == null ? 0 : count;
    }

    private static List<String> strings(Array array) throws SQLException {
        if (array == null) {
            return List.of();
        }
        return Arrays.asList((String[]) array.getArray());
    }
}

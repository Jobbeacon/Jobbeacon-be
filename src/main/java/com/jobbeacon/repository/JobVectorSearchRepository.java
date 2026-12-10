package com.jobbeacon.repository;

import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

import java.util.Arrays;
import java.util.List;
import java.util.UUID;

/** Jobs closest in meaning to a query vector (pgvector cosine), any status: search filters are applied in Elasticsearch. */
@Repository
@RequiredArgsConstructor
public class JobVectorSearchRepository {

    private final NamedParameterJdbcTemplate jdbc;

    public record VectorHit(UUID jobId, double similarity) {
    }

    /** Up to {@code k} jobs embedded with {@code model}, cosine similarity >= {@code minSimilarity}, closest first. */
    public List<VectorHit> nearest(float[] vector, String model, int k, double minSimilarity) {
        if (vector == null || vector.length == 0 || k <= 0) {
            return List.of();
        }
        MapSqlParameterSource params = new MapSqlParameterSource()
                .addValue("v", Arrays.toString(vector))
                .addValue("model", model)
                .addValue("k", k)
                .addValue("min", minSimilarity);
        return jdbc.query("""
                select job_id, 1 - (embedding <=> cast(:v as vector)) as similarity
                from job_embedding
                where embedding is not null and model = :model
                  and 1 - (embedding <=> cast(:v as vector)) >= :min
                order by embedding <=> cast(:v as vector), job_id
                limit :k
                """, params, (rs, row) -> new VectorHit(rs.getObject("job_id", UUID.class), rs.getDouble("similarity")));
    }
}

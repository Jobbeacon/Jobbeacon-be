package com.jobbeacon.assistant;

import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

/** The SQL behind the CV-job match: which required skills a CV has, has something close to, or lacks. */
@Repository
@RequiredArgsConstructor
public class SkillMatchRepository {

    /**
     * Every skill the job asks for, with the CV's own entry for it (if any) and the CV skill closest to it by
     * embedding (excluding the skill itself). pgvector's {@code <=>} is the cosine distance.
     */
    private static final String JOB_SKILLS_AGAINST_CV = """
            select s.id, s.name, c.skill_id is not null as in_cv, c.confidence, c.experience_months,
                   rel.name as related_name, rel.similarity
            from job_skill_mapping js
            join skill s on s.id = js.skill_id
            left join cv_skill_mapping c on c.cv_profile_id = :cv and c.skill_id = s.id
            left join lateral (
                select cs.name, 1 - (s.embedding <=> cs.embedding) as similarity
                from cv_skill_mapping c2
                join skill cs on cs.id = c2.skill_id
                where c2.cv_profile_id = :cv and cs.id <> s.id
                  and s.embedding is not null and cs.embedding is not null
                order by s.embedding <=> cs.embedding
                limit 1
            ) rel on true
            where js.job_id = :job
            order by s.name
            """;

    /**
     * Share of comparable jobs that ask for each skill: jobs sharing a category with this one, or every job when it
     * has no category.
     */
    private static final String SKILL_DEMAND = """
            with cats as (select category_id from job_category_mapping where job_id = :job),
            peers as (
                select distinct m.job_id from job_category_mapping m where m.category_id in (select category_id from cats)
                union
                select j.id from job j where not exists (select 1 from cats)
            )
            select js.skill_id, count(distinct js.job_id) * 1.0 / greatest((select count(*) from peers), 1) as share,
                   exists (select 1 from cats) as by_category
            from job_skill_mapping js
            join peers p on p.job_id = js.job_id
            where js.skill_id in (:skills)
            group by js.skill_id
            """;

    private final NamedParameterJdbcTemplate jdbc;

    /**
     * @param confidence       the CV's confidence for this exact skill; null when the CV doesn't list it
     * @param relatedSimilarity cosine similarity of {@code relatedName}; null when the CV has no embedded skill
     */
    public record JobSkillRow(
            UUID skillId,
            String name,
            Double confidence,
            boolean inCv,
            Integer experienceMonths,
            String relatedName,
            Double relatedSimilarity) {
    }

    /** @param byCategory whether the shares are among jobs of the same category (otherwise among all jobs) */
    public record Demand(Map<UUID, Double> shareBySkill, boolean byCategory) {
    }

    public List<JobSkillRow> jobSkillsAgainstCv(UUID jobId, UUID cvProfileId) {
        MapSqlParameterSource params = new MapSqlParameterSource().addValue("job", jobId).addValue("cv", cvProfileId);
        return jdbc.query(JOB_SKILLS_AGAINST_CV, params, (rs, row) -> new JobSkillRow(
                rs.getObject("id", UUID.class),
                rs.getString("name"),
                rs.getObject("confidence") == null ? null : rs.getDouble("confidence"),
                rs.getBoolean("in_cv"),
                rs.getObject("experience_months") == null ? null : rs.getInt("experience_months"),
                rs.getString("related_name"),
                rs.getObject("similarity") == null ? null : rs.getDouble("similarity")));
    }

    public Demand demand(UUID jobId, Collection<UUID> skillIds) {
        if (skillIds.isEmpty()) {
            return new Demand(Map.of(), false);
        }
        MapSqlParameterSource params = new MapSqlParameterSource().addValue("job", jobId).addValue("skills", skillIds);
        Map<UUID, Double> shares = new HashMap<>();
        boolean[] byCategory = {false};
        jdbc.query(SKILL_DEMAND, params, rs -> {
            shares.put(rs.getObject("skill_id", UUID.class), rs.getDouble("share"));
            byCategory[0] = rs.getBoolean("by_category");
        });
        return new Demand(shares, byCategory[0]);
    }
}

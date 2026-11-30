package com.jobbeacon.repository;

import com.jobbeacon.entity.Skill;
import com.jobbeacon.repository.projection.SkillDistance;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

@Repository
public interface SkillRepository extends BaseRepository<Skill> {
    Optional<Skill> findByNameIgnoreCase(String name);

    Optional<Skill> findByNormalizedName(String normalizedName);

    @Query("""
            select new com.jobbeacon.repository.projection.SkillDistance(s, cosine_distance(s.embedding, :embedding))
            from Skill s
            where s.embedding is not null and cosine_distance(s.embedding, :embedding) < :maxDistance
            order by cosine_distance(s.embedding, :embedding) asc
            """)
    List<SkillDistance> findNearestSkills(
            @Param("embedding") float[] embedding,
            @Param("maxDistance") double maxDistance,
            Pageable pageable
    );

    /**
     * Names of every skill for the CV gazetteer, without loading embeddings.
     */
    @Query("""
            select s.id as id, s.name as name, s.normalizedName as normalizedName
            from Skill s
            where s.name is not null
            order by s.id asc
            """)
    List<SkillNameRow> findAllNameRowsOrderByIdAsc();

    /**
     * Number of jobs mapped to each skill that has at least one job. Runs outside any caller
     * transaction ({@code NOT_SUPPORTED}) so a failure here cannot mark that transaction rollback-only.
     */
    @Transactional(propagation = Propagation.NOT_SUPPORTED, readOnly = true)
    @Query(value = """
            select m.skill_id as "skillId", count(m.job_id) as "jobCount"
            from job_skill_mapping m
            group by m.skill_id
            """, nativeQuery = true)
    List<SkillJobCountRow> countJobsBySkill();

    interface SkillNameRow {
        UUID getId();

        String getName();

        String getNormalizedName();
    }

    interface SkillJobCountRow {
        UUID getSkillId();

        Long getJobCount();
    }
}

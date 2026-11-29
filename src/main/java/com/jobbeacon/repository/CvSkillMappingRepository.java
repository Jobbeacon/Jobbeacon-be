package com.jobbeacon.repository;

import com.jobbeacon.entity.CvSkillMapping;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.UUID;

@Repository
public interface CvSkillMappingRepository extends JpaRepository<CvSkillMapping, CvSkillMapping.CvSkillMappingId> {

    List<CvSkillMapping> findByIdCvProfileId(UUID cvProfileId);

    @Transactional
    @Modifying(flushAutomatically = true)
    @Query("delete from CvSkillMapping m where m.id.cvProfileId = :cvProfileId")
    int deleteByCvProfileId(@Param("cvProfileId") UUID cvProfileId);

    @Transactional
    /** Removes the skills a previous CV upload brought in, keeping the ones the user added. */
    @Modifying(flushAutomatically = true)
    @Query("delete from CvSkillMapping m where m.id.cvProfileId = :cvProfileId and m.source = :source")
    int deleteByCvProfileIdAndSource(@Param("cvProfileId") UUID cvProfileId, @Param("source") String source);

    @Modifying(flushAutomatically = true)
    @Query("delete from CvSkillMapping m where m.id.cvProfileId = :cvProfileId and m.id.skillId = :skillId")
    int deleteByCvProfileIdAndSkillId(@Param("cvProfileId") UUID cvProfileId, @Param("skillId") UUID skillId);
}

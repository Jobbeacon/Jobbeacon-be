package com.jobbeacon.llm.tool;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.jobbeacon.assistant.AssistantContextLoader;
import com.jobbeacon.assistant.dto.JobMatchResponse;
import com.jobbeacon.dto.cv.CvParsedPayload;
import com.jobbeacon.entity.CvProfile;
import com.jobbeacon.entity.CvSkillMapping;
import com.jobbeacon.entity.Province;
import com.jobbeacon.entity.Skill;
import com.jobbeacon.entity.UserJobPreference;
import com.jobbeacon.exception.base.BaseException;
import com.jobbeacon.repository.CvProfileRepository;
import com.jobbeacon.repository.CvSkillMappingRepository;
import com.jobbeacon.repository.UserJobPreferenceRepository;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/** The two tools that read the signed-in user's own data: get_my_profile and match_job_with_cv. */
class AgentProfileToolsTest {

  private final UUID userId = UUID.randomUUID();
  private final UUID jobId = UUID.randomUUID();
  private final CvProfileRepository cvProfiles = mock(CvProfileRepository.class);
  private final CvSkillMappingRepository cvSkills = mock(CvSkillMappingRepository.class);
  private final UserJobPreferenceRepository preferences = mock(UserJobPreferenceRepository.class);
  private final AssistantContextLoader contextLoader = mock(AssistantContextLoader.class);

  private final GetMyProfileTool profileTool = new GetMyProfileTool(cvProfiles, cvSkills, preferences);
  private final MatchJobWithCvTool matchTool = new MatchJobWithCvTool(contextLoader);

  @Test
  @SuppressWarnings("unchecked")
  void profileHasTheCvAndPreferencesUsefulForASearch() {
    CvProfile cv = new CvProfile();
    cv.setId(UUID.randomUUID());
    cv.setUserId(userId);
    cv.setCurrentTitle("Backend Developer");
    cv.setTotalMonthsExperience(36);
    cv.setSummary("Ba năm làm Java.");
    cv.setExperiences(List.of(new CvParsedPayload.Experience("Backend Developer", "XYZ", "2023-01", null, true,
        "Làm API", List.of("Java"))));
    when(cvProfiles.findByUserId(userId)).thenReturn(Optional.of(cv));
    when(cvSkills.findByIdCvProfileId(cv.getId())).thenReturn(List.of(
        CvSkillMapping.builder().skill(Skill.builder().name("Java").build()).build(),
        CvSkillMapping.builder().skill(Skill.builder().name("Spring Boot").build()).build(),
        CvSkillMapping.builder().skill(Skill.builder().name("Java").build()).build()));
    Province hcm = new Province();
    hcm.setNameLocal("Hồ Chí Minh");
    UserJobPreference preference = new UserJobPreference();
    preference.setUserId(userId);
    preference.setDesiredTitles(List.of("Backend Developer"));
    preference.setProvinces(Set.of(hcm));
    preference.setExpectedSalaryMin(25_000_000L);
    when(preferences.findByUserId(userId)).thenReturn(Optional.of(preference));

    Map<String, Object> profile = (Map<String, Object>) profileTool.execute(new ToolContext(userId), Map.of());

    assertThat((Map<String, Object>) profile.get("cv"))
        .containsEntry("current_title", "Backend Developer")
        .containsEntry("total_months_experience", 36)
        .containsEntry("skills", List.of("Java", "Spring Boot"))
        .containsEntry("recent_experiences", List.of("Backend Developer · XYZ · 2023-01 - nay"));
    assertThat((Map<String, Object>) profile.get("preferences"))
        .containsEntry("desired_titles", List.of("Backend Developer"))
        .containsEntry("provinces", List.of("Hồ Chí Minh"))
        .containsEntry("expected_salary_min", 25_000_000L)
        .containsEntry("salary_period", "MONTH")
        .doesNotContainKey("currency");
    assertThat(profile).doesNotContainKey("note");
  }

  @Test
  @SuppressWarnings("unchecked")
  void emptyProfileTellsTheModelToSuggestUploadingACv() {
    when(cvProfiles.findByUserId(userId)).thenReturn(Optional.empty());
    when(preferences.findByUserId(userId)).thenReturn(Optional.empty());

    Map<String, Object> profile = (Map<String, Object>) profileTool.execute(new ToolContext(userId), Map.of());

    assertThat(profile).containsEntry("cv", null).containsEntry("preferences", null);
    assertThat((String) profile.get("note")).contains("tải CV");
  }

  @Test
  void profileWithNullsSurvivesTheRegistry() {
    when(cvProfiles.findByUserId(userId)).thenReturn(Optional.empty());
    when(preferences.findByUserId(userId)).thenReturn(Optional.empty());
    LlmToolRegistry registry = new LlmToolRegistry(List.of(profileTool), new ObjectMapper());

    Map<String, Object> result = registry.run(new ToolContext(userId), GetMyProfileTool.NAME, Map.of());

    assertThat(result).containsKey("result").doesNotContainKey("error");
  }

  @Test
  @SuppressWarnings("unchecked")
  void matchReportsTheComputedScoreAndTheMostDemandedGapsFirst() {
    when(contextLoader.match(userId, jobId)).thenReturn(new JobMatchResponse(72, 0.7, 1.0,
        List.of(new JobMatchResponse.MatchedSkill("Java", 0.9, 36)),
        List.of(new JobMatchResponse.RelatedSkill("MySQL", "PostgreSQL", 0.82)),
        List.of(new JobMatchResponse.MissingSkill("Kafka", 0.2), new JobMatchResponse.MissingSkill("Docker", 0.6)),
        24, 36, "category"));

    Map<String, Object> match = (Map<String, Object>) matchTool.execute(new ToolContext(userId),
        Map.of("jobId", jobId.toString()));

    assertThat(match)
        .containsEntry("job_id", jobId.toString())
        .containsEntry("score", 72)
        .containsEntry("required_months", 24)
        .containsEntry("have_months", 36)
        .containsEntry("matched_skills", List.of("Java"))
        .containsEntry("related_skills", List.of("MySQL (đã có PostgreSQL)"))
        .containsEntry("missing_skills", List.of("Docker", "Kafka"))
        .doesNotContainKey("note");
    assertThat(matchTool.compact(match)).containsOnlyKeys("job_id", "score", "missing_skills", "note");
  }

  @Test
  void matchWithoutACvGivesTheModelTheErrorCode() {
    when(contextLoader.match(userId, jobId)).thenThrow(new BaseException("cv_required", "cv_required", 400, null));
    LlmToolRegistry registry = new LlmToolRegistry(List.of(matchTool), new ObjectMapper());

    Map<String, Object> result = registry.run(new ToolContext(userId), MatchJobWithCvTool.NAME,
        Map.of("jobId", jobId.toString()));

    assertThat(result).containsEntry("error", "cv_required");
  }

  @Test
  void matchRejectsAnIdThatIsNotAUuid() {
    assertThatThrownBy(() -> matchTool.execute(new ToolContext(userId), Map.of("jobId", "tin-so-1")))
        .isInstanceOf(IllegalArgumentException.class);
  }
}

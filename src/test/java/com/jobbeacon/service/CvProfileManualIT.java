package com.jobbeacon.service;

import static org.assertj.core.api.Assertions.assertThat;

import com.jobbeacon.cv.ManualCvProfile;
import com.jobbeacon.dto.cv.CvParsedPayload;
import com.jobbeacon.entity.User;
import com.jobbeacon.graph.GraphSyncOutboxService;
import com.jobbeacon.repository.SemanticEmbeddingRepository;
import com.jobbeacon.repository.UserRepository;
import com.jobbeacon.service.CvProfileService.CvProfileView;
import com.jobbeacon.service.CvProfileService.SkillEntry;
import com.jobbeacon.service.impl.CvProfileServiceImpl;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

/**
 * A profile typed in by the user, and skills added by hand surviving a CV upload. Runs on a Postgres built by the
 * full Liquibase changelog, including the skill source column.
 */
@DataJpaTest
@Testcontainers
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Import({CvProfileServiceImpl.class, GraphSyncOutboxService.class, SemanticEmbeddingRepository.class})
// The service commits each call in its own transaction, as it does behind the controller.
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class CvProfileManualIT {

  @Container
  private static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>(
      DockerImageName.parse("pgvector/pgvector:pg16").asCompatibleSubstituteFor("postgres"));

  @DynamicPropertySource
  static void datasource(DynamicPropertyRegistry registry) {
    registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
    registry.add("spring.datasource.username", POSTGRES::getUsername);
    registry.add("spring.datasource.password", POSTGRES::getPassword);
  }

  @Autowired
  private CvProfileService service;
  @Autowired
  private UserRepository userRepository;
  @Autowired
  private JdbcTemplate jdbc;

  private final UUID userId = UUID.randomUUID();
  private final UUID java = UUID.randomUUID();
  private final UUID docker = UUID.randomUUID();
  private final UUID sql = UUID.randomUUID();

  @BeforeEach
  void seed() {
    userRepository.saveAndFlush(User.builder().id(userId).firebaseUid(userId.toString())
        .email(userId + "@test.local").build());
    for (Map.Entry<UUID, String> skill : Map.of(java, "Java", docker, "Docker", sql, "SQL").entrySet()) {
      jdbc.update("INSERT INTO skill (id, name, normalized_name) VALUES (?, ?, ?)",
          skill.getKey(), skill.getValue(), skill.getValue().toLowerCase() + "-" + userId);
    }
  }

  @Test
  void skillsAddedByHandSurviveAnUploadWhileTheOldCvsSkillsAreReplaced() {
    service.addSkill(userId, docker);
    service.saveParsed(userId, cv(skill(java, 0.9), skill(docker, 0.7)), "test");
    service.saveParsed(userId, cv(skill(sql, 0.8)), "test");

    Map<String, SkillEntry> skills = skillsByName(service.getProfile(userId));
    // Java came with the first CV and left with it; Docker was added by hand and stays, with the details the
    // first CV gave it; SQL comes from the second CV.
    assertThat(skills).containsOnlyKeys("Docker", "SQL");
    assertThat(skills.get("Docker").manual()).isTrue();
    assertThat(skills.get("Docker").confidence()).isEqualByComparingTo("0.7");
    assertThat(skills.get("SQL").manual()).isFalse();
    assertThat(jdbc.queryForObject(
        "SELECT count(*) FROM graph_sync_outbox WHERE entity_id = ?", Integer.class, userId)).isPositive();
  }

  @Test
  void aTypedProfileIsStoredLikeAnExtractedOneAndKeepsItsSkills() {
    service.addSkill(userId, java);

    CvProfileView view = service.updateProfile(userId, new ManualCvProfile.Input(
        "Backend Developer", "Java developer.", null,
        List.of(new ManualCvProfile.ExperienceInput("Developer", "ABC", "2024-01", "2024-12", false, "APIs")),
        List.of(new ManualCvProfile.EducationInput("HUST", "Kỹ sư", "CNTT", "2019", "2023"))));

    assertThat(view.profile().getCurrentTitle()).isEqualTo("Backend Developer");
    assertThat(view.profile().getTotalMonthsExperience()).isEqualTo(12);
    assertThat(view.profile().getParsedAt()).isNull();
    assertThat(view.skills()).extracting(SkillEntry::skillName).containsExactly("Java");

    CvProfileView reloaded = service.getProfile(userId);
    assertThat(reloaded.profile().getExperiences()).singleElement()
        .satisfies(experience -> assertThat(experience.startDate()).isEqualTo("2024-01"));
    assertThat(reloaded.profile().getEducations()).hasSize(1);
  }

  private static CvParsedPayload.SkillItem skill(UUID id, double confidence) {
    return new CvParsedPayload.SkillItem("raw", id, null, confidence, null, null, null);
  }

  private static CvParsedPayload cv(CvParsedPayload.SkillItem... skills) {
    return new CvParsedPayload(null, "Developer", null, List.of(), List.of(), List.of(), List.of(), List.of(),
        List.of(skills), List.of(), 12);
  }

  private static Map<String, SkillEntry> skillsByName(CvProfileView view) {
    return view.skills().stream().collect(Collectors.toMap(SkillEntry::skillName, skill -> skill));
  }
}

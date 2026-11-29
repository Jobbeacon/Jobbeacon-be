package com.jobbeacon.assistant;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

import com.jobbeacon.assistant.SkillMatchRepository.Demand;
import com.jobbeacon.assistant.SkillMatchRepository.JobSkillRow;
import com.jobbeacon.entity.User;
import jakarta.persistence.EntityManager;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

/** The match SQL (exact, closest by embedding, demand among peer jobs) on a Postgres built by the Liquibase changelog. */
@DataJpaTest
@Testcontainers
@Import(SkillMatchRepository.class)
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
class SkillMatchRepositoryIT {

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
  private SkillMatchRepository repository;
  @Autowired
  private EntityManager entityManager;
  @Autowired
  private JdbcTemplate jdbc;

  private final UUID java = UUID.randomUUID();
  private final UUID postgres = UUID.randomUUID();
  private final UUID mysql = UUID.randomUUID();
  private final UUID docker = UUID.randomUUID();
  private final UUID linux = UUID.randomUUID();
  private final UUID kubernetes = UUID.randomUUID();
  private final UUID job = UUID.randomUUID();
  private final UUID cv = UUID.randomUUID();

  @BeforeEach
  void seed() {
    // Embeddings on separate axes, except MySQL (cosine 0.85 to PostgreSQL) and Linux (0.6 to Docker).
    skill(java, "Java", Map.of(0, 1.0));
    skill(postgres, "PostgreSQL", Map.of(2, 1.0));
    skill(mysql, "MySQL", Map.of(2, 0.85, 3, Math.sqrt(1 - 0.85 * 0.85)));
    skill(docker, "Docker", Map.of(4, 1.0));
    skill(linux, "Linux", Map.of(4, 0.6, 5, 0.8));
    skill(kubernetes, "Kubernetes", Map.of(6, 1.0));

    jdbc.update("INSERT INTO job (id, title) VALUES (?, 'Backend Engineer')", job);
    for (UUID skill : List.of(java, postgres, docker, kubernetes)) {
      jdbc.update("INSERT INTO job_skill_mapping (job_id, skill_id) VALUES (?, ?)", job, skill);
    }

    UUID user = UUID.randomUUID();
    entityManager.persist(User.builder().id(user).firebaseUid(user.toString()).email(user + "@test.local").build());
    entityManager.flush();
    jdbc.update("INSERT INTO cv_profile (id, user_id) VALUES (?, ?)", cv, user);
    jdbc.update("INSERT INTO cv_skill_mapping (cv_profile_id, skill_id, confidence) VALUES (?, ?, 0.9)", cv, java);
    jdbc.update("INSERT INTO cv_skill_mapping (cv_profile_id, skill_id) VALUES (?, ?)", cv, mysql);
    jdbc.update("INSERT INTO cv_skill_mapping (cv_profile_id, skill_id) VALUES (?, ?)", cv, linux);
  }

  @Test
  void eachRequiredSkillComesWithTheCvsEntryAndItsClosestCvSkill() {
    Map<String, JobSkillRow> rows = repository.jobSkillsAgainstCv(job, cv).stream()
        .collect(Collectors.toMap(JobSkillRow::name, row -> row));

    assertThat(rows).containsOnlyKeys("Java", "PostgreSQL", "Docker", "Kubernetes");
    assertThat(rows.get("Java").inCv()).isTrue();
    assertThat(rows.get("Java").confidence()).isCloseTo(0.9, within(1e-6));
    assertThat(rows.get("PostgreSQL").inCv()).isFalse();
    assertThat(rows.get("PostgreSQL").relatedName()).isEqualTo("MySQL");
    assertThat(rows.get("PostgreSQL").relatedSimilarity()).isCloseTo(0.85, within(1e-3));
    assertThat(rows.get("Docker").relatedName()).isEqualTo("Linux");
    assertThat(rows.get("Docker").relatedSimilarity()).isCloseTo(0.6, within(1e-3));
    assertThat(rows.get("Kubernetes").relatedSimilarity()).isCloseTo(0.0, within(1e-3));
  }

  @Test
  void demandIsAmongJobsOfTheSameCategoryOrAllJobsWithoutOne() {
    UUID backend = UUID.randomUUID();
    UUID other = UUID.randomUUID();
    jdbc.update("INSERT INTO category (id, name) VALUES (?, 'Backend'), (?, 'Ops')", backend, other);
    UUID peer = UUID.randomUUID();
    UUID outsider = UUID.randomUUID();
    jdbc.update("INSERT INTO job (id, title) VALUES (?, 'Peer'), (?, 'Outsider')", peer, outsider);
    jdbc.update("INSERT INTO job_category_mapping (job_id, category_id) VALUES (?, ?), (?, ?), (?, ?)",
        job, backend, peer, backend, outsider, other);
    jdbc.update("INSERT INTO job_skill_mapping (job_id, skill_id) VALUES (?, ?), (?, ?)",
        peer, docker, outsider, kubernetes);

    Demand byCategory = repository.demand(job, List.of(docker, kubernetes));

    assertThat(byCategory.byCategory()).isTrue();
    assertThat(byCategory.shareBySkill().get(docker)).isCloseTo(1.0, within(1e-6));
    assertThat(byCategory.shareBySkill().get(kubernetes)).isCloseTo(0.5, within(1e-6));

    UUID uncategorized = UUID.randomUUID();
    jdbc.update("INSERT INTO job (id, title) VALUES (?, 'No category')", uncategorized);
    Demand overall = repository.demand(uncategorized, List.of(kubernetes));
    assertThat(overall.byCategory()).isFalse();
    assertThat(overall.shareBySkill().get(kubernetes)).isCloseTo(2.0 / 4, within(1e-6));

    assertThat(repository.demand(job, List.of()).shareBySkill()).isEmpty();
  }

  private void skill(UUID id, String name, Map<Integer, Double> axes) {
    String vector = IntStream.range(0, 1536)
        .mapToObj(i -> String.valueOf(axes.getOrDefault(i, 0.0)))
        .collect(Collectors.joining(",", "[", "]"));
    jdbc.update("INSERT INTO skill (id, name, normalized_name, embedding) VALUES (?, ?, ?, ?::vector)",
        id, name, name.toLowerCase(), vector);
  }
}

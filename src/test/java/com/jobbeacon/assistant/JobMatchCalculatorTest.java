package com.jobbeacon.assistant;

import static org.assertj.core.api.Assertions.assertThat;

import com.jobbeacon.assistant.SkillMatchRepository.Demand;
import com.jobbeacon.assistant.SkillMatchRepository.JobSkillRow;
import com.jobbeacon.assistant.dto.JobMatchResponse;
import com.jobbeacon.assistant.dto.JobMatchResponse.MissingSkill;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class JobMatchCalculatorTest {

  private static final UUID DOCKER = UUID.randomUUID();
  private static final UUID KUBERNETES = UUID.randomUUID();

  @Test
  void exactSkillsCountByConfidenceAndCloseOnesCountHalf() {
    List<JobSkillRow> rows = List.of(
        exact("Java", 0.9),
        exact("Spring Boot", 0.2),
        new JobSkillRow(UUID.randomUUID(), "PostgreSQL", null, false, null, "MySQL", 0.81),
        new JobSkillRow(DOCKER, "Docker", null, false, null, "Linux", 0.70));

    JobMatchResponse match = JobMatchCalculator.calculate(rows, new Demand(Map.of(DOCKER, 0.64), true), 0.75, 24, 12);

    // (0.9 + 0.5 floor + 0.5 close + 0) / 4 = 0.475; experience 12 of 24 months.
    assertThat(match.skillScore()).isEqualTo(0.475);
    assertThat(match.experienceScore()).isEqualTo(0.5);
    assertThat(match.score()).isEqualTo(Math.round(100 * (0.75 * 0.475 + 0.25 * 0.5)));
    assertThat(match.relatedSkills()).singleElement().satisfies(skill -> {
      assertThat(skill.required()).isEqualTo("PostgreSQL");
      assertThat(skill.have()).isEqualTo("MySQL");
    });
    assertThat(match.missingSkills()).extracting(MissingSkill::name).containsExactly("Docker");
    assertThat(match.demandScope()).isEqualTo("category");
  }

  @Test
  void missingSkillsComeMostInDemandFirst() {
    List<JobSkillRow> rows = List.of(missing(DOCKER, "Docker"), missing(KUBERNETES, "Kubernetes"));

    JobMatchResponse match = JobMatchCalculator.calculate(rows,
        new Demand(Map.of(DOCKER, 0.2, KUBERNETES, 0.5), false), 0.75, null, 0);

    assertThat(match.missingSkills()).extracting(MissingSkill::name).containsExactly("Kubernetes", "Docker");
    assertThat(match.demandScope()).isEqualTo("all");
  }

  @Test
  void noStatedExperienceCountsAsMetAndNoSkillsMeansNoScore() {
    JobMatchResponse noSkills = JobMatchCalculator.calculate(List.of(), new Demand(Map.of(), false), 0.75, 0, 0);

    assertThat(noSkills.score()).isNull();
    assertThat(noSkills.skillScore()).isNull();
    assertThat(noSkills.experienceScore()).isEqualTo(1.0);
    assertThat(noSkills.requiredMonths()).isNull();

    JobMatchResponse moreThanAsked = JobMatchCalculator.calculate(List.of(exact("Java", null)),
        new Demand(Map.of(), false), 0.75, 12, 60);
    assertThat(moreThanAsked.score()).isEqualTo(100);
  }

  private static JobSkillRow exact(String name, Double confidence) {
    return new JobSkillRow(UUID.randomUUID(), name, confidence, true, null, null, null);
  }

  private static JobSkillRow missing(UUID id, String name) {
    return new JobSkillRow(id, name, null, false, null, null, null);
  }
}

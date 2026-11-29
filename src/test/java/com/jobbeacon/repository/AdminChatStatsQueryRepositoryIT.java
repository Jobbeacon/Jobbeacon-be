package com.jobbeacon.repository;

import static org.assertj.core.api.Assertions.assertThat;

import com.jobbeacon.dto.response.admin.AdminChatStatsResponse.Summary;
import com.jobbeacon.dto.response.admin.AdminChatStatsResponse.ToolStat;
import com.jobbeacon.dto.response.admin.AdminChatStatsResponse.ValueCount;
import com.jobbeacon.dto.response.admin.AdminChatStatsResponse.ZeroResultSearch;
import com.jobbeacon.entity.User;
import com.jobbeacon.llm.ChatTurnLog;
import com.jobbeacon.llm.ChatTurnLog.ToolCallLog;
import com.jobbeacon.repository.admin.AdminChatStatsQueryRepository;
import com.jobbeacon.repository.admin.AdminChatStatsQueryRepository.DayRow;
import com.jobbeacon.utils.AdminTime;
import jakarta.persistence.EntityManager;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.jackson.JacksonAutoConfiguration;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

/** Writing chat logs and the admin statistics SQL, on a Postgres built by the Liquibase changelog. */
@DataJpaTest
@Testcontainers
@Import({ChatTurnLogRepository.class, AdminChatStatsQueryRepository.class, JacksonAutoConfiguration.class})
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
class AdminChatStatsQueryRepositoryIT {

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
  private ChatTurnLogRepository logs;
  @Autowired
  private AdminChatStatsQueryRepository stats;
  @Autowired
  private EntityManager entityManager;

  private final UUID alice = UUID.randomUUID();
  private final UUID bob = UUID.randomUUID();
  private final Instant now = Instant.now();
  private final Instant from = AdminTime.startOf(AdminTime.today().minusDays(6));

  @BeforeEach
  void setUp() {
    for (UUID user : List.of(alice, bob)) {
      entityManager.persist(User.builder().id(user).firebaseUid(user.toString()).email(user + "@test.local").build());
    }
    entityManager.flush();

    Map<String, Object> javaHanoi = Map.of("skills", List.of("Java", "Spring Boot"), "province", List.of("Hà Nội"));
    logs.save(turn(alice, "ok", "gemini-a", 1000, now, 2,
        new ToolCallLog("search_jobs", javaHanoi, true, 12, null),
        new ToolCallLog("get_job_detail", Map.of("jobId", "x"), true, null, null)));
    logs.save(turn(bob, "ok", "gemini-a", 3000, now, 1,
        new ToolCallLog("search_jobs", Map.of("skills", List.of(" java "), "province", "Hà Nội"), true, 3, null),
        new ToolCallLog("search_jobs", Map.of("skills", List.of("java"), "page", 2), true, 3, null)));
    Map<String, Object> rare = Map.of("keywords", "Thợ lặn", "province", List.of("Cà Mau"));
    logs.save(turn(bob, "fallback", "gemini-b", 2000, now, 0,
        new ToolCallLog("search_jobs", rare, true, 0, null),
        new ToolCallLog("search_jobs", withPaging(rare), true, 0, null)));
    logs.save(turn(alice, "error", null, 500, now, 0,
        new ToolCallLog("get_job_detail", Map.of("jobId", "bad"), false, null, "job.not_found")));
    // Outside the window.
    logs.save(turn(alice, "ok", "gemini-a", 9000, now.minus(Duration.ofDays(30)), 5,
        new ToolCallLog("search_jobs", rare, true, 0, null)));
  }

  @Test
  void summaryCountsTurnsUsersFailuresAndToolCallsInTheWindow() {
    Summary summary = stats.summary(from);

    assertThat(summary.turns()).isEqualTo(4);
    assertThat(summary.users()).isEqualTo(2);
    assertThat(summary.failedTurns()).isEqualTo(2);
    assertThat(summary.toolCalls()).isEqualTo(7);
    assertThat(summary.avgLatencyMs()).isEqualTo(1625);
    assertThat(summary.p95LatencyMs()).isBetween(2000L, 3000L);
    assertThat(summary.ungroundedLinks()).isEqualTo(3);
    assertThat(summary.turnsWithUngroundedLinks()).isEqualTo(2);
    assertThat(stats.outcomes(from)).containsExactlyInAnyOrderEntriesOf(
        Map.of("ok", 2L, "fallback", 1L, "error", 1L));
  }

  @Test
  void dailyGroupsByVietnamDate() {
    List<DayRow> daily = stats.daily(from);

    assertThat(daily).singleElement().satisfies(day -> {
      assertThat(day.date()).isEqualTo(now.atZone(AdminTime.ZONE).toLocalDate());
      assertThat(day.turns()).isEqualTo(4);
      assertThat(day.users()).isEqualTo(2);
      assertThat(day.failedTurns()).isEqualTo(2);
    });
  }

  @Test
  void toolsAndModels() {
    assertThat(stats.tools(from)).containsExactlyInAnyOrder(
        new ToolStat("search_jobs", 5, 0, 2),
        new ToolStat("get_job_detail", 2, 1, 0));
    assertThat(stats.models(from)).extracting(model -> model.model() + ":" + model.turns())
        .containsExactly("gemini-a:2", "gemini-b:1");
  }

  @Test
  void topValuesCountNewSearchesOnlyAndIgnoreCaseAndSpaces() {
    List<ValueCount> skills = stats.topSearchValues(from, "skills", 10);
    List<ValueCount> provinces = stats.topSearchValues(from, "province", 10);

    assertThat(skills).extracting(ValueCount::count).containsExactly(2L, 1L);
    assertThat(skills.get(0).value()).isEqualToIgnoringCase("java");
    // The retry of the rare search with page 1 and another sort is a new search; bob's page 2 is not.
    assertThat(provinces).containsExactly(new ValueCount("Cà Mau", 2), new ValueCount("Hà Nội", 2));
    assertThat(stats.topSearchValues(from, "keywords", 10)).containsExactly(new ValueCount("Thợ lặn", 2));
  }

  @Test
  void zeroResultSearchesGroupTheSameFiltersWhateverThePagingOrSort() {
    List<ZeroResultSearch> zero = stats.zeroResultSearches(from, 10);

    assertThat(zero).singleElement().satisfies(search -> {
      assertThat(search.filters()).isEqualTo(Map.of("keywords", "Thợ lặn", "province", List.of("Cà Mau")));
      assertThat(search.count()).isEqualTo(2);
    });
  }

  @Test
  void deleteOlderThanRemovesOldTurnsWithTheirToolCalls() {
    assertThat(logs.deleteOlderThan(now.minus(Duration.ofDays(7)))).isEqualTo(1);
    assertThat(stats.summary(Instant.EPOCH).turns()).isEqualTo(4);
  }

  private static Map<String, Object> withPaging(Map<String, Object> args) {
    Map<String, Object> paged = new java.util.HashMap<>(args);
    paged.put("page", 1);
    paged.put("sortBy", "posted_date");
    return paged;
  }

  private static ChatTurnLog turn(UUID user, String outcome, String model, long latencyMs, Instant at,
                                  int ungroundedLinks, ToolCallLog... calls) {
    return new ChatTurnLog(UUID.randomUUID(), user, at, model, outcome, calls.length, 100, 20, latencyMs,
        ungroundedLinks, List.of(calls));
  }
}

package com.jobbeacon.graph;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.UUID;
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

/** On a Postgres built by the full Liquibase changelog. */
@DataJpaTest
@Testcontainers
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Import(GraphSyncOutboxService.class)
class GraphSyncOutboxServiceIT {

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
  private GraphSyncOutboxService service;
  @Autowired
  private JdbcTemplate jdbc;

  @BeforeEach
  void clean() {
    jdbc.execute("truncate graph_sync_outbox");
  }

  @Test
  void bulkChangesWriteOneRowPerDistinctEntity() {
    UUID job = UUID.randomUUID();
    UUID otherJob = UUID.randomUUID();
    UUID user = UUID.randomUUID();

    service.jobsChanged(List.of(job, otherJob, job));
    service.candidatesChanged(List.of(user));
    service.jobsChanged(List.of());

    assertThat(jdbc.queryForList("select entity_id from graph_sync_outbox where entity_type = 'JOB'", UUID.class))
        .containsExactlyInAnyOrder(job, otherJob);
    assertThat(jdbc.queryForList("select entity_id from graph_sync_outbox where entity_type = 'CANDIDATE'",
        UUID.class)).containsExactly(user);
    assertThat(jdbc.queryForObject("select count(distinct id) from graph_sync_outbox", Integer.class)).isEqualTo(3);
  }
}

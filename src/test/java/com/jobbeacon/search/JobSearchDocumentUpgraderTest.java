package com.jobbeacon.search;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import co.elastic.clients.elasticsearch.ElasticsearchClient;
import co.elastic.clients.elasticsearch.indices.ElasticsearchIndicesClient;
import co.elastic.clients.elasticsearch.indices.GetMappingResponse;
import co.elastic.clients.elasticsearch.indices.get_mapping.IndexMappingRecord;
import java.io.IOException;
import java.util.List;
import java.util.UUID;
import java.util.function.Function;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;

class JobSearchDocumentUpgraderTest {

  private static final String READ = "SELECT version FROM search_document_state WHERE id = 1";

  private final JdbcTemplate jdbcTemplate = mock(JdbcTemplate.class);
  private final JobSearchReindexer reindexer = mock(JobSearchReindexer.class);
  private final ElasticsearchClient elasticsearchClient = mock(ElasticsearchClient.class);
  private final ElasticsearchIndicesClient indices = mock(ElasticsearchIndicesClient.class);
  private JobSearchDocumentUpgrader upgrader;

  @BeforeEach
  void setUp() {
    when(elasticsearchClient.indices()).thenReturn(indices);
    upgrader = new JobSearchDocumentUpgrader(jdbcTemplate, mock(PlatformTransactionManager.class), reindexer,
        elasticsearchClient, new ElasticsearchProperties());
  }

  @Test
  void doesNothingWhenDocumentsAreAlreadyCurrent() {
    when(jdbcTemplate.queryForList(READ, Integer.class)).thenReturn(List.of(JobSearchDocuments.VERSION));

    upgrader.upgrade();

    verifyNoInteractions(reindexer, indices);
  }

  @Test
  void waitsForSyncWhenTheIndexDoesNotMapTheNewFieldsYet() throws IOException {
    when(jdbcTemplate.queryForList(READ, Integer.class)).thenReturn(List.of(1));
    mapping("title");

    upgrader.upgrade();

    verifyNoInteractions(reindexer);
    verify(jdbcTemplate, never()).update(anyString(), anyInt());
  }

  @Test
  void rewritesEveryJobOnceThenRecordsTheVersion() throws IOException {
    List<UUID> jobs = List.of(UUID.randomUUID(), UUID.randomUUID());
    when(jdbcTemplate.queryForList(READ, Integer.class)).thenReturn(List.of(1));
    when(jdbcTemplate.queryForList(READ + " FOR UPDATE", Integer.class)).thenReturn(List.of(1));
    when(jdbcTemplate.queryForList("SELECT id FROM job", UUID.class)).thenReturn(jobs);
    mapping("title", "places");

    upgrader.upgrade();

    verify(reindexer).reindex(jobs);
    verify(jdbcTemplate).update(anyString(), eq(JobSearchDocuments.VERSION));
  }

  @Test
  void skipsWhenAnotherInstanceUpgradedWhileThisOneWaitedForTheLock() throws IOException {
    when(jdbcTemplate.queryForList(READ, Integer.class)).thenReturn(List.of(1));
    when(jdbcTemplate.queryForList(READ + " FOR UPDATE", Integer.class)).thenReturn(List.of(JobSearchDocuments.VERSION));
    mapping("places");

    upgrader.upgrade();

    verifyNoInteractions(reindexer);
  }

  @SuppressWarnings("unchecked")
  private void mapping(String... fields) throws IOException {
    GetMappingResponse response = GetMappingResponse.of(result -> result.result("jobs-v1", IndexMappingRecord.of(index -> index
        .mappings(mappings -> {
          for (String field : fields) {
            mappings.properties(field, property -> property.keyword(keyword -> keyword));
          }
          return mappings;
        }))));
    when(indices.getMapping(any(Function.class))).thenReturn(response);
  }
}

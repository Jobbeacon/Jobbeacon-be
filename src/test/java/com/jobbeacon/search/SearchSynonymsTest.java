package com.jobbeacon.search;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import co.elastic.clients.elasticsearch.ElasticsearchClient;
import co.elastic.clients.elasticsearch.synonyms.ElasticsearchSynonymsClient;
import java.io.IOException;
import java.time.Clock;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

class SearchSynonymsTest {

  private static final List<String> RULES = List.of(
      "lap trinh vien, programmer, developer, dev, software developer",
      "Kế toán, accountant, accounting",
      "lap trinh, programming",
      "hr => nhan su");

  @Test
  void parsesSolrRulesIntoFoldedTerms() {
    Map<String, Set<String>> rules = SearchSynonyms.parse(RULES);

    assertThat(rules.get("ke toan")).containsExactly("accountant", "accounting");
    assertThat(rules.get("accountant")).containsExactly("ke toan", "accounting");
    assertThat(rules.get("hr")).containsExactly("nhan su");
    assertThat(rules).doesNotContainKey("nhan su");
  }

  @Test
  void expandsExactTermsThenLongEnoughPrefixes() {
    SearchSynonyms synonyms = fixed(RULES);

    assertThat(synonyms.expand("Lập trình viên"))
        .containsExactly("programmer", "developer", "dev", "software developer");
    assertThat(synonyms.expand("lap trinh"))
        .containsExactly("programming");
    assertThat(synonyms.expand("lap trinh v")).contains("developer").doesNotContain("lap trinh vien");
    // Too short a prefix to guess the term.
    assertThat(synonyms.expand("lap")).isEmpty();
    assertThat(synonyms.expand("ke")).isEmpty();
    assertThat(synonyms.expand("  ")).isEmpty();
  }

  @Test
  void failingElasticsearchMeansNoSynonyms() throws IOException {
    ElasticsearchClient client = mock(ElasticsearchClient.class);
    ElasticsearchSynonymsClient synonymsClient = mock(ElasticsearchSynonymsClient.class);
    when(client.synonyms()).thenReturn(synonymsClient);
    when(synonymsClient.getSynonym(org.mockito.ArgumentMatchers.<java.util.function.Function<
        co.elastic.clients.elasticsearch.synonyms.GetSynonymRequest.Builder,
        co.elastic.clients.util.ObjectBuilder<co.elastic.clients.elasticsearch.synonyms.GetSynonymRequest>>>any()))
        .thenThrow(new IOException("down"));

    assertThat(new SearchSynonyms(client, Clock.systemUTC()).expand("ke toan")).isEmpty();
    assertThat(SearchSynonyms.none().expand("ke toan")).isEmpty();
  }

  @Test
  void failedLoadIsRetriedAfterShortTtl() throws IOException {
    ElasticsearchClient client = mock(ElasticsearchClient.class);
    ElasticsearchSynonymsClient synonymsClient = mock(ElasticsearchSynonymsClient.class);
    when(client.synonyms()).thenReturn(synonymsClient);
    co.elastic.clients.elasticsearch.synonyms.GetSynonymResponse ok =
        co.elastic.clients.elasticsearch.synonyms.GetSynonymResponse.of(r -> r.count(1)
            .synonymsSet(s -> s.id("r1").synonyms("ke toan, accountant")));
    when(synonymsClient.getSynonym(org.mockito.ArgumentMatchers.<java.util.function.Function<
        co.elastic.clients.elasticsearch.synonyms.GetSynonymRequest.Builder,
        co.elastic.clients.util.ObjectBuilder<co.elastic.clients.elasticsearch.synonyms.GetSynonymRequest>>>any()))
        .thenThrow(new IOException("down"))
        .thenReturn(ok);
    java.util.concurrent.atomic.AtomicReference<java.time.Instant> now =
        new java.util.concurrent.atomic.AtomicReference<>(java.time.Instant.parse("2026-12-01T00:00:00Z"));
    Clock clock = new Clock() {
      @Override public java.time.ZoneId getZone() { return java.time.ZoneOffset.UTC; }
      @Override public Clock withZone(java.time.ZoneId zone) { return this; }
      @Override public java.time.Instant instant() { return now.get(); }
    };
    SearchSynonyms synonyms = new SearchSynonyms(client, clock);

    assertThat(synonyms.expand("ke toan")).isEmpty();
    now.set(now.get().plus(SearchSynonyms.FAILURE_TTL).minusSeconds(1));
    assertThat(synonyms.expand("ke toan")).isEmpty();
    now.set(now.get().plusSeconds(2));
    assertThat(synonyms.expand("ke toan")).containsExactly("accountant");
    // Loaded fine: now cached for the long TTL.
    now.set(now.get().plus(SearchSynonyms.TTL).minusSeconds(1));
    assertThat(synonyms.expand("ke toan")).containsExactly("accountant");
    org.mockito.Mockito.verify(synonymsClient, org.mockito.Mockito.times(2)).getSynonym(
        org.mockito.ArgumentMatchers.<java.util.function.Function<
            co.elastic.clients.elasticsearch.synonyms.GetSynonymRequest.Builder,
            co.elastic.clients.util.ObjectBuilder<co.elastic.clients.elasticsearch.synonyms.GetSynonymRequest>>>any());
  }

  private static SearchSynonyms fixed(List<String> rules) {
    Map<String, Set<String>> parsed = SearchSynonyms.parse(rules);
    return new SearchSynonyms(null, Clock.systemUTC()) {
      @Override
      Map<String, Set<String>> rules() {
        return parsed;
      }
    };
  }
}

package com.jobbeacon.repository;

import static org.assertj.core.api.Assertions.assertThat;

import co.elastic.clients.elasticsearch.ElasticsearchClient;
import co.elastic.clients.json.jackson.JacksonJsonpMapper;
import co.elastic.clients.transport.rest_client.RestClientTransport;
import com.jobbeacon.dto.request.JobSearchRequest;
import com.jobbeacon.dto.response.JobSearchPageResponse;
import com.jobbeacon.dto.response.JobSummaryResponse;
import com.jobbeacon.search.ElasticsearchProperties;
import com.jobbeacon.utils.dedup.TextNormalizer;
import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.apache.http.HttpHost;
import org.elasticsearch.client.RestClient;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;

/** The keyword search with its fuzzy fallback, on a throwaway Elasticsearch mapped like Jobbeacon-sync's index. */
class JobElasticsearchFuzzyIT {

  private static final String INDEX = "jobs";
  private static final Instant NOW = Instant.now();

  private static final GenericContainer<?> ELASTICSEARCH =
      new GenericContainer<>("docker.elastic.co/elasticsearch/elasticsearch:8.15.3")
          .withEnv("discovery.type", "single-node")
          .withEnv("xpack.security.enabled", "false")
          // A nearly full dev disk must not stop the test index from getting its shard.
          .withEnv("cluster.routing.allocation.disk.threshold_enabled", "false")
          .withEnv("ES_JAVA_OPTS", "-Xms512m -Xmx512m")
          .withExposedPorts(9200)
          .waitingFor(Wait.forHttp("/_cluster/health").forStatusCode(200).withStartupTimeout(Duration.ofMinutes(3)));

  private static RestClient restClient;
  private static ElasticsearchClient client;

  private final JobElasticsearchRepository repository = new JobElasticsearchRepository(client, properties());

  private UUID accountant;
  private UUID constructionAccountant;
  private UUID interiorDesigner;
  private UUID backend;
  private UUID seniorBackend;
  private UUID frontend;
  private UUID lava;

  @BeforeAll
  static void start() {
    ELASTICSEARCH.start();
    restClient = RestClient.builder(new HttpHost(ELASTICSEARCH.getHost(), ELASTICSEARCH.getMappedPort(9200))).build();
    client = new ElasticsearchClient(new RestClientTransport(restClient, new JacksonJsonpMapper()));
  }

  @AfterAll
  static void stop() throws IOException {
    restClient.close();
    ELASTICSEARCH.stop();
  }

  @BeforeEach
  void seed() throws IOException {
    client.indices().delete(request -> request.index(INDEX).ignoreUnavailable(true));
    client.indices().create(request -> request
        .index(INDEX)
        .settings(settings -> settings.numberOfShards("1").numberOfReplicas("0")
            .analysis(analysis -> analysis.analyzer("vi_text", analyzer -> analyzer
                .custom(custom -> custom.tokenizer("standard").filter("lowercase", "asciifolding")))))
        .mappings(mappings -> mappings
            .properties("title", property -> property.text(text -> text.analyzer("vi_text")
                .fields("keyword", field -> field.keyword(keyword -> keyword.ignoreAbove(256)))
                .fields("suggest", field -> field.searchAsYouType(suggest -> suggest.analyzer("vi_text")))))
            .properties("description", property -> property.text(text -> text.analyzer("vi_text")))
            .properties("company_name", property -> property.text(text -> text.analyzer("vi_text")
                .fields("keyword", field -> field.keyword(keyword -> keyword))
                .fields("suggest", field -> field.searchAsYouType(suggest -> suggest.analyzer("vi_text")))))
            .properties("skills", property -> property.object(object -> object
                .properties("id", field -> field.keyword(keyword -> keyword))
                .properties("name", field -> field.text(text -> text.analyzer("vi_text")))))
            .properties("categories", property -> property.object(object -> object
                .properties("id", field -> field.keyword(keyword -> keyword))
                .properties("name", field -> field.text(text -> text.analyzer("vi_text")))))
            .properties("locations", property -> property.text(text -> text.analyzer("vi_text")))
            .properties("province_names", property -> property.text(text -> text.analyzer("vi_text")))
            .properties("employment_type", property -> property.keyword(keyword -> keyword))
            .properties("min_salary", property -> property.long_(number -> number))
            .properties("max_salary", property -> property.long_(number -> number))
            .properties("posted_date", property -> property.date(date -> date))));

    accountant = job("Kế toán tổng hợp", "Công ty Minh Phát", "Kế toán", List.of("Excel", "Kế toán thuế"),
        12_000_000L, 1);
    constructionAccountant = job("Kế toán công trình", "Xây dựng Hòa Bình", "Xây dựng", List.of("Dự toán"),
        25_000_000L, 2);
    interiorDesigner = job("Thiết kế nội thất toàn quốc", "Nội thất Mộc", "Thiết kế", List.of("AutoCAD"),
        18_000_000L, 3);
    backend = job("Backend Developer", "FPT Software", "Công nghệ thông tin", List.of("Spring Boot", "PostgreSQL"),
        30_000_000L, 4);
    seniorBackend = job("Senior Backend Developer", "Tiki", "Công nghệ thông tin", List.of("Golang"),
        45_000_000L, 5);
    frontend = job("Frontend Developer", "VNG", "Công nghệ thông tin", List.of("React"), 28_000_000L, 6);
    lava = job("Kỹ sư bảo trì", "Lava Mobile", "Cơ khí", List.of("Bảo trì máy"), 15_000_000L, 7);
    client.indices().refresh(request -> request.index(INDEX));
  }

  @ParameterizedTest
  @CsvSource({"kế toán,posted_date", "kế toán,relevance", "kế toán,max_salary",
      "developer,posted_date", "developer,relevance", "developer,max_salary"})
  void rightKeywordGivesTheSameJobsInTheSameOrderAsAnExactSearch(String keyword, String sortBy) {
    JobSearchPageResponse result = repository.search(request(keyword, sortBy, null));
    JobSearchPageResponse exact = repository.search(request(keyword, sortBy, true));

    assertThat(result.getContent()).isNotEmpty();
    assertThat(ids(result)).containsExactlyElementsOf(ids(exact));
    assertThat(result.getAmount()).isEqualTo(exact.getAmount());
    assertThat(result.isFuzzy()).isFalse();
    assertThat(result.getDidYouMean()).isNull();
  }

  @Test
  void typoInEnglishTitleFallsBackToFuzzy() {
    JobSearchPageResponse result = repository.search(request("Backend Developr", "relevance", null));

    assertThat(result.isFuzzy()).isTrue();
    assertThat(ids(result)).containsExactlyInAnyOrder(backend, seniorBackend);
    assertThat(result.getAmount()).isEqualTo(2);
    assertThat(result.getDidYouMean()).isEqualTo("Backend Developer");
  }

  @Test
  void typoInVietnameseTitleSuggestsTheAccentedKeyword() {
    JobSearchPageResponse result = repository.search(request("kế tona", null, null));

    assertThat(result.isFuzzy()).isTrue();
    // The words must stay together and in order, so "Thiết kế nội thất toàn quốc" is not a match.
    assertThat(ids(result)).containsExactlyInAnyOrder(accountant, constructionAccountant)
        .doesNotContain(interiorDesigner);
    assertThat(result.getDidYouMean()).isNotNull();
    assertThat(TextNormalizer.fold(result.getDidYouMean())).isEqualTo("ke toan");
  }

  @Test
  void typoInBothWordsStillFindsThePhrase() {
    JobSearchPageResponse result = repository.search(request("ke tona tong hop", null, null));

    assertThat(result.isFuzzy()).isTrue();
    assertThat(ids(result)).containsExactly(accountant);
  }

  @Test
  void fuzzyPhraseNeedsTheTypedOrder() {
    // Like the exact phrase, swapped words are not a match.
    JobSearchPageResponse result = repository.search(request("developr backend", null, null));

    assertThat(result.getContent()).isEmpty();
    assertThat(result.getAmount()).isZero();
    assertThat(result.isFuzzy()).isFalse();
    assertThat(result.getDidYouMean()).isNull();
  }

  @Test
  void fuzzyPhraseMatchesSkillsAndCompanies() {
    JobSearchPageResponse bySkill = repository.search(request("Sprng Boot", null, null));
    assertThat(bySkill.isFuzzy()).isTrue();
    assertThat(ids(bySkill)).containsExactly(backend);
    assertThat(bySkill.getDidYouMean()).isEqualTo("Spring Boot");

    JobSearchPageResponse byCompany = repository.search(request("Xay dumg Hoa Binh", null, null));
    assertThat(byCompany.isFuzzy()).isTrue();
    assertThat(ids(byCompany)).containsExactly(constructionAccountant);
    assertThat(byCompany.getDidYouMean()).isEqualTo("Xây dựng Hòa Bình");
  }

  @Test
  void exactPhraseKeepsWordsTogether() {
    JobSearchPageResponse result = repository.search(request("kế toán", null, null));

    assertThat(result.isFuzzy()).isFalse();
    assertThat(ids(result)).containsExactlyInAnyOrder(accountant, constructionAccountant).doesNotContain(interiorDesigner);
  }

  @Test
  void fuzzyNeedsTheFirstLetterToMatch() {
    JobSearchPageResponse result = repository.search(request("java", null, null));

    assertThat(ids(result)).doesNotContain(lava);
    assertThat(result.getContent()).isEmpty();
    assertThat(result.getAmount()).isZero();
    assertThat(result.isFuzzy()).isFalse();
    assertThat(result.getDidYouMean()).isNull();
  }

  @Test
  void filtersStillApplyToTheFuzzySearch() {
    JobSearchPageResponse byCategory = repository.search(withCategories(request("kế tona", null, null), "Xây dựng"));
    assertThat(byCategory.isFuzzy()).isTrue();
    assertThat(ids(byCategory)).containsExactly(constructionAccountant);
    assertThat(byCategory.getAmount()).isEqualTo(1);

    JobSearchRequest bySalary = request("Backend Developr", null, null);
    bySalary.setMinSalary(40_000_000L);
    JobSearchPageResponse salaryResult = repository.search(bySalary);
    assertThat(salaryResult.isFuzzy()).isTrue();
    assertThat(ids(salaryResult)).containsExactly(seniorBackend);
  }

  @Test
  void fuzzySearchKeepsTheRequestedSort() {
    JobSearchPageResponse result = repository.search(request("developr", "max_salary", null));

    assertThat(result.isFuzzy()).isTrue();
    assertThat(ids(result)).containsExactly(seniorBackend, backend, frontend);
  }

  @Test
  void exactRequestNeverFallsBack() {
    JobSearchPageResponse result = repository.search(request("Backend Developr", null, true));

    assertThat(result.getContent()).isEmpty();
    assertThat(result.getAmount()).isZero();
    assertThat(result.isFuzzy()).isFalse();
    assertThat(result.getDidYouMean()).isNull();
  }

  @Test
  void typoWithoutAnyCloseWordFindsNothing() {
    JobSearchPageResponse result = repository.search(request("qwxzv", null, null));

    assertThat(result.getContent()).isEmpty();
    assertThat(result.isFuzzy()).isFalse();
    assertThat(result.getDidYouMean()).isNull();
  }

  private static JobSearchRequest request(String keyword, String sortBy, Boolean exact) {
    JobSearchRequest request = new JobSearchRequest();
    request.setPage(1);
    request.setSize(10);
    request.setKeyword(keyword);
    request.setSortBy(sortBy);
    request.setExact(exact);
    return request;
  }

  private static JobSearchRequest withCategories(JobSearchRequest request, String categories) {
    request.setCategories(categories);
    return request;
  }

  private static List<UUID> ids(JobSearchPageResponse page) {
    return page.getContent().stream().map(JobSummaryResponse::id).toList();
  }

  /** {@code ageDays} sets posted_date so newer jobs come first under the default sort. */
  private static UUID job(String title, String company, String category, List<String> skills, long maxSalary,
                          int ageDays) throws IOException {
    UUID id = UUID.randomUUID();
    Map<String, Object> document = new HashMap<>();
    document.put("id", id.toString());
    document.put("title", title);
    document.put("description", "Mô tả công việc " + title);
    document.put("company_name", company);
    document.put("categories", List.of(Map.of("id", UUID.randomUUID().toString(), "name", category)));
    document.put("skills", skills.stream().map(name -> Map.of("id", UUID.randomUUID().toString(), "name", name)).toList());
    document.put("locations", List.of("Hà Nội"));
    document.put("province_names", List.of("Hà Nội"));
    document.put("employment_type", "FULL_TIME");
    document.put("min_salary", maxSalary / 2);
    document.put("max_salary", maxSalary);
    document.put("posted_date", NOW.minus(Duration.ofDays(ageDays)).toString());
    client.index(request -> request.index(INDEX).id(id.toString()).document(document));
    return id;
  }

  private static ElasticsearchProperties properties() {
    ElasticsearchProperties properties = new ElasticsearchProperties();
    properties.setIndex(INDEX);
    return properties;
  }
}

package com.jobbeacon.repository;

import static org.assertj.core.api.Assertions.assertThat;

import co.elastic.clients.elasticsearch.ElasticsearchClient;
import co.elastic.clients.elasticsearch.indices.CreateIndexRequest;
import co.elastic.clients.json.jackson.JacksonJsonpMapper;
import co.elastic.clients.transport.rest_client.RestClientTransport;
import co.elastic.clients.util.ObjectBuilder;
import com.jobbeacon.dto.request.JobSearchRequest;
import com.jobbeacon.dto.response.JobSearchPageResponse;
import com.jobbeacon.dto.response.JobSummaryResponse;
import com.jobbeacon.search.ElasticsearchProperties;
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
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;

/** Sorting the job search by salary in VND per month, on a throwaway Elasticsearch mapped like Jobbeacon-sync's index. */
class JobElasticsearchSortIT {

  private static final String INDEX = "jobs";
  private static final Instant NOW = Instant.now();
  private static final double USD_VND_RATE = 25_000;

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

  private final JobElasticsearchRepository repository =
      new JobElasticsearchRepository(client, properties(INDEX), USD_VND_RATE);

  /** 360 million a year: 30 million a month. */
  private UUID yearly;
  private UUID noSalary;
  private UUID twentyMillion;
  private UUID tenMillionNewer;
  /** 0 to 0, i.e. "negotiable". */
  private UUID negotiable;
  private UUID tenMillionOlder;
  /** Up to 1000 USD: 25 million at 25000 VND per USD, the smallest raw number of all. */
  private UUID usd;
  /** 1.5 million a month: below the market statistics' minimum, but still a salary to sort by. */
  private UUID partTime;
  /** 15 billion a month: a typo, treated as no salary. */
  private UUID typo;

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
    client.indices().create(request -> mapping(request.index(INDEX)
        .settings(settings -> settings.numberOfShards("1").numberOfReplicas("0")
            .analysis(analysis -> analysis.analyzer("vi_text", analyzer -> analyzer
                .custom(custom -> custom.tokenizer("standard").filter("lowercase", "asciifolding")))))));

    yearly = job(INDEX, "Kế toán trưởng phụ trách dự án công trình xây dựng", 300_000_000L, 360_000_000L, null,
        "YEAR", 0);
    noSalary = job(INDEX, "Nhân viên bán hàng", null, null, null, null, 1);
    twentyMillion = job(INDEX, "Nhân viên kinh doanh", 18_000_000L, 22_000_000L, "VND", "MONTH", 2);
    tenMillionNewer = job(INDEX, "Lễ tân", 10_000_000L, 10_000_000L, "VND", "MONTH", 3);
    negotiable = job(INDEX, "Tạp vụ", 0L, 0L, "VND", "MONTH", 4);
    tenMillionOlder = job(INDEX, "Kế toán", 10_000_000L, 10_000_000L, "VND", "MONTH", 5);
    usd = job(INDEX, "Backend Developer", null, 1_000L, "USD", "MONTH", 6);
    partTime = job(INDEX, "Phục vụ quán cà phê", 1_500_000L, 1_500_000L, "VND", "MONTH", 7);
    typo = job(INDEX, "Thủ kho", 15_000_000_000L, 15_000_000_000L, "VND", "MONTH", 8);
    client.indices().refresh(request -> request.index(INDEX));
  }

  @Test
  void salaryHighToLowConvertsToVndPerMonthAndPutsJobsWithoutSalaryLast() {
    JobSearchPageResponse result = repository.search(request(null, "max_salary"));

    assertThat(ids(result)).containsExactly(
        yearly, usd, twentyMillion, tenMillionNewer, tenMillionOlder, partTime, noSalary, negotiable, typo);
    assertThat(result.getAmount()).isEqualTo(9);
  }

  @Test
  void salaryLowToHighStillPutsJobsWithoutSalaryLast() {
    JobSearchPageResponse result = repository.search(request(null, "salary_asc"));

    assertThat(ids(result)).containsExactly(
        partTime, tenMillionNewer, tenMillionOlder, twentyMillion, usd, yearly, noSalary, negotiable, typo);
  }

  @Test
  void lowSalaryIsSortedAndImplausiblyHighSalaryIsMissing() {
    List<UUID> lowToHigh = ids(repository.search(request(null, "salary_asc")));
    List<UUID> highToLow = ids(repository.search(request(null, "max_salary")));

    assertThat(lowToHigh.get(0)).isEqualTo(partTime);
    assertThat(lowToHigh.get(lowToHigh.size() - 1)).isEqualTo(typo);
    assertThat(highToLow).containsSubsequence(tenMillionOlder, partTime, noSalary);
    assertThat(highToLow.get(highToLow.size() - 1)).isEqualTo(typo);
  }

  @Test
  void usdSalaryUsesTheConfiguredRate() {
    // 1000 USD at 15000 VND per USD is 15 million: between the 20 and the 10 million jobs.
    JobElasticsearchRepository cheaperDollar = new JobElasticsearchRepository(client, properties(INDEX), 15_000);

    JobSearchPageResponse result = cheaperDollar.search(request(null, "max_salary"));

    assertThat(ids(result)).containsExactly(
        yearly, twentyMillion, usd, tenMillionNewer, tenMillionOlder, partTime, noSalary, negotiable, typo);
  }

  @Test
  void equalSalariesAreNewestFirst() {
    JobSearchPageResponse highToLow = repository.search(request(null, "max_salary"));
    JobSearchPageResponse lowToHigh = repository.search(request(null, "salary_asc"));

    assertThat(ids(highToLow)).containsSubsequence(tenMillionNewer, tenMillionOlder);
    assertThat(ids(lowToHigh)).containsSubsequence(tenMillionNewer, tenMillionOlder);
  }

  @Test
  void salarySortPagesThroughTheSameOrder() {
    JobSearchRequest secondPage = request(null, "salary_asc");
    secondPage.setPage(2);
    secondPage.setSize(3);

    JobSearchPageResponse result = repository.search(secondPage);

    assertThat(ids(result)).containsExactly(twentyMillion, usd, yearly);
    assertThat(result.getAmount()).isEqualTo(9);
  }

  @Test
  void postedDateIsTheDefaultSort() {
    List<UUID> newestFirst = List.of(
        yearly, noSalary, twentyMillion, tenMillionNewer, negotiable, tenMillionOlder, usd, partTime, typo);

    assertThat(ids(repository.search(request(null, null)))).containsExactlyElementsOf(newestFirst);
    assertThat(ids(repository.search(request(null, "posted_date")))).containsExactlyElementsOf(newestFirst);
    assertThat(ids(repository.search(request(null, "unknown")))).containsExactlyElementsOf(newestFirst);
  }

  @Test
  void relevanceSortsByScoreNotBySalaryOrDate() {
    // The short title scores higher although the long one is newer and pays more.
    JobSearchPageResponse result = repository.search(request("kế toán", "relevance"));

    assertThat(ids(result)).containsExactly(tenMillionOlder, yearly);
  }

  @Test
  void salarySortWorksWithAKeyword() {
    JobSearchPageResponse result = repository.search(request("nhân viên", "salary_asc"));

    assertThat(result.isFuzzy()).isFalse();
    assertThat(ids(result)).containsExactly(twentyMillion, noSalary);
  }

  @Test
  void fuzzyFallbackKeepsTheSalarySort() {
    JobSearchPageResponse result = repository.search(request("nhan vjen", "salary_asc"));

    assertThat(result.isFuzzy()).isTrue();
    assertThat(ids(result)).containsExactly(twentyMillion, noSalary);
  }

  @Test
  void failedFuzzyFallbackReturnsTheEmptyExactResult() throws IOException {
    // With title as a keyword the exact multi_match works, but the fuzzy intervals query needs text and fails.
    String plainIndex = "jobs_keyword_title";
    client.indices().delete(request -> request.index(plainIndex).ignoreUnavailable(true));
    client.indices().create(request -> request.index(plainIndex)
        .settings(settings -> settings.numberOfShards("1").numberOfReplicas("0"))
        .mappings(mappings -> mappings
            .properties("title", property -> property.keyword(keyword -> keyword))
            .properties("company_name", property -> property.text(text -> text))
            .properties("posted_date", property -> property.date(date -> date))));
    job(plainIndex, "Backend Developer", 20_000_000L, 30_000_000L, "VND", "MONTH", 1);
    client.indices().refresh(request -> request.index(plainIndex));
    JobElasticsearchRepository plain = new JobElasticsearchRepository(client, properties(plainIndex), USD_VND_RATE);

    JobSearchPageResponse result = plain.search(request("backend developr", null));

    assertThat(result.getContent()).isEmpty();
    assertThat(result.getAmount()).isZero();
    assertThat(result.isFuzzy()).isFalse();
    assertThat(result.getDidYouMean()).isNull();
  }

  private static ObjectBuilder<CreateIndexRequest> mapping(CreateIndexRequest.Builder request) {
    return request.mappings(mappings -> mappings
        .properties("title", property -> property.text(text -> text.analyzer("vi_text")
            .fields("keyword", field -> field.keyword(keyword -> keyword.ignoreAbove(256)))
            .fields("suggest", field -> field.searchAsYouType(suggest -> suggest.analyzer("vi_text")))))
        .properties("title_key", property -> property.keyword(keyword -> keyword))
        .properties("description", property -> property.text(text -> text.analyzer("vi_text")))
        .properties("company_name", property -> property.text(text -> text.analyzer("vi_text")
            .fields("keyword", field -> field.keyword(keyword -> keyword))
            .fields("suggest", field -> field.searchAsYouType(suggest -> suggest.analyzer("vi_text")))))
        .properties("skills", property -> property.object(object -> object
            .properties("id", field -> field.keyword(keyword -> keyword))
            .properties("name", field -> field.text(text -> text.analyzer("vi_text")))))
        .properties("locations", property -> property.text(text -> text.analyzer("vi_text")))
        .properties("employment_type", property -> property.keyword(keyword -> keyword))
        .properties("min_salary", property -> property.long_(number -> number))
        .properties("max_salary", property -> property.long_(number -> number))
        .properties("currency", property -> property.keyword(keyword -> keyword))
        .properties("salary_period", property -> property.keyword(keyword -> keyword))
        .properties("posted_date", property -> property.date(date -> date)));
  }

  private static JobSearchRequest request(String keyword, String sortBy) {
    JobSearchRequest request = new JobSearchRequest();
    request.setPage(1);
    request.setSize(10);
    request.setKeyword(keyword);
    request.setSortBy(sortBy);
    return request;
  }

  private static List<UUID> ids(JobSearchPageResponse page) {
    return page.getContent().stream().map(JobSummaryResponse::id).toList();
  }

  /** {@code ageDays} sets posted_date; null salary fields are left out of the document. */
  private static UUID job(String index, String title, Long minSalary, Long maxSalary, String currency, String period,
                          int ageDays) throws IOException {
    UUID id = UUID.randomUUID();
    Map<String, Object> document = new HashMap<>();
    document.put("id", id.toString());
    document.put("title", title);
    document.put("description", "Mô tả công việc");
    document.put("company_name", "Công ty " + ageDays);
    document.put("locations", List.of("Hà Nội"));
    document.put("employment_type", "FULL_TIME");
    putIfNotNull(document, "min_salary", minSalary);
    putIfNotNull(document, "max_salary", maxSalary);
    putIfNotNull(document, "currency", currency);
    putIfNotNull(document, "salary_period", period);
    document.put("posted_date", NOW.minus(Duration.ofDays(ageDays)).toString());
    client.index(request -> request.index(index).id(id.toString()).document(document));
    return id;
  }

  private static void putIfNotNull(Map<String, Object> document, String field, Object value) {
    if (value != null) {
      document.put(field, value);
    }
  }

  private static ElasticsearchProperties properties(String index) {
    ElasticsearchProperties properties = new ElasticsearchProperties();
    properties.setIndex(index);
    return properties;
  }
}

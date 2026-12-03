package com.jobbeacon.repository;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import co.elastic.clients.elasticsearch.ElasticsearchClient;
import co.elastic.clients.elasticsearch.synonyms.SynonymRule;
import co.elastic.clients.json.jackson.JacksonJsonpMapper;
import co.elastic.clients.transport.rest_client.RestClientTransport;
import com.jobbeacon.dto.request.JobSearchRequest;
import com.jobbeacon.dto.response.JobSearchPageResponse;
import com.jobbeacon.dto.response.JobSummaryResponse;
import com.jobbeacon.dto.response.TitleSuggestion;
import com.jobbeacon.search.ElasticsearchProperties;
import com.jobbeacon.search.SearchSynonyms;
import com.jobbeacon.utils.dedup.TextNormalizer;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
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

/**
 * Job-title synonyms on a throwaway Elasticsearch mapped exactly as Jobbeacon-sync's {@code JobsIndex} ({@code vi_text}
 * at index time, {@code vi_search} with the {@code jobs-synonyms} set at search time), loaded from the real
 * {@code synonyms_vi_en.txt} of Jobbeacon-sync. Set {@code -Djobbeacon.synonyms.file=...} when the sync repo is not a
 * sibling directory; without the file the test is skipped.
 */
class JobSynonymSearchIT {

  private static final String INDEX = "jobs";
  private static final String SYNONYMS_PROPERTY = "jobbeacon.synonyms.file";
  private static final Path SIBLING_FILE =
      Path.of("../Jobbeacon-sync/src/main/resources/search/synonyms_vi_en.txt");
  private static final Instant NOW = Instant.now();

  private static final GenericContainer<?> ELASTICSEARCH =
      new GenericContainer<>("docker.elastic.co/elasticsearch/elasticsearch:8.15.3")
          .withEnv("discovery.type", "single-node")
          .withEnv("xpack.security.enabled", "false")
          .withEnv("cluster.routing.allocation.disk.threshold_enabled", "false")
          .withEnv("ES_JAVA_OPTS", "-Xms512m -Xmx512m")
          .withExposedPorts(9200)
          .waitingFor(Wait.forHttp("/_cluster/health").forStatusCode(200).withStartupTimeout(Duration.ofMinutes(3)));

  private static RestClient restClient;
  private static ElasticsearchClient client;
  private static List<SynonymRule> rules;

  private final JobElasticsearchRepository repository = new JobElasticsearchRepository(client, properties());
  private final JobSuggestElasticsearchRepository suggest =
      new JobSuggestElasticsearchRepository(client, properties(), new SearchSynonyms(client));

  private final Map<UUID, String> titles = new LinkedHashMap<>();
  private UUID javaDeveloper;
  private UUID backendDeveloper;
  private UUID phpProgrammer;
  private UUID accountant;
  private UUID generalAccountant;
  private UUID interiorDesigner;
  private UUID salesExecutive;
  private UUID salesStaff;
  private UUID hrExecutive;
  private UUID marketingNoise;
  private UUID accountantHrNoise;
  private UUID devOps;

  @BeforeAll
  static void start() throws IOException {
    Path file = synonymsFile();
    assumeTrue(file != null, "synonyms_vi_en.txt of Jobbeacon-sync not found; set -D" + SYNONYMS_PROPERTY);
    rules = rules(file);
    ELASTICSEARCH.start();
    restClient = RestClient.builder(new HttpHost(ELASTICSEARCH.getHost(), ELASTICSEARCH.getMappedPort(9200))).build();
    client = new ElasticsearchClient(new RestClientTransport(restClient, new JacksonJsonpMapper()));
    client.synonyms().putSynonym(request -> request.id(SearchSynonyms.SET_ID).synonymsSet(rules));
  }

  @AfterAll
  static void stop() throws IOException {
    if (restClient != null) {
      restClient.close();
    }
    if (ELASTICSEARCH.isRunning()) {
      ELASTICSEARCH.stop();
    }
  }

  @BeforeEach
  void seed() throws IOException {
    client.indices().delete(request -> request.index(INDEX).ignoreUnavailable(true));
    createJobsIndex();
    javaDeveloper = job("Java Developer", "Phát triển hệ thống ngân hàng.", List.of("Java", "Spring Boot"),
        30_000_000L, 1);
    backendDeveloper = job("Senior Backend Developer", "Xây dựng API cho sàn thương mại điện tử.", List.of("Golang"),
        45_000_000L, 2);
    phpProgrammer = job("PHP Programmer", "Bảo trì website.", List.of("PHP"), 20_000_000L, 3);
    devOps = job("DevOps Engineer", "Vận hành hạ tầng cloud.", List.of("Kubernetes"), 35_000_000L, 4);
    accountant = job("Accountant", "Prepare monthly reports.", List.of("Excel"), 18_000_000L, 5);
    generalAccountant = job("Kế toán tổng hợp", "Hạch toán sổ sách.", List.of("MISA"), 15_000_000L, 6);
    interiorDesigner = job("Thiết kế nội thất toàn quốc", "Thiết kế căn hộ.", List.of("AutoCAD"), 20_000_000L, 7);
    salesExecutive = job("Sales Executive", "Find new B2B customers.", List.of("Negotiation"), 15_000_000L, 8);
    salesStaff = job("Nhân viên kinh doanh phần mềm", "Tìm kiếm khách hàng.", List.of("Đàm phán"), 12_000_000L, 9);
    hrExecutive = job("Chuyên viên nhân sự", "Tuyển dụng và C&B.", List.of("Tuyển dụng"), 16_000_000L, 10);
    // Unrelated jobs that only mention the words in passing, to measure noise.
    marketingNoise = job("Marketing Executive", "Phối hợp với team sales để chạy chiến dịch.", List.of("SEO"),
        17_000_000L, 11);
    accountantHrNoise = job("Kế toán thuế", "Làm việc với phòng HR về bảng lương.", List.of("Thuế"),
        16_000_000L, 12);
    client.indices().refresh(request -> request.index(INDEX));
  }

  @Test
  void vietnameseJobTitleFindsEnglishTitles() {
    JobSearchPageResponse result = repository.search(request("lap trinh vien"));

    assertThat(result.isFuzzy()).isFalse();
    assertThat(ids(result)).contains(javaDeveloper, backendDeveloper, phpProgrammer)
        .doesNotContain(accountant, salesExecutive);
    report("lap trinh vien", result);
  }

  /** A typo shows the same jobs as the keyword it is corrected to, synonyms included. */
  @Test
  void typoGivesTheJobsOfTheCorrectedKeyword() throws IOException {
    // The fuzzy query has no synonyms: it needs a title with the Vietnamese words to suggest a correction.
    UUID vietnameseTitle = job("Lập trình viên Python", "Xây dựng công cụ nội bộ.", List.of("Python"),
        25_000_000L, 13);
    client.indices().refresh(refresh -> refresh.index(INDEX));

    JobSearchPageResponse typo = repository.search(request("lap trih vien"));
    JobSearchPageResponse right = repository.search(request("lap trinh vien"));
    report("lap trih vien", typo);

    assertThat(typo.isFuzzy()).isTrue();
    assertThat(TextNormalizer.fold(typo.getDidYouMean())).isEqualTo("lap trinh vien");
    assertThat(ids(typo)).containsExactlyElementsOf(ids(right))
        .contains(vietnameseTitle, javaDeveloper, backendDeveloper, phpProgrammer);
    assertThat(typo.getAmount()).isEqualTo(right.getAmount());
  }

  /** Vietnamese puts the modifier after the head noun, English before; the unordered branch bridges it. */
  @Test
  void synonymMatchesInAnyWordOrder() {
    JobSearchPageResponse reversed = repository.search(request("lập trình viên java"));
    report("lập trình viên java", reversed);
    assertThat(reversed.isFuzzy()).isFalse();
    assertThat(reversed.getDidYouMean()).isNull();
    assertThat(ids(reversed)).containsExactly(javaDeveloper);

    JobSearchPageResponse english = repository.search(request("java developer"));
    report("java developer", english);
    assertThat(ids(english)).contains(javaDeveloper);
  }

  /** Words in another order may come from unrelated parts of a title ("Thiết kế ... toàn quốc"). */
  @Test
  void unorderedBranchDoesNotJoinScatteredWords() {
    JobSearchPageResponse reversed = repository.search(request("toan ke"));
    report("toan ke", reversed);
    assertThat(ids(reversed)).contains(generalAccountant).doesNotContain(interiorDesigner);
  }

  @Test
  void accountingAndSalesGoBothWays() {
    JobSearchPageResponse ketoan = repository.search(request("ke toan"));
    assertThat(ids(ketoan)).contains(accountant, generalAccountant).doesNotContain(interiorDesigner);
    report("ke toan", ketoan);

    JobSearchPageResponse accountantResult = repository.search(request("accountant"));
    assertThat(ids(accountantResult)).contains(accountant, generalAccountant);
    report("accountant", accountantResult);

    JobSearchPageResponse sales = repository.search(request("nhan vien kinh doanh"));
    assertThat(ids(sales)).contains(salesStaff, salesExecutive).doesNotContain(marketingNoise);
    report("nhan vien kinh doanh", sales);
  }

  @Test
  void accentedVietnameseStillKeepsWordsTogether() {
    JobSearchPageResponse result = repository.search(request("kế toán"));

    assertThat(result.isFuzzy()).isFalse();
    assertThat(ids(result)).doesNotContain(interiorDesigner);
  }

  @Test
  void fuzzyFallbackStillWorksWithTheSynonymMapping() {
    JobSearchPageResponse english = repository.search(request("Backend Developr"));
    assertThat(english.isFuzzy()).isTrue();
    assertThat(ids(english)).containsExactly(backendDeveloper);
    assertThat(english.getDidYouMean()).isEqualTo("Backend Developer");

    JobSearchPageResponse vietnamese = repository.search(request("kế tona"));
    assertThat(vietnamese.isFuzzy()).isTrue();
    assertThat(ids(vietnamese)).contains(generalAccountant).doesNotContain(interiorDesigner);
    assertThat(TextNormalizer.fold(vietnamese.getDidYouMean())).isEqualTo("ke toan");
  }

  /**
   * Short English words. A job that has the typed word itself in its description still matches (plain keyword
   * search); synonyms no longer reach the description, see {@code nhan vien kinh doanh}.
   */
  @Test
  void measuresNoiseOfShortEnglishWords() {
    JobSearchPageResponse hr = repository.search(request("hr"));
    report("hr", hr);
    assertThat(ids(hr)).contains(hrExecutive);

    JobSearchPageResponse sales = repository.search(request("sales"));
    report("sales", sales);
    assertThat(ids(sales)).contains(salesExecutive, salesStaff);

    JobSearchPageResponse dev = repository.search(request("dev"));
    report("dev", dev);
    assertThat(ids(dev)).doesNotContain(devOps);
  }

  @Test
  void suggestionsGrowAroundSynonymsAndKeepTheTitleWording() throws IOException {
    // Phrases found in a single title are dropped when others are found in two or more, so seed pairs.
    job("Java Developer (Spring Boot)", "API.", List.of("Java"), 25_000_000L, 13);
    job("Backend Developer - Upto 2000 USD", "API.", List.of("Java"), 25_000_000L, 14);
    job("PHP Programmer Laravel", "Web.", List.of("PHP"), 25_000_000L, 15);
    job("Accountant [Gấp]", "Reports.", List.of("Excel"), 25_000_000L, 16);
    client.indices().refresh(request -> request.index(INDEX));
    List<TitleSuggestion> suggestions = suggest.suggestTitles("lap trinh vien", 10);
    System.out.println("[S04] suggest 'lap trinh vien' -> " + suggestions);

    assertThat(suggestions).extracting(TitleSuggestion::text)
        .contains("Java Developer", "Backend Developer", "PHP Programmer")
        .noneMatch(text -> text.startsWith("DevOps"));

    List<TitleSuggestion> ketoan = suggest.suggestTitles("ke toan", 10);
    System.out.println("[S04] suggest 'ke toan' -> " + ketoan);
    assertThat(ketoan).extracting(TitleSuggestion::text).contains("Kế toán", "Accountant")
        .noneMatch(text -> text.contains("nội thất"));
  }

  private void report(String keyword, JobSearchPageResponse page) {
    List<String> found = page.getContent().stream().map(job -> titles.get(job.id())).toList();
    System.out.println("[S04] search '" + keyword + "' fuzzy=" + page.isFuzzy() + " -> " + found);
  }

  private static Path synonymsFile() {
    String configured = System.getProperty(SYNONYMS_PROPERTY);
    Path file = configured == null || configured.isBlank() ? SIBLING_FILE : Path.of(configured);
    return Files.isRegularFile(file) ? file : null;
  }

  /** Same parsing as Jobbeacon-sync's {@code JobSynonyms}: comment lines skipped, trailing comment cut. */
  private static List<SynonymRule> rules(Path file) throws IOException {
    List<SynonymRule> rules = new ArrayList<>();
    int line = 0;
    for (String raw : Files.readAllLines(file, StandardCharsets.UTF_8)) {
      line++;
      int hash = raw.indexOf('#');
      String rule = (hash < 0 ? raw : raw.substring(0, hash)).trim();
      if (!rule.isEmpty()) {
        String id = "line-" + line;
        rules.add(SynonymRule.of(r -> r.id(id).synonyms(rule)));
      }
    }
    return rules;
  }

  private static JobSearchRequest request(String keyword) {
    JobSearchRequest request = new JobSearchRequest();
    request.setPage(1);
    request.setSize(20);
    request.setKeyword(keyword);
    request.setSortBy("relevance");
    return request;
  }

  private static List<UUID> ids(JobSearchPageResponse page) {
    return page.getContent().stream().map(JobSummaryResponse::id).toList();
  }

  private UUID job(String title, String description, List<String> skills, long maxSalary, int ageDays)
      throws IOException {
    UUID id = UUID.randomUUID();
    Map<String, Object> document = new HashMap<>();
    document.put("id", id.toString());
    document.put("title", title);
    document.put("description", description);
    document.put("company_id", UUID.randomUUID().toString());
    document.put("company_name", "Công ty " + ageDays);
    document.put("skills", skills.stream().map(name -> Map.of("id", UUID.randomUUID().toString(), "name", name)).toList());
    document.put("categories", List.of());
    document.put("locations", List.of("Hà Nội"));
    document.put("province_names", List.of("Hà Nội"));
    document.put("employment_type", "FULL_TIME");
    document.put("min_salary", maxSalary / 2);
    document.put("max_salary", maxSalary);
    document.put("posted_date", NOW.minus(Duration.ofDays(ageDays)).toString());
    client.index(request -> request.index(INDEX).id(id.toString()).document(document));
    titles.put(id, title);
    return id;
  }

  /** Same settings and mappings as {@code com.jobbeacon.sync.search.JobsIndex}. */
  private static void createJobsIndex() throws IOException {
    client.indices().create(request -> request
        .index(INDEX)
        .settings(settings -> settings
            .numberOfShards("1")
            .numberOfReplicas("0")
            .analysis(analysis -> analysis
                .filter("vi_synonyms", filter -> filter.definition(definition -> definition
                    .synonymGraph(synonyms -> synonyms.synonymsSet(SearchSynonyms.SET_ID).updateable(true))))
                .analyzer("vi_text", analyzer -> analyzer
                    .custom(custom -> custom.tokenizer("standard").filter("lowercase", "asciifolding")))
                .analyzer("vi_search", analyzer -> analyzer
                    .custom(custom -> custom.tokenizer("standard")
                        .filter("lowercase", "asciifolding", "vi_synonyms")))))
        .mappings(mappings -> mappings
            .properties("title", property -> property.text(text -> text.analyzer("vi_text").searchAnalyzer("vi_search")
                .fields("keyword", field -> field.keyword(keyword -> keyword.ignoreAbove(256)))
                .fields("suggest", field -> field.searchAsYouType(suggest -> suggest.analyzer("vi_text")))))
            .properties("title_key", property -> property.keyword(keyword -> keyword))
            .properties("description", property -> property.text(text -> text.analyzer("vi_text")))
            .properties("benefits", property -> property.text(text -> text.analyzer("vi_text")))
            .properties("company_id", property -> property.keyword(keyword -> keyword))
            .properties("company_name", property -> property.text(text -> text.analyzer("vi_text")
                .fields("keyword", field -> field.keyword(keyword -> keyword))
                .fields("suggest", field -> field.searchAsYouType(suggest -> suggest.analyzer("vi_text")))))
            .properties("company_logo_url", property -> property.keyword(keyword -> keyword.index(false)))
            .properties("skills", property -> property.object(object -> object
                .properties("id", field -> field.keyword(keyword -> keyword))
                .properties("name", field -> field.text(text -> text.analyzer("vi_text").searchAnalyzer("vi_search")))))
            .properties("categories", property -> property.object(object -> object
                .properties("id", field -> field.keyword(keyword -> keyword))
                .properties("name", field -> field.text(text -> text.analyzer("vi_text")))))
            .properties("locations", property -> property.text(text -> text.analyzer("vi_text")))
            .properties("province_ids", property -> property.keyword(keyword -> keyword))
            .properties("province_names", property -> property.text(text -> text.analyzer("vi_text")))
            .properties("employment_type", property -> property.keyword(keyword -> keyword))
            .properties("experience_months", property -> property.integer(number -> number))
            .properties("min_salary", property -> property.long_(number -> number))
            .properties("max_salary", property -> property.long_(number -> number))
            .properties("currency", property -> property.keyword(keyword -> keyword))
            .properties("salary_period", property -> property.keyword(keyword -> keyword))
            .properties("posted_date", property -> property.date(date -> date))
            .properties("expired_date", property -> property.date(date -> date))
            .properties("sources", property -> property.object(object -> object
                .properties("domain", field -> field.keyword(keyword -> keyword))
                .properties("job_url", field -> field.keyword(keyword -> keyword.index(false)))))));
  }

  private static ElasticsearchProperties properties() {
    ElasticsearchProperties properties = new ElasticsearchProperties();
    properties.setIndex(INDEX);
    return properties;
  }
}

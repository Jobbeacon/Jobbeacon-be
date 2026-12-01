package com.jobbeacon.repository;

import static org.assertj.core.api.Assertions.assertThat;

import co.elastic.clients.elasticsearch.ElasticsearchClient;
import co.elastic.clients.elasticsearch._types.Refresh;
import co.elastic.clients.elasticsearch.core.BulkRequest;
import co.elastic.clients.json.jackson.JacksonJsonpMapper;
import co.elastic.clients.transport.rest_client.RestClientTransport;
import com.jobbeacon.dto.response.CompanySuggestion;
import com.jobbeacon.dto.response.TitleSuggestion;
import com.jobbeacon.search.ElasticsearchProperties;
import com.jobbeacon.utils.dedup.JobTitleNormalizer;
import java.io.IOException;
import java.time.Duration;
import java.util.HashMap;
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

/** Title and company suggestions on a throwaway Elasticsearch mapped exactly as Jobbeacon-sync's {@code JobsIndex}. */
class JobSuggestElasticsearchIT {

  private static final String INDEX = "jobs";
  private static final UUID FPT = UUID.randomUUID();
  private static final UUID VIETTEL = UUID.randomUUID();
  private static final UUID AN_CUONG = UUID.randomUUID();
  private static final String DESIGN = "Thiết kế nội thất toàn quốc";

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

  private final JobSuggestElasticsearchRepository repository =
      new JobSuggestElasticsearchRepository(client, properties());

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
  void createIndex() throws IOException {
    client.indices().delete(request -> request.index(INDEX).ignoreUnavailable(true));
    createJobsIndex();
    job("Kế toán tổng hợp", FPT, "FPT Software", "https://cdn.example/fpt.png");
    job("Kế toán tổng hợp", VIETTEL, "Viettel", null);
    job("KẾ TOÁN TỔNG HỢP - Lương 15tr [Gấp]", VIETTEL, "Viettel", null);
    job("Kế toán trưởng", FPT, "FPT Software", "https://cdn.example/fpt.png");
    job("Kỹ sư phần mềm Java", VIETTEL, "Viettel", null);
    for (int i = 0; i < 4; i++) {
      job(DESIGN, AN_CUONG, "An Cường", null);
    }
  }

  @Test
  void suggestsKeywordPhrasesCountedByJobs() {
    assertThat(repository.suggestTitles("ke toan", 5))
        .containsExactly(new TitleSuggestion("Kế toán", 4), new TitleSuggestion("Kế toán tổng hợp", 3));
  }

  @Test
  void matchesWordsInTheMiddleOfATitle() {
    assertThat(repository.suggestTitles("toán tổng", 5))
        .containsExactly(new TitleSuggestion("Toán tổng hợp", 3));
  }

  @Test
  void treatsTheLastWordAsAPrefix() {
    assertThat(repository.suggestTitles("kế to", 5)).extracting(TitleSuggestion::text)
        .containsExactly("Kế toán", "Kế toán tổng hợp");
  }

  @Test
  void fallsBackToTypoTolerantMatching() {
    assertThat(repository.suggestTitles("ke tona", 5)).extracting(TitleSuggestion::text)
        .contains("Kế toán tổng hợp");
    assertThat(repository.suggestTitles("ky su phan mem jaav", 5)).extracting(TitleSuggestion::text)
        .containsExactly("Kỹ sư phần mềm Java");
  }

  @Test
  void keepsTypedWordsTogetherAndInOrder() {
    assertThat(repository.suggestTitles("ke toan", 5)).extracting(TitleSuggestion::text)
        .noneMatch(text -> text.startsWith("Thiết kế") || text.contains("nội thất"));
    assertThat(repository.suggestTitles("ke tona", 5)).extracting(TitleSuggestion::text).doesNotContain(DESIGN);
    assertThat(repository.suggestTitles("toan ke", 5)).extracting(TitleSuggestion::text).doesNotContain(DESIGN);
    assertThat(repository.suggestTitles("noi that", 5)).extracting(TitleSuggestion::text)
        .containsExactly("Nội thất toàn quốc");
  }

  @Test
  void expandsShortPrefixesOverManyIndexedWords() throws IOException {
    BulkRequest.Builder bulk = new BulkRequest.Builder().index(INDEX).refresh(Refresh.True);
    for (int i = 0; i < 300; i++) {
      String title = "Kế t" + Integer.toString(i, 26).replace('0', 'q') + "z" + i;
      Map<String, Object> document = document(title, VIETTEL, "Viettel", null);
      bulk.operations(operation -> operation.index(index -> index.id(UUID.randomUUID().toString()).document(document)));
    }
    client.bulk(bulk.build());
    job("Kế T", FPT, "FPT Software", null);

    assertThat(repository.suggestTitles("ke t", 10)).isNotEmpty();
    // Fuzzy branch: the interval prefix "t*" is too broad, so it falls back to typos only.
    assertThat(repository.suggestTitles("kee t", 10)).extracting(TitleSuggestion::text).containsExactly("Kế T");
  }

  @Test
  void suggestsShortPhrasesInsteadOfWholeTitles() throws IOException {
    seedTeachersAndBackend();

    assertThat(repository.suggestTitles("giao vien", 5)).extracting(TitleSuggestion::text)
        .containsExactly("Giáo viên", "Giáo viên tiếng Anh", "Giáo viên tiếng Nhật");
    assertThat(repository.suggestTitles("backend", 5)).extracting(TitleSuggestion::text)
        .containsExactly("Backend Developer", "Backend Developer Java");
  }

  @Test
  void suggestsPhrasesWithTheCorrectedSpelling() throws IOException {
    seedTeachersAndBackend();

    assertThat(repository.suggestTitles("goao vien", 5)).extracting(TitleSuggestion::text)
        .containsExactly("Giáo viên", "Giáo viên tiếng Anh", "Giáo viên tiếng Nhật");
  }

  @Test
  void limitsTheNumberOfSuggestions() {
    assertThat(repository.suggestTitles("ke toan", 1))
        .containsExactly(new TitleSuggestion("Kế toán", 4));
    assertThat(repository.suggestCompanies("fpt", 1)).hasSize(1);
  }

  @Test
  void returnsNothingForBlankQueries() {
    assertThat(repository.suggestTitles("  ", 5)).isEmpty();
    assertThat(repository.suggestCompanies(null, 5)).isEmpty();
  }

  @Test
  void suggestsCompaniesWithJobCountAndLogo() {
    assertThat(repository.suggestCompanies("fpt", 5))
        .containsExactly(new CompanySuggestion(FPT, "FPT Software", "https://cdn.example/fpt.png", 2));
    assertThat(repository.suggestCompanies("viet", 5))
        .containsExactly(new CompanySuggestion(VIETTEL, "Viettel", null, 3));
    assertThat(repository.suggestCompanies("software viettel", 5)).isEmpty();
    assertThat(repository.suggestCompanies("software fpt", 5)).isEmpty();
    assertThat(repository.suggestCompanies("an cuong", 5))
        .containsExactly(new CompanySuggestion(AN_CUONG, "An Cường", null, 4));
  }

  @Test
  void returnsEmptyListsWhenTheIndexIsMissing() throws IOException {
    client.indices().delete(request -> request.index(INDEX));

    assertThat(repository.suggestTitles("ke toan", 5)).isEmpty();
    assertThat(repository.suggestCompanies("fpt", 5)).isEmpty();
  }

  private static void seedTeachersAndBackend() throws IOException {
    job("Giáo viên tiếng Anh - Lương 15tr [Gấp]", FPT, "FPT Software", null);
    job("GIÁO VIÊN TIẾNG ANH (Part-time) tại Hà Nội", FPT, "FPT Software", null);
    job("Tuyển giáo viên tiếng Anh giao tiếp cho trẻ em", VIETTEL, "Viettel", null);
    job("Giáo viên tiếng Nhật N2", VIETTEL, "Viettel", null);
    job("Giáo viên tiếng Nhật", FPT, "FPT Software", null);
    job("Giáo viên Toán THCS", FPT, "FPT Software", null);
    job("Senior Backend Developer (Java/Spring Boot)", FPT, "FPT Software", null);
    job("Backend Developer Java - Upto 2000 USD", VIETTEL, "Viettel", null);
    job("Junior Backend Developer Java", VIETTEL, "Viettel", null);
  }

  /** Same settings and mappings as {@code com.jobbeacon.sync.search.JobsIndex}. */
  private static void createJobsIndex() throws IOException {
    client.indices().create(request -> request
        .index(INDEX)
        .settings(settings -> settings
            .numberOfShards("1")
            .numberOfReplicas("0")
            .analysis(analysis -> analysis.analyzer("vi_text", analyzer -> analyzer
                .custom(custom -> custom.tokenizer("standard").filter("lowercase", "asciifolding")))))
        .mappings(mappings -> mappings
            .properties("title", property -> property.text(text -> text.analyzer("vi_text")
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
                .properties("name", field -> field.text(text -> text.analyzer("vi_text")))))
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

  private static void job(String title, UUID companyId, String companyName, String logoUrl) throws IOException {
    Map<String, Object> document = document(title, companyId, companyName, logoUrl);
    client.index(request -> request.index(INDEX).id(UUID.randomUUID().toString()).document(document)
        .refresh(Refresh.True));
  }

  private static Map<String, Object> document(String title, UUID companyId, String companyName, String logoUrl) {
    Map<String, Object> document = new HashMap<>();
    document.put("title", title);
    document.put("title_key", JobTitleNormalizer.normalize(title));
    document.put("company_id", companyId.toString());
    document.put("company_name", companyName);
    document.put("company_logo_url", logoUrl);
    return document;
  }

  private static ElasticsearchProperties properties() {
    ElasticsearchProperties properties = new ElasticsearchProperties();
    properties.setIndex(INDEX);
    return properties;
  }
}

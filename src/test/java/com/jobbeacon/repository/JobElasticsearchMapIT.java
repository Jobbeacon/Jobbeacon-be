package com.jobbeacon.repository;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import co.elastic.clients.elasticsearch.ElasticsearchClient;
import co.elastic.clients.elasticsearch._types.Refresh;
import co.elastic.clients.json.jackson.JacksonJsonpMapper;
import co.elastic.clients.transport.rest_client.RestClientTransport;
import com.jobbeacon.dto.request.JobSearchRequest;
import com.jobbeacon.dto.response.JobMapResponse;
import com.jobbeacon.dto.response.JobSummaryResponse;
import com.jobbeacon.exception.base.BadRequestException;
import com.jobbeacon.search.ElasticsearchProperties;
import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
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

/** Map pins and geo filters on a throwaway Elasticsearch whose places field is mapped as Jobbeacon-sync's index does. */
class JobElasticsearchMapIT {

  private static final String INDEX = "jobs";

  // Ward and province centres from vn-admin-2025.json.
  private static final Map<String, Object> HOAN_KIEM = place("w:00070", "00070", "01", 21.032, 105.85, "ward");
  private static final Map<String, Object> BA_DINH = place("w:00004", "00004", "01", 21.0386, 105.838, "ward");
  private static final Map<String, Object> SAI_GON = place("w:26740", "26740", "79", 10.7805, 106.704, "ward");
  private static final Map<String, Object> DA_NANG = place("p:48", null, "48", 16.0762, 108.218, "province");

  /** Around Hà Nội's centre only. */
  private static final String HANOI_BOX = "105.7,20.9,106.0,21.2";

  private static final GenericContainer<?> ELASTICSEARCH =
      new GenericContainer<>("docker.elastic.co/elasticsearch/elasticsearch:8.15.3")
          .withEnv("discovery.type", "single-node")
          .withEnv("xpack.security.enabled", "false")
          // A nearly full host disk would otherwise leave the index without shards.
          .withEnv("cluster.routing.allocation.disk.threshold_enabled", "false")
          .withEnv("ES_JAVA_OPTS", "-Xms512m -Xmx512m")
          .withExposedPorts(9200)
          .waitingFor(Wait.forHttp("/_cluster/health").forStatusCode(200).withStartupTimeout(Duration.ofMinutes(3)));

  private static RestClient restClient;
  private static ElasticsearchClient client;

  private final JobElasticsearchRepository repository = new JobElasticsearchRepository(client, properties());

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
    client.indices().create(request -> request
        .index(INDEX)
        .settings(settings -> settings.analysis(analysis -> analysis.analyzer("vi_text", analyzer -> analyzer
            .custom(custom -> custom.tokenizer("standard").filter("lowercase", "asciifolding")))))
        .mappings(mappings -> mappings
            .properties("title", property -> property.text(text -> text.analyzer("vi_text")))
            .properties("categories", property -> property.object(object -> object
                .properties("name", field -> field.text(text -> text.analyzer("vi_text")))))
            .properties("posted_date", property -> property.date(date -> date))
            .properties("places", property -> property.nested(nested -> nested
                .properties("key", field -> field.keyword(keyword -> keyword))
                .properties("ward_id", field -> field.keyword(keyword -> keyword))
                .properties("province_id", field -> field.keyword(keyword -> keyword))
                .properties("precision", field -> field.keyword(keyword -> keyword))
                .properties("location", field -> field.geoPoint(geo -> geo))))));
  }

  @Test
  void pinsCountJobsPerWardAndAJobWithTwoOfficesAppearsAtBoth() throws IOException {
    job("Java Developer", "IT", HOAN_KIEM);
    job("Tester", "IT", HOAN_KIEM, SAI_GON);
    job("Kế toán", "Kế toán", BA_DINH);
    job("Sales", "Kinh doanh", DA_NANG);
    job("Remote Writer", "Marketing");

    JobMapResponse map = repository.map(new JobSearchRequest());

    assertThat(counts(map)).isEqualTo(Map.of("w:00070", 2L, "w:00004", 1L, "w:26740", 1L, "p:48", 1L));
    assertThat(map.totalInView()).isEqualTo(4);
    assertThat(map.withoutLocation()).isEqualTo(1);
    JobMapResponse.Point hoanKiem = point(map, "w:00070");
    assertThat(hoanKiem.label()).isEqualTo("Hoàn Kiếm, Hà Nội");
    assertThat(hoanKiem.precision()).isEqualTo("ward");
    assertThat(hoanKiem.lat()).isEqualTo(21.032);
    assertThat(point(map, "p:48").label()).isEqualTo("Đà Nẵng");
    assertThat(point(map, "p:48").precision()).isEqualTo("province");
  }

  @Test
  void boxKeepsOnlyJobsAndPinsInsideIt() throws IOException {
    UUID hanoiAndSaigon = job("Tester", "IT", HOAN_KIEM, SAI_GON);
    UUID hanoi = job("Kế toán", "Kế toán", BA_DINH);
    job("Sales", "Kinh doanh", DA_NANG);

    JobSearchRequest request = new JobSearchRequest();
    request.setBbox(HANOI_BOX);

    JobMapResponse map = repository.map(request);
    assertThat(counts(map)).isEqualTo(Map.of("w:00070", 1L, "w:00004", 1L));
    assertThat(map.totalInView()).isEqualTo(2);
    assertThat(ids(repository.search(request).getContent())).containsExactlyInAnyOrder(hanoiAndSaigon, hanoi);
  }

  @Test
  void placeListsTheJobsOfOnePinAndSummariesCarryTheirPinKeys() throws IOException {
    UUID both = job("Tester", "IT", HOAN_KIEM, SAI_GON);
    job("Kế toán", "Kế toán", BA_DINH);

    JobSearchRequest request = new JobSearchRequest();
    request.setPlace("w:26740");

    List<JobSummaryResponse> jobs = repository.search(request).getContent();
    assertThat(ids(jobs)).containsExactly(both);
    assertThat(jobs.get(0).placeKeys()).containsExactly("w:00070", "w:26740");
  }

  @Test
  void searchFiltersApplyToTheMap() throws IOException {
    job("Java Developer", "IT", HOAN_KIEM);
    job("Kế toán", "Kế toán", BA_DINH);
    job("Kế toán remote", "Kế toán");

    JobSearchRequest request = new JobSearchRequest();
    request.setCategories("Kế toán");

    JobMapResponse map = repository.map(request);
    assertThat(counts(map)).isEqualTo(Map.of("w:00004", 1L));
    assertThat(map.withoutLocation()).isEqualTo(1);
  }

  @Test
  void rejectsAMalformedBox() {
    JobSearchRequest request = new JobSearchRequest();
    request.setBbox("106.0,21.2,105.7");
    assertThatThrownBy(() -> repository.map(request)).isInstanceOf(BadRequestException.class);
    request.setBbox("106.0,21.2,105.7,20.9");
    assertThatThrownBy(() -> repository.map(request)).isInstanceOf(BadRequestException.class);
  }

  @SafeVarargs
  private static UUID job(String title, String category, Map<String, Object>... places) throws IOException {
    UUID id = UUID.randomUUID();
    Map<String, Object> document = new HashMap<>();
    document.put("id", id.toString());
    document.put("title", title);
    document.put("categories", List.of(Map.of("name", category)));
    document.put("posted_date", Instant.now().toString());
    document.put("places", List.of(places));
    client.index(request -> request.index(INDEX).id(id.toString()).document(document).refresh(Refresh.True));
    return id;
  }

  private static Map<String, Object> place(String key, String wardId, String provinceId, double lat, double lon, String precision) {
    Map<String, Object> place = new HashMap<>();
    place.put("key", key);
    place.put("ward_id", wardId);
    place.put("province_id", provinceId);
    place.put("precision", precision);
    place.put("location", Map.of("lat", lat, "lon", lon));
    return place;
  }

  private static Map<String, Long> counts(JobMapResponse map) {
    Map<String, Long> counts = new HashMap<>();
    map.points().forEach(point -> counts.put(point.key(), point.jobCount()));
    return counts;
  }

  private static JobMapResponse.Point point(JobMapResponse map, String key) {
    return map.points().stream().filter(point -> point.key().equals(key)).findFirst().orElseThrow();
  }

  private static List<UUID> ids(List<JobSummaryResponse> jobs) {
    List<UUID> ids = new ArrayList<>();
    jobs.forEach(job -> ids.add(job.id()));
    return ids;
  }

  private static ElasticsearchProperties properties() {
    ElasticsearchProperties properties = new ElasticsearchProperties();
    properties.setIndex(INDEX);
    return properties;
  }
}

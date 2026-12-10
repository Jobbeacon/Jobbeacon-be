package com.jobbeacon.repository;

import static org.assertj.core.api.Assertions.assertThat;

import co.elastic.clients.elasticsearch.ElasticsearchClient;
import co.elastic.clients.json.jackson.JacksonJsonpMapper;
import co.elastic.clients.transport.rest_client.RestClientTransport;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.jobbeacon.dto.request.JobSearchRequest;
import com.jobbeacon.dto.response.JobSummaryResponse;
import com.jobbeacon.repository.SearchEvalScorer.EvalQuery;
import com.jobbeacon.repository.SearchEvalScorer.GroupScore;
import com.jobbeacon.repository.SearchEvalScorer.NegativeScore;
import com.jobbeacon.client.GeminiEmbeddingClient;
import com.jobbeacon.search.ElasticsearchProperties;
import com.jobbeacon.search.HybridSearchService;
import com.jobbeacon.search.QueryEmbeddingService;
import com.google.genai.Client;
import com.google.genai.types.EmbedContentConfig;
import java.time.Duration;
import java.util.Arrays;
import java.util.concurrent.atomic.AtomicInteger;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Consumer;
import lombok.extern.slf4j.Slf4j;
import org.apache.http.HttpHost;
import org.elasticsearch.client.RestClient;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

/**
 * Search-quality eval against a real index (default {@code http://localhost:9200}, alias {@code jobs}): runs every query
 * of {@code src/test/resources/search-eval/queries.json} through the production {@link JobElasticsearchRepository} in
 * several configs, writes {@code target/search-eval/runs/<config>.json}, and when
 * {@code src/test/resources/search-eval/qrels.json} exists also {@code target/search-eval/report.{md,json}}.
 * <pre>SEARCH_EVAL=1 mvn test -Dtest.excludedGroups= -Dgroups=live -Dtest=SearchEvalLiveIT</pre>
 * Env: {@code ELASTICSEARCH_URL}, {@code SEARCH_EVAL_INDEX} (default jobs), {@code SEARCH_EVAL_OUT}.
 * <p>With {@code SEARCH_EVAL_MIN_SIM=0.5,0.6} it also runs {@code vector@<sim>} and {@code hybrid@<sim>} through
 * {@link HybridSearchService#searchHybrid}, using Postgres ({@code DB_URL}, {@code DB_USERNAME}, {@code DB_PASSWORD}),
 * Redis ({@code REDIS_HOST}/{@code REDIS_PORT}, query-vector cache) and Gemini ({@code GEMINI_API_KEY},
 * {@code GEMINI_EMBEDDING_MODEL}, {@code GEMINI_EMBEDDING_DIMENSION}); {@code SEARCH_EVAL_EMBED_TIMEOUT} (PT10S).
 */
@Slf4j
@Tag("live")
@EnabledIfEnvironmentVariable(named = "SEARCH_EVAL", matches = "1")
class SearchEvalLiveIT {

  private static final Path QUERIES = Path.of("src/test/resources/search-eval/queries.json");
  private static final Path QRELS = Path.of("src/test/resources/search-eval/qrels.json");
  private static final int TOP_K = 50;
  private static final int MEASURED_ROUNDS = 3;
  private static final ObjectMapper JSON = new ObjectMapper().enable(SerializationFeature.INDENT_OUTPUT);

  /** Used only when queries.json does not exist yet. */
  private static final List<EvalQuery> FIXTURE = List.of(
      new EvalQuery("fx-java-vi", "lập trình viên java", "pair", "java-dev", "Java developer roles"),
      new EvalQuery("fx-java-en", "java developer", "pair", "java-dev", "Java developer roles"),
      new EvalQuery("fx-ketoan", "kế toán", "single", null, "Accounting roles"),
      new EvalQuery("fx-typo", "ke toan", "typo", null, "Accounting roles"));

  private record Config(String name, Consumer<JobElasticsearchRepository> setup, Boolean exact, Double minSim,
                        HybridSearchService.Mode mode) {
    Config(String name, Consumer<JobElasticsearchRepository> setup, Boolean exact) {
      this(name, setup, exact, null, null);
    }
  }

  private static final List<Config> CONFIGS = List.of(
      new Config("bm25", repository -> repository.searchAnalyzerOverride = "vi_text", null),
      new Config("current", repository -> repository.searchAnalyzerOverride = null, null),
      new Config("current_exact", repository -> repository.searchAnalyzerOverride = null, Boolean.TRUE));

  @Test
  void runEval() throws IOException {
    String url = env("ELASTICSEARCH_URL", "http://localhost:9200");
    ElasticsearchProperties properties = new ElasticsearchProperties();
    properties.setUrl(url);
    properties.setIndex(env("SEARCH_EVAL_INDEX", "jobs"));
    Path out = Path.of(env("SEARCH_EVAL_OUT", "target/search-eval"));
    Files.createDirectories(out.resolve("runs"));

    List<EvalQuery> queries = Files.exists(QUERIES) ? readQueries(QUERIES) : FIXTURE;
    log.info("(runEval) {} queries from {}", queries.size(), Files.exists(QUERIES) ? QUERIES : "fixture");

    try (RestClient restClient = RestClient.builder(HttpHost.create(url)).build()) {
      ElasticsearchClient client = new ElasticsearchClient(
          new RestClientTransport(restClient, new JacksonJsonpMapper()));
      String concreteIndex = client.indices().get(get -> get.index(properties.getIndex()))
          .result().keySet().stream().sorted().findFirst().orElse(properties.getIndex());
      long docCount = client.count(count -> count.index(properties.getIndex())).count();
      String generatedAt = Instant.now().toString();

      Map<String, Map<String, List<String>>> allResults = new LinkedHashMap<>();
      Map<String, Map<String, Double>> allLatency = new LinkedHashMap<>();
      Map<String, Map<String, Double>> allColdLatency = new LinkedHashMap<>();
      List<Config> configs = new ArrayList<>(CONFIGS);
      List<Double> minSims = minSims();
      for (double sim : minSims) {
        configs.add(new Config("vector@" + sim, r -> { }, null, sim, HybridSearchService.Mode.VECTOR));
        configs.add(new Config("hybrid@" + sim, r -> { }, null, sim, HybridSearchService.Mode.HYBRID));
      }
      SemanticDeps semanticDeps = minSims.isEmpty() ? null : SemanticDeps.create();
      Map<String, Object> coverage = semanticDeps == null ? null : semanticDeps.coverage(docCount);
      if (coverage != null) {
        log.info("(runEval) vector coverage {}", coverage);
      }
      try {
      for (Config config : configs) {
        JobElasticsearchRepository repository = new JobElasticsearchRepository(client, properties);
        config.setup().accept(repository);
        Search search = config.mode() == null ? repository::search
            : semanticDeps.hybrid(repository, config.minSim(), config.mode());
        int failuresBefore = semanticDeps == null ? 0 : semanticDeps.embedFailures.get();
        Map<String, List<String>> results = new LinkedHashMap<>();
        Map<String, Double> latency = new LinkedHashMap<>();
        Map<String, Double> coldLatency = new LinkedHashMap<>();
        for (EvalQuery query : queries) {
          JobSearchRequest request = request(query, config);
          long coldStart = System.nanoTime();
          search.run(request); // warm-up (cold: first call, query vector may need embedding)
          coldLatency.put(query.id(), round2((System.nanoTime() - coldStart) / 1_000_000.0));
          List<String> ids = null;
          List<Double> times = new ArrayList<>();
          for (int round = 0; round < MEASURED_ROUNDS; round++) {
            long start = System.nanoTime();
            List<JobSummaryResponse> content = search.run(request).getContent();
            times.add((System.nanoTime() - start) / 1_000_000.0);
            if (ids == null) {
              ids = content.stream().map(job -> job.id().toString()).toList();
            }
          }
          results.put(query.id(), ids);
          latency.put(query.id(), round2(SearchEvalScorer.percentile(times, 50)));
        }
        Map<String, Object> run = new LinkedHashMap<>();
        run.put("config", config.name());
        run.put("index", concreteIndex);
        run.put("doc_count", docCount);
        run.put("generated_at", generatedAt);
        run.put("results", results);
        run.put("latency_ms", latency);
        run.put("cold_latency_ms", coldLatency);
        if (config.mode() != null) {
          run.put("min_similarity", config.minSim());
          run.put("vector_coverage", coverage);
          int failures = semanticDeps.embedFailures.get() - failuresBefore;
          run.put("embed_failures", failures);
          if (failures > 0) {
            log.warn("(runEval) {}: {} query embedding failures", config.name(), failures);
          }
        }
        JSON.writeValue(out.resolve("runs").resolve(config.name() + ".json").toFile(), run);
        allResults.put(config.name(), results);
        allLatency.put(config.name(), latency);
        allColdLatency.put(config.name(), coldLatency);
      }
      } finally {
        if (semanticDeps != null) {
          semanticDeps.close();
        }
      }

      if (Files.exists(QRELS)) {
        Map<String, Map<String, Integer>> qrels = readQrels(QRELS);
        Map<String, Map<String, GroupScore>> scores = new LinkedHashMap<>();
        allResults.forEach((config, results) ->
            scores.put(config, SearchEvalScorer.scoreConfig(queries, results, allLatency.get(config), qrels)));
        Map<String, NegativeScore> negative = new LinkedHashMap<>();
        allResults.forEach((config, results) -> {
          NegativeScore score = SearchEvalScorer.scoreNegative(queries, results, qrels);
          if (score != null) {
            negative.put(config, score);
          }
        });
        Map<String, Object> report = new LinkedHashMap<>();
        report.put("index", concreteIndex);
        report.put("doc_count", docCount);
        report.put("generated_at", generatedAt);
        report.put("queries", queries.size());
        report.put("vector_coverage", coverage);
        report.put("scores", scores);
        report.put("negative", negative);
        Map<String, Double> coldP50 = new LinkedHashMap<>();
        allColdLatency.forEach((config, values) ->
            coldP50.put(config, round2(SearchEvalScorer.percentile(new ArrayList<>(values.values()), 50))));
        report.put("cold_latency_p50_ms", coldP50);
        JSON.writeValue(out.resolve("report.json").toFile(), report);
        Files.writeString(out.resolve("report.md"), markdown(scores, concreteIndex, docCount, generatedAt,
            queries.size(), coverage, coldP50, negative));
        log.info("(runEval) report written to {}", out.resolve("report.md").toAbsolutePath());
      } else {
        log.info("(runEval) no qrels.json, runs only in {}", out.resolve("runs").toAbsolutePath());
      }
      assertThat(allResults).hasSize(configs.size());
    }
  }

  private static JobSearchRequest request(EvalQuery query, Config config) {
    JobSearchRequest request = new JobSearchRequest();
    request.setKeyword(query.query());
    request.setPage(1);
    request.setSize(TOP_K);
    request.setSortBy("relevance");
    request.setExact(config.exact());
    return request;
  }

  static List<EvalQuery> readQueries(Path path) throws IOException {
    JsonNode root = JSON.readTree(path.toFile());
    JsonNode array = root.isArray() ? root : root.path("queries");
    List<EvalQuery> queries = new ArrayList<>();
    for (JsonNode node : array) {
      queries.add(new EvalQuery(node.path("id").asText(), node.path("query").asText(),
          node.path("group").asText("single"), textOrNull(node.get("pair_id")), node.path("intent").asText(""),
          textOrNull(node.get("label_key"))));
    }
    return queries;
  }

  /** {@code {intent_key: {job_id: {grade, reason, source}}}}; a bare number is accepted as the grade too. */
  static Map<String, Map<String, Integer>> readQrels(Path path) throws IOException {
    Map<String, Map<String, JsonNode>> raw = JSON.readValue(path.toFile(), new TypeReference<>() { });
    Map<String, Map<String, Integer>> qrels = new LinkedHashMap<>();
    raw.forEach((intent, jobs) -> {
      Map<String, Integer> grades = new LinkedHashMap<>();
      jobs.forEach((jobId, label) -> {
        JsonNode grade = label.isNumber() ? label : label.get("grade");
        if (grade != null && grade.isNumber()) {
          grades.put(jobId, grade.asInt());
        }
      });
      qrels.put(intent, grades);
    });
    return qrels;
  }

  private static String markdown(Map<String, Map<String, GroupScore>> scores, String index, long docCount,
                                 String generatedAt, int queryCount, Map<String, Object> coverage,
                                 Map<String, Double> coldP50, Map<String, NegativeScore> negative) {
    StringBuilder md = new StringBuilder("# Search eval\n\n")
        .append("- Index: `").append(index).append("` (").append(docCount).append(" docs)\n")
        .append("- Generated: ").append(generatedAt).append("\n")
        .append("- Queries: ").append(queryCount).append("; top-").append(TOP_K)
        .append(", sort=relevance; latency = median of ").append(MEASURED_ROUNDS).append(" runs after 1 warm-up\n")
        .append("- Labels: unlabelled = 0; judged@10 = share of top-10 that is labelled\n");
    if (coverage != null) {
      md.append("- Vector coverage: ").append(coverage.get("embedded")).append(" / ").append(docCount)
          .append(" docs (model `").append(coverage.get("model")).append("`, ")
          .append(coverage.get("ratio")).append(")\n")
          .append("- vector/hybrid latency is warm-cache (query vector cached in Redis after the warm-up)\n");
    }
    md.append("- Cold (first call) p50 ms: ");
    coldP50.forEach((config, value) -> md.append(config).append('=').append(fmt1(value)).append(' '));
    md.append("\n\n");
    List<String> groups = new ArrayList<>();
    scores.values().forEach(byGroup -> byGroup.keySet().forEach(group -> {
      if (!groups.contains(group)) {
        groups.add(group);
      }
    }));
    for (String group : groups) {
      md.append("## ").append(group).append("\n\n")
          .append("| config | n | nDCG@10 | Recall@50 | MRR | P@10 | zero-result | judged@10 | pairs | Jaccard@10 "
              + "| RBO@10 | p50 ms | p95 ms |\n")
          .append("|---|---|---|---|---|---|---|---|---|---|---|---|---|\n");
      scores.forEach((config, byGroup) -> {
        GroupScore s = byGroup.get(group);
        if (s == null) {
          return;
        }
        md.append("| ").append(config).append(" | ").append(s.queries())
            .append(" | ").append(fmt(s.ndcg())).append(" | ").append(fmt(s.recall()))
            .append(" | ").append(fmt(s.mrr())).append(" | ").append(fmt(s.precision()))
            .append(" | ").append(fmt(s.zeroResultRate())).append(" | ").append(fmt(s.judged()))
            .append(" | ").append(s.pairs()).append(" | ").append(fmt(s.jaccard()))
            .append(" | ").append(fmt(s.rbo())).append(" | ").append(fmt1(s.latencyP50()))
            .append(" | ").append(fmt1(s.latencyP95())).append(" |\n");
      });
      md.append('\n');
    }
    if (!negative.isEmpty()) {
      md.append("## ").append(SearchEvalScorer.NEGATIVE).append("\n\n")
          .append("No job should match; excluded from `all`. abstain = share with 0 results (higher is better), "
              + "junk@10 = share of returned top-10 with grade 0 (lower is better), avg results capped at ")
          .append(TOP_K).append(".\n\n")
          .append("| config | n | abstain | junk@10 | avg results |\n|---|---|---|---|---|\n");
      negative.forEach((config, s) -> md.append("| ").append(config).append(" | ").append(s.queries())
          .append(" | ").append(fmt(s.abstain())).append(" | ").append(fmt(s.junk10()))
          .append(" | ").append(fmt1(s.avgResults())).append(" |\n"));
      List<String> flagged = negative.values().iterator().next().flagged();
      if (!flagged.isEmpty()) {
        md.append("\nJudged relevant (grade >= 1) for a negative query, may not be truly negative: ")
            .append(String.join(", ", flagged)).append('\n');
      }
      md.append('\n');
    }
    return md.toString();
  }

  @FunctionalInterface
  private interface Search {
    com.jobbeacon.dto.response.JobSearchPageResponse run(JobSearchRequest request);
  }

  private static List<Double> minSims() {
    String raw = System.getenv("SEARCH_EVAL_MIN_SIM");
    if (raw == null || raw.isBlank()) {
      return List.of();
    }
    return Arrays.stream(raw.split(",")).map(String::trim).filter(v -> !v.isEmpty()).map(Double::valueOf).toList();
  }

  /** Hand-built Postgres / Redis / Gemini beans for the semantic branch. */
  private static final class SemanticDeps implements AutoCloseable {
    final NamedParameterJdbcTemplate jdbc;
    final LettuceConnectionFactory redisFactory;
    final StringRedisTemplate redis;
    final Client gemini;
    final String model;
    final int dimension;
    final Duration embedTimeout;
    final AtomicInteger embedFailures = new AtomicInteger();
    final List<QueryEmbeddingService> services = new ArrayList<>();

    private SemanticDeps() {
      DriverManagerDataSource dataSource = new DriverManagerDataSource(
          env("DB_URL", "jdbc:postgresql://localhost:5432/job_platform"),
          env("DB_USERNAME", "postgres"), env("DB_PASSWORD", "postgres"));
      dataSource.setDriverClassName("org.postgresql.Driver");
      jdbc = new NamedParameterJdbcTemplate(dataSource);
      redisFactory = new LettuceConnectionFactory(new RedisStandaloneConfiguration(
          env("REDIS_HOST", "localhost"), Integer.parseInt(env("REDIS_PORT", "6379"))));
      redisFactory.afterPropertiesSet();
      redis = new StringRedisTemplate(redisFactory);
      String key = env("GEMINI_API_KEY", "").split(",")[0].trim();
      if (key.isEmpty()) {
        throw new IllegalStateException("GEMINI_API_KEY is required when SEARCH_EVAL_MIN_SIM is set");
      }
      gemini = Client.builder().apiKey(key).build();
      model = env("GEMINI_EMBEDDING_MODEL", "gemini-embedding-2");
      dimension = Integer.parseInt(env("GEMINI_EMBEDDING_DIMENSION", "1536"));
      embedTimeout = Duration.parse(env("SEARCH_EVAL_EMBED_TIMEOUT", "PT10S"));
    }

    static SemanticDeps create() {
      return new SemanticDeps();
    }

    Map<String, Object> coverage(long docCount) {
      Long embedded = jdbc.getJdbcTemplate().queryForObject(
          "select count(*) from job_embedding where embedding is not null and model = ?", Long.class, model);
      Map<String, Object> coverage = new LinkedHashMap<>();
      coverage.put("model", model);
      coverage.put("embedded", embedded);
      coverage.put("doc_count", docCount);
      coverage.put("ratio", docCount == 0 ? 0 : round2((double) embedded / docCount));
      return coverage;
    }

    Search hybrid(JobElasticsearchRepository repository, double minSim, HybridSearchService.Mode mode) {
      GeminiEmbeddingClient client = new GeminiEmbeddingClient(null) {
        @Override
        public float[] embed(String text, String taskType) {
          try {
            EmbedContentConfig config = EmbedContentConfig.builder()
                .taskType(taskType).outputDimensionality(dimension).build();
            List<Float> values = gemini.models.embedContent(model, text, config)
                .embeddings().orElseThrow().get(0).values().orElseThrow();
            float[] vector = new float[values.size()];
            for (int i = 0; i < vector.length; i++) {
              vector[i] = values.get(i);
            }
            return vector;
          } catch (RuntimeException exception) {
            embedFailures.incrementAndGet();
            log.warn("(embed) failed for '{}': {}", text, exception.getMessage());
            throw exception;
          }
        }
      };
      QueryEmbeddingService embeddings = new QueryEmbeddingService(client, redis, model, Duration.ofDays(7),
          embedTimeout);
      services.add(embeddings);
      HybridSearchService service = new HybridSearchService(repository, new JobVectorSearchRepository(jdbc),
          embeddings, true, 100, 100, minSim, 60);
      return request -> service.searchHybrid(request, mode);
    }

    @Override
    public void close() {
      services.forEach(service -> {
        try {
          service.destroy();
        } catch (Exception ignored) {
          // best effort
        }
      });
      redisFactory.destroy();
    }
  }

  private static String fmt(double value) {
    return Double.isNaN(value) ? "–" : String.format(Locale.ROOT, "%.3f", value);
  }

  private static String fmt1(double value) {
    return Double.isNaN(value) ? "–" : String.format(Locale.ROOT, "%.1f", value);
  }

  private static double round2(double value) {
    return Math.round(value * 100) / 100.0;
  }

  private static String textOrNull(JsonNode node) {
    return node == null || node.isNull() || node.asText().isBlank() ? null : node.asText();
  }

  private static String env(String name, String fallback) {
    String value = System.getenv(name);
    return value == null || value.isBlank() ? fallback : value;
  }
}

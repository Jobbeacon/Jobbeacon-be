package com.jobbeacon.repository;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * IR metrics for the search-quality eval, pure (no Elasticsearch). Labels are graded 0/1/2 per intent key
 * ({@code pair_id} when the query has one, else the query id); an unlabelled job counts as grade 0.
 */
final class SearchEvalScorer {

  static final int NDCG_DEPTH = 10;
  static final int RECALL_DEPTH = 50;
  static final int OVERLAP_DEPTH = 10;
  static final double RBO_P = 0.9;
  static final String ALL = "all";
  static final String NEGATIVE = "negative";

  private SearchEvalScorer() {
  }

  /** Labels are looked up by {@code label_key}, then {@code pair_id}, then the query id. */
  record EvalQuery(String id, String query, String group, String pairId, String intent, String labelKey) {

    EvalQuery(String id, String query, String group, String pairId, String intent) {
      this(id, query, group, pairId, intent, null);
    }

    String intentKey() {
      if (labelKey != null && !labelKey.isBlank()) {
        return labelKey;
      }
      return pairId == null || pairId.isBlank() ? id : pairId;
    }
  }

  /** Per-query metrics; {@code recall} is NaN when the intent has no relevant job in the qrels. */
  record QueryScore(String queryId, String group, double ndcg, double recall, double reciprocalRank,
                    double precision, double judged, boolean zeroResult) {
  }

  /** Averages over a group of queries; pair overlap only for the {@code pair} group and {@code all}. */
  record GroupScore(int queries, double ndcg, double recall, double mrr, double precision, double judged,
                    double zeroResultRate, int pairs, double jaccard, double rbo, double latencyP50,
                    double latencyP95) {
  }

  /**
   * Metrics for {@code negative} queries (no job should match): {@code abstain} = share of queries with 0 results,
   * {@code junk10} = mean share of the returned top-10 with grade 0 (0 when nothing returned), {@code avgResults} =
   * mean result count capped at {@link #RECALL_DEPTH}; {@code flagged} lists {@code queryId:jobId=grade} for jobs
   * judged grade >= 1 (the query may not be truly negative).
   */
  record NegativeScore(int queries, double abstain, double junk10, double avgResults, List<String> flagged) {
  }

  static QueryScore score(EvalQuery query, List<String> ranked, Map<String, Integer> labels) {
    Map<String, Integer> grades = labels == null ? Map.of() : labels;
    List<String> top10 = head(ranked, NDCG_DEPTH);
    double ndcg = ndcg(top10, grades);
    long relevantTotal = grades.values().stream().filter(grade -> grade >= 1).count();
    double recall = relevantTotal == 0 ? Double.NaN
        : head(ranked, RECALL_DEPTH).stream().filter(id -> grade(grades, id) >= 1).count() / (double) relevantTotal;
    double reciprocalRank = 0;
    for (int i = 0; i < ranked.size(); i++) {
      if (grade(grades, ranked.get(i)) >= 1) {
        reciprocalRank = 1.0 / (i + 1);
        break;
      }
    }
    double precision = top10.stream().filter(id -> grade(grades, id) >= 1).count() / (double) NDCG_DEPTH;
    double judged = top10.isEmpty() ? Double.NaN
        : top10.stream().filter(grades::containsKey).count() / (double) top10.size();
    return new QueryScore(query.id(), query.group(), ndcg, recall, reciprocalRank, precision, judged,
        ranked.isEmpty());
  }

  static double ndcg(List<String> top, Map<String, Integer> grades) {
    double dcg = 0;
    for (int i = 0; i < top.size(); i++) {
      dcg += gain(grade(grades, top.get(i))) / log2(i + 2);
    }
    List<Integer> ideal = new ArrayList<>(grades.values());
    ideal.sort(Collections.reverseOrder());
    double idcg = 0;
    for (int i = 0; i < Math.min(ideal.size(), NDCG_DEPTH); i++) {
      idcg += gain(ideal.get(i)) / log2(i + 2);
    }
    return idcg == 0 ? 0 : dcg / idcg;
  }

  static double jaccard(List<String> a, List<String> b) {
    Set<String> left = new HashSet<>(head(a, OVERLAP_DEPTH));
    Set<String> right = new HashSet<>(head(b, OVERLAP_DEPTH));
    if (left.isEmpty() && right.isEmpty()) {
      return 1;
    }
    Set<String> union = new HashSet<>(left);
    union.addAll(right);
    left.retainAll(right);
    return left.size() / (double) union.size();
  }

  /**
   * Extrapolated rank-biased overlap (Webber et al. 2010, eq. 32) at depth {@code min(10, |a|, |b|)}: 1 for identical
   * rankings, 0 for disjoint ones; both empty → 1, one empty → 0.
   */
  static double rbo(List<String> a, List<String> b, double p) {
    if (a.isEmpty() && b.isEmpty()) {
      return 1;
    }
    int k = Math.min(OVERLAP_DEPTH, Math.min(a.size(), b.size()));
    if (k == 0) {
      return 0;
    }
    Set<String> seenA = new HashSet<>();
    Set<String> seenB = new HashSet<>();
    int overlap = 0;
    double sum = 0;
    for (int d = 1; d <= k; d++) {
      String x = a.get(d - 1);
      String y = b.get(d - 1);
      if (x.equals(y)) {
        overlap++;
      } else {
        if (seenB.contains(x)) {
          overlap++;
        }
        if (seenA.contains(y)) {
          overlap++;
        }
      }
      seenA.add(x);
      seenB.add(y);
      sum += overlap / (double) d * Math.pow(p, d);
    }
    return overlap / (double) k * Math.pow(p, k) + (1 - p) / p * sum;
  }

  /** Nearest-rank percentile; NaN for no values. */
  static double percentile(List<Double> values, double percent) {
    if (values.isEmpty()) {
      return Double.NaN;
    }
    List<Double> sorted = new ArrayList<>(values);
    Collections.sort(sorted);
    int rank = (int) Math.ceil(percent / 100.0 * sorted.size());
    return sorted.get(Math.max(rank, 1) - 1);
  }

  /** Scores one config: groups in first-seen order of the queries, then {@code all}. */
  static Map<String, GroupScore> scoreConfig(List<EvalQuery> queries, Map<String, List<String>> results,
                                             Map<String, Double> latencyMs,
                                             Map<String, Map<String, Integer>> qrels) {
    Map<String, List<QueryScore>> byGroup = new LinkedHashMap<>();
    Map<String, List<Double>> latencyByGroup = new LinkedHashMap<>();
    Map<String, List<List<String>>> pairs = new TreeMap<>();
    Map<String, String> pairGroup = new LinkedHashMap<>();
    for (EvalQuery query : queries) {
      if (NEGATIVE.equals(query.group())) {
        continue;
      }
      List<String> ranked = results.getOrDefault(query.id(), List.of());
      QueryScore score = score(query, ranked, qrels.get(query.intentKey()));
      for (String group : List.of(query.group(), ALL)) {
        byGroup.computeIfAbsent(group, g -> new ArrayList<>()).add(score);
        Double latency = latencyMs == null ? null : latencyMs.get(query.id());
        if (latency != null) {
          latencyByGroup.computeIfAbsent(group, g -> new ArrayList<>()).add(latency);
        }
      }
      if (query.pairId() != null && !query.pairId().isBlank()) {
        pairs.computeIfAbsent(query.pairId(), p -> new ArrayList<>()).add(ranked);
        pairGroup.putIfAbsent(query.pairId(), query.group());
      }
    }
    Map<String, List<double[]>> overlapByGroup = new LinkedHashMap<>();
    pairs.forEach((pairId, lists) -> {
      if (lists.size() < 2) {
        return;
      }
      double[] overlap = {jaccard(lists.get(0), lists.get(1)), rbo(head(lists.get(0), OVERLAP_DEPTH),
          head(lists.get(1), OVERLAP_DEPTH), RBO_P)};
      overlapByGroup.computeIfAbsent(pairGroup.get(pairId), g -> new ArrayList<>()).add(overlap);
      overlapByGroup.computeIfAbsent(ALL, g -> new ArrayList<>()).add(overlap);
    });

    Map<String, GroupScore> scores = new LinkedHashMap<>();
    byGroup.keySet().stream().filter(group -> !ALL.equals(group)).forEach(group ->
        scores.put(group, aggregate(byGroup.get(group), overlapByGroup.get(group), latencyByGroup.get(group))));
    if (byGroup.containsKey(ALL)) {
      scores.put(ALL, aggregate(byGroup.get(ALL), overlapByGroup.get(ALL), latencyByGroup.get(ALL)));
    }
    return scores;
  }

  /** Scores the {@code negative} queries of one config; null when there are none. */
  static NegativeScore scoreNegative(List<EvalQuery> queries, Map<String, List<String>> results,
                                     Map<String, Map<String, Integer>> qrels) {
    int count = 0;
    int abstained = 0;
    double junkSum = 0;
    double resultSum = 0;
    List<String> flagged = new ArrayList<>();
    for (EvalQuery query : queries) {
      if (!NEGATIVE.equals(query.group())) {
        continue;
      }
      count++;
      List<String> ranked = results.getOrDefault(query.id(), List.of());
      Map<String, Integer> grades = qrels.getOrDefault(query.intentKey(), Map.of());
      if (ranked.isEmpty()) {
        abstained++;
      }
      List<String> top10 = head(ranked, NDCG_DEPTH);
      if (!top10.isEmpty()) {
        junkSum += top10.stream().filter(id -> grade(grades, id) == 0).count() / (double) top10.size();
      }
      resultSum += Math.min(ranked.size(), RECALL_DEPTH);
      grades.forEach((jobId, grade) -> {
        if (grade >= 1) {
          flagged.add(query.id() + ":" + jobId + "=" + grade);
        }
      });
    }
    if (count == 0) {
      return null;
    }
    Collections.sort(flagged);
    return new NegativeScore(count, abstained / (double) count, junkSum / count, resultSum / count, flagged);
  }

  private static GroupScore aggregate(List<QueryScore> scores, List<double[]> overlaps, List<Double> latencies) {
    List<double[]> pairs = overlaps == null ? List.of() : overlaps;
    List<Double> times = latencies == null ? List.of() : latencies;
    return new GroupScore(
        scores.size(),
        mean(scores.stream().map(QueryScore::ndcg).toList()),
        mean(scores.stream().map(QueryScore::recall).toList()),
        mean(scores.stream().map(QueryScore::reciprocalRank).toList()),
        mean(scores.stream().map(QueryScore::precision).toList()),
        mean(scores.stream().map(QueryScore::judged).toList()),
        scores.stream().filter(QueryScore::zeroResult).count() / (double) scores.size(),
        pairs.size(),
        mean(pairs.stream().map(pair -> pair[0]).toList()),
        mean(pairs.stream().map(pair -> pair[1]).toList()),
        percentile(times, 50),
        percentile(times, 95));
  }

  /** Mean ignoring NaN; NaN when nothing is left. */
  static double mean(List<Double> values) {
    List<Double> present = values.stream().filter(value -> !value.isNaN()).toList();
    return present.isEmpty() ? Double.NaN
        : present.stream().mapToDouble(Double::doubleValue).sum() / present.size();
  }

  private static List<String> head(List<String> list, int depth) {
    return list.subList(0, Math.min(depth, list.size()));
  }

  private static int grade(Map<String, Integer> grades, String id) {
    return grades.getOrDefault(id, 0);
  }

  private static double gain(int grade) {
    return Math.pow(2, grade) - 1;
  }

  private static double log2(int value) {
    return Math.log(value) / Math.log(2);
  }
}

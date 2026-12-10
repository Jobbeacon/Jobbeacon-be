package com.jobbeacon.repository;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

import com.jobbeacon.repository.SearchEvalScorer.EvalQuery;
import com.jobbeacon.repository.SearchEvalScorer.GroupScore;
import com.jobbeacon.repository.SearchEvalScorer.NegativeScore;
import com.jobbeacon.repository.SearchEvalScorer.QueryScore;
import java.util.List;
import java.util.Map;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;

class SearchEvalScorerTest {

  private static final EvalQuery SINGLE = new EvalQuery("q1", "ke toan", "single", null, "accountant");

  @Test
  void scoresOneQueryByHand() {
    // Labels: a=2, b=1, c=0 (judged), d=2 (not retrieved); x unlabelled.
    Map<String, Integer> labels = Map.of("a", 2, "b", 1, "c", 0, "d", 2);
    QueryScore score = SearchEvalScorer.score(SINGLE, List.of("x", "a", "c", "b"), labels);

    // DCG = 3/log2(3) + 1/log2(5); IDCG = 3 + 3/log2(3) + 1/2.
    double dcg = 3 / log2(3) + 1 / log2(5);
    double idcg = 3 + 3 / log2(3) + 0.5;
    assertThat(score.ndcg()).isCloseTo(dcg / idcg, within(1e-9));
    assertThat(score.recall()).isCloseTo(2.0 / 3, within(1e-9));
    assertThat(score.reciprocalRank()).isCloseTo(0.5, within(1e-9));
    assertThat(score.precision()).isCloseTo(0.2, within(1e-9));
    assertThat(score.judged()).isCloseTo(0.75, within(1e-9));
    assertThat(score.zeroResult()).isFalse();
  }

  @Test
  void emptyResultAndMissingLabels() {
    QueryScore empty = SearchEvalScorer.score(SINGLE, List.of(), Map.of("a", 2));
    assertThat(empty.ndcg()).isZero();
    assertThat(empty.recall()).isZero();
    assertThat(empty.zeroResult()).isTrue();
    assertThat(empty.judged()).isNaN();

    QueryScore unlabelled = SearchEvalScorer.score(SINGLE, List.of("a"), null);
    assertThat(unlabelled.recall()).isNaN();
    assertThat(unlabelled.ndcg()).isZero();
  }

  @Test
  void perfectRankingHasNdcgOne() {
    Map<String, Integer> labels = Map.of("a", 2, "b", 1);
    assertThat(SearchEvalScorer.score(SINGLE, List.of("a", "b"), labels).ndcg()).isCloseTo(1, within(1e-9));
  }

  @Test
  void overlapBetweenPairRankings() {
    assertThat(SearchEvalScorer.jaccard(List.of("a", "b", "c"), List.of("b", "c", "d"))).isCloseTo(0.5, within(1e-9));
    assertThat(SearchEvalScorer.jaccard(List.of(), List.of())).isEqualTo(1);
    assertThat(SearchEvalScorer.rbo(List.of("a", "b", "c"), List.of("a", "b", "c"), 0.9)).isCloseTo(1, within(1e-9));
    assertThat(SearchEvalScorer.rbo(List.of("a", "b"), List.of("c", "d"), 0.9)).isZero();
    assertThat(SearchEvalScorer.rbo(List.of("a"), List.of(), 0.9)).isZero();
    // k=2: X1=0, X2=2 → 2/2*0.81 + (0.1/0.9)*(0 + 1*0.81) = 0.9
    assertThat(SearchEvalScorer.rbo(List.of("a", "b"), List.of("b", "a"), 0.9)).isCloseTo(0.9, within(1e-9));
  }

  @Test
  void percentileNearestRank() {
    List<Double> values = List.of(10.0, 20.0, 30.0, 40.0);
    assertThat(SearchEvalScorer.percentile(values, 50)).isEqualTo(20.0);
    assertThat(SearchEvalScorer.percentile(values, 95)).isEqualTo(40.0);
    assertThat(SearchEvalScorer.percentile(List.of(), 50)).isNaN();
  }

  @Test
  void aggregatesByGroupWithPairsSharingLabels() {
    List<EvalQuery> queries = List.of(
        new EvalQuery("p1vi", "lập trình viên java", "pair", "java", "java dev"),
        new EvalQuery("p1en", "java developer", "pair", "java", "java dev"),
        new EvalQuery("t1", "ke toan", "typo", null, "accountant"));
    Map<String, List<String>> results = Map.of(
        "p1vi", List.of("a", "b"),
        "p1en", List.of("a", "c"),
        "t1", List.of());
    Map<String, Map<String, Integer>> qrels = Map.of("java", Map.of("a", 2, "b", 1), "t1", Map.of("k", 2));
    Map<String, Double> latency = Map.of("p1vi", 10.0, "p1en", 30.0, "t1", 20.0);

    Map<String, GroupScore> scores = SearchEvalScorer.scoreConfig(queries, results, latency, qrels);

    assertThat(scores).containsOnlyKeys("pair", "typo", "all");
    GroupScore pair = scores.get("pair");
    assertThat(pair.queries()).isEqualTo(2);
    assertThat(pair.pairs()).isEqualTo(1);
    assertThat(pair.jaccard()).isCloseTo(1.0 / 3, within(1e-9));
    assertThat(pair.mrr()).isCloseTo(1, within(1e-9));
    assertThat(pair.recall()).isCloseTo(0.75, within(1e-9));
    assertThat(pair.zeroResultRate()).isZero();
    assertThat(scores.get("typo").zeroResultRate()).isEqualTo(1);
    GroupScore all = scores.get("all");
    assertThat(all.queries()).isEqualTo(3);
    assertThat(all.zeroResultRate()).isCloseTo(1.0 / 3, within(1e-9));
    assertThat(all.latencyP50()).isEqualTo(20.0);
    assertThat(all.latencyP95()).isEqualTo(30.0);
  }

  @Test
  void labelKeyWinsOverPairIdAndId() {
    assertThat(new EvalQuery("q", "x", "pair", "p", "", "L").intentKey()).isEqualTo("L");
    assertThat(new EvalQuery("q", "x", "pair", "p", "").intentKey()).isEqualTo("p");
    assertThat(new EvalQuery("q", "x", "single", null, "", " ").intentKey()).isEqualTo("q");
  }

  @Test
  void negativeQueriesAreExcludedFromAllAndScoredSeparately() {
    List<EvalQuery> queries = List.of(
        new EvalQuery("s1", "ke toan", "single", null, "accountant"),
        new EvalQuery("n1", "phi công", "negative", null, "pilot"),
        new EvalQuery("n2", "ca sĩ", "negative", null, "singer"),
        new EvalQuery("n3", "thời tiết", "negative", null, "weather"));
    List<String> sixty = IntStream.range(0, 60).mapToObj(i -> "j" + i).toList();
    Map<String, List<String>> results = Map.of(
        "s1", List.of("a"),
        "n1", List.of(),
        "n2", List.of("x", "y", "z", "w"),
        "n3", sixty);
    // n2: y judged relevant → flagged; x judged 0, z/w unlabelled → junk 3/4. n3: all junk → 1.
    Map<String, Map<String, Integer>> qrels = Map.of("s1", Map.of("a", 2), "n2", Map.of("x", 0, "y", 1));

    Map<String, GroupScore> scores = SearchEvalScorer.scoreConfig(queries, results, null, qrels);
    assertThat(scores).containsOnlyKeys("single", "all");
    assertThat(scores.get("all").queries()).isEqualTo(1);
    assertThat(scores.get("all").zeroResultRate()).isZero();

    NegativeScore negative = SearchEvalScorer.scoreNegative(queries, results, qrels);
    assertThat(negative.queries()).isEqualTo(3);
    assertThat(negative.abstain()).isCloseTo(1.0 / 3, within(1e-9));
    assertThat(negative.junk10()).isCloseTo((0 + 0.75 + 1) / 3, within(1e-9));
    assertThat(negative.avgResults()).isCloseTo((0 + 4 + 50) / 3.0, within(1e-9));
    assertThat(negative.flagged()).containsExactly("n2:y=1");
  }

  @Test
  void noNegativeQueriesGivesNull() {
    assertThat(SearchEvalScorer.scoreNegative(List.of(SINGLE), Map.of(), Map.of())).isNull();
  }

  private static double log2(double value) {
    return Math.log(value) / Math.log(2);
  }
}

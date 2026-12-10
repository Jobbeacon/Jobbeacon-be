package com.jobbeacon.search;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class RrfFusionTest {

    @Test
    void itemInBothRankingsWins() {
        assertThat(RrfFusion.fuse(List.of(List.of("a", "b", "c"), List.of("c", "d")), 60))
                .containsExactly("c", "a", "b", "d");
    }

    @Test
    void tiesKeepFirstSeenOrder() {
        assertThat(RrfFusion.fuse(List.of(List.of("a", "b"), List.of("x", "y")), 60))
                .containsExactly("a", "x", "b", "y");
    }

    @Test
    void duplicatesWithinRankingCountOnceAndNullsIgnored() {
        assertThat(RrfFusion.fuse(List.of(List.of("a", "a", "b"), List.of("b")))).containsExactly("b", "a");
        assertThat(RrfFusion.<String>fuse(null, 60)).isEmpty();
    }
}

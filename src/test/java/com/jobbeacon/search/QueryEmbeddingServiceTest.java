package com.jobbeacon.search;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class QueryEmbeddingServiceTest {

    @Test
    void cacheTextKeepsAccents() {
        assertThat(QueryEmbeddingService.cacheText("  Kế Toán ")).isEqualTo("kế toán");
        assertThat(QueryEmbeddingService.cacheText("ke toan")).isNotEqualTo(QueryEmbeddingService.cacheText("kế toán"));
    }
}
